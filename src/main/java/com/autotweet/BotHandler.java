package com.autotweet;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Telegram Bot — 独自ポーリング実装
 *
 * コマンド:
 *   /start, /batch — 一括スケジュールウィザード
 *   /tweet <テキスト> — 即時投稿
 *   /delete <URL>    — 削除
 *   /status     — 本日のスケジュール状況
 *   /list       — 予約一覧 + 直近履歴
 *   /cancel_all — 予約を全キャンセル
 *   /shadowban  — シャドウBAN手動チェック
 *   /confirm /cancel — ウィザードの確定・取消
 *   /help       — ヘルプ
 */
public class BotHandler {

    private static final String BASE_URL = "https://api.telegram.org/bot";
    private static final int MAX_DAILY = 50;

    private final String token;
    private final java.util.Set<Long> allowedChatIds;
    private final TwitterBot twitterBot;
    private final Database db;
    private final TweetScheduler tweetScheduler;
    private final HttpClient http;
    private final ExecutorService seleniumExecutor = Executors.newSingleThreadExecutor();
    private final ScheduledExecutorService heartbeat = Executors.newSingleThreadScheduledExecutor();
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final BanCheckService banCheckService;
    private final VncManager vncManager = new VncManager();

    private final ConcurrentHashMap<Long, ConversationSession> sessions = new ConcurrentHashMap<>();
    private final java.util.Set<Long> knownChatIds = ConcurrentHashMap.newKeySet();
    private volatile long lastTokenExpiryNotifMs = 0;

    public BotHandler(String token, String botUsername, java.util.Set<Long> allowedChatIds,
                      TwitterBot twitterBot, Database db) {
        this.token = token;
        this.allowedChatIds = allowedChatIds;
        this.twitterBot = twitterBot;
        this.db = db;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .version(java.net.http.HttpClient.Version.HTTP_1_1) // HTTP/2の多重化による409競合を回避
                .build();
        this.tweetScheduler  = new TweetScheduler(seleniumExecutor, twitterBot, db, this::sendMessage);
        this.banCheckService = BanCheckService.createProduction(db);

        // Chrome keepalive: 5分ごとに生存確認。死んでいれば再起動、生きていればトークン有効性を確認
        heartbeat.scheduleAtFixedRate(() ->
            seleniumExecutor.submit(() -> {
                if (!twitterBot.isAlive()) {
                    System.out.println("[Bot] [Heartbeat] Chrome停止を検知 — 自動再起動します...");
                    try {
                        twitterBot.reconnect();
                        System.out.println("[Bot] [Heartbeat] Chrome再起動完了");
                    } catch (Exception e) {
                        System.err.println("[Bot] [Heartbeat] Chrome再起動失敗: " + e.getMessage());
                    }
                } else {
                    // トークン切れ検知（1時間に1回まで通知）
                    try {
                        if (!twitterBot.checkSessionValid()) {
                            long now = System.currentTimeMillis();
                            if (now - lastTokenExpiryNotifMs > 3_600_000L) {
                                lastTokenExpiryNotifMs = now;
                                notifyKnownChats("⚠️ Twitterセッション切れを検知しました。\n/set_token @username auth_token ct0 で再認証してください。");
                            }
                        }
                    } catch (Exception e) {
                        System.err.println("[Bot] [Heartbeat] セッション確認エラー: " + e.getMessage());
                    }
                }
            }),
        5, 5, java.util.concurrent.TimeUnit.MINUTES);

        // DB からセッションを復元（再起動してもウィザード状態が維持される）
        db.loadAllSessions().forEach((chatId, data) -> {
            ConversationSession restored = ConversationSession.deserialize(data);
            if (restored.state != ConversationSession.State.IDLE) {
                sessions.put(chatId, restored);
                System.out.println("[Bot] セッション復元: chatId=" + chatId + " state=" + restored.state);
            }
            knownChatIds.add(chatId);
        });
    }

    // ===================== ポーリングループ =====================

    public void start() {
        running.set(true);
        long offset = 0;
        boolean shortPollingMode = false;
        long shortPollingUntil = 0; // ショートポーリングモード終了時刻（ms）
        System.out.println("[Bot] ポーリング開始");

        while (running.get()) {
            try {
                // 409後は5分間ショートポーリングを維持してから再試行
                if (shortPollingMode && System.currentTimeMillis() > shortPollingUntil) {
                    shortPollingMode = false;
                    System.out.println("[Bot] ロングポーリング再試行...");
                }

                String json = getUpdates(offset, shortPollingMode ? 0 : 30);
                if (json == null) {
                    if (!shortPollingMode) {
                        System.out.println("[Bot] ロングポーリング競合 → ショートポーリングモードへ (5分間)");
                        shortPollingMode = true;
                        shortPollingUntil = System.currentTimeMillis() + 5 * 60 * 1000;
                    }
                    Thread.sleep(3000);
                    continue;
                }
                long maxId = parseAndDispatch(json, offset);
                if (maxId >= offset) offset = maxId + 1;
                if (shortPollingMode) Thread.sleep(2000); // ショートポーリング間隔
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                System.err.println("[Bot] ポーリングエラー: " + e.getMessage());
                try { Thread.sleep(3000); } catch (InterruptedException ie) { break; }
            }
        }
    }

    public void stop() {
        running.set(false);
        heartbeat.shutdownNow();
        seleniumExecutor.shutdownNow();
        tweetScheduler.shutdown();
    }

    // ===================== コマンドディスパッチ =====================

    private void dispatchCommand(long chatId, String rawText) {
        if (!allowedChatIds.isEmpty() && !allowedChatIds.contains(chatId)) {
            sendMessage(chatId, "このチャットは許可されていません。\nあなたのChat ID: " + chatId);
            return;
        }

        String text = rawText.trim().replaceAll("^<(.+)>$", "$1");
        System.out.println("[Bot] 受信 [" + chatId + "]: " + text);
        knownChatIds.add(chatId);

        ConversationSession session = sessions.computeIfAbsent(chatId, id -> new ConversationSession());

        // 対話中のメッセージを先にハンドル
        if (session.state != ConversationSession.State.IDLE) {
            handleConversation(chatId, text, session);
            return;
        }

        // ボタン callback_data & コマンド 統合ディスパッチ
        if (text.equals("/start") || text.equals("menu") || text.equals("/help")) {
            showMainMenu(chatId);

        } else if (text.equals("batch") || text.equals("/batch")) {
            session.reset();
            session.state = ConversationSession.State.BATCH_WAITING_START;
            sendCancelable(chatId, "📅 一括スケジュール\n\n① 開始時間を教えてください\n（例: 09:00）");

        } else if (text.equals("tweet")) {
            session.reset();
            session.state = ConversationSession.State.TWEET_WAITING_CONTENT;
            sendCancelable(chatId, "🐦 即時投稿\n\n投稿するテキストを入力してください:");

        } else if (text.startsWith("/tweet ")) {
            String t = text.substring(7).trim();
            sendMessage(chatId, "投稿中...");
            seleniumExecutor.submit(() -> handleTweet(chatId, t));

        } else if (text.equals("status") || text.equals("/status")) {
            handleStatus(chatId);

        } else if (text.equals("list") || text.equals("/list")) {
            handleList(chatId);

        } else if (text.equals("accounts") || text.equals("/accounts")) {
            showAccountsMenu(chatId);

        } else if (text.equals("shadowban") || text.equals("/shadowban")) {
            sendMessage(chatId, "🕵️ シャドウBANチェック中...");
            seleniumExecutor.submit(() -> handleShadowBan(chatId));

        } else if (text.equals("cancel_all_confirm")) {
            sendMenuMessage(chatId, "❌ 本当に全ての予約をキャンセルしますか？",
                List.of(List.<String[]>of(new String[]{"✅ キャンセルする", "cancel_all_do"},
                                new String[]{"⬅️ 戻る",          "menu"})));

        } else if (text.equals("cancel_all_do") || text.equals("/cancel_all")) {
            tweetScheduler.cancelAllPending(chatId);
            sendMessage(chatId, "✅ 全予約をキャンセルしました。");
            showMainMenu(chatId);

        } else if (text.equals("login_new")) {
            session.reset();
            session.state = ConversationSession.State.LOGIN_WAITING_USERNAME;
            sendCancelable(chatId, "🔑 新規ログイン\n\nログインするアカウントの @username を入力してください:");

        } else if (text.equals("login_by_pass")) {
            if (session.loginUsername == null || session.loginUsername.isEmpty()) {
                showAccountsMenu(chatId);
                return;
            }
            session.state = ConversationSession.State.LOGIN_WAITING_PASSWORD;
            db.saveSession(chatId, session.serialize());
            sendCancelable(chatId, "🔐 @" + session.loginUsername + " のパスワードを入力してください:");

        } else if (text.equals("login_by_manual")) {
            if (session.loginUsername == null || session.loginUsername.isEmpty()) {
                showAccountsMenu(chatId);
                return;
            }
            String manualUsername = session.loginUsername;
            session.state = ConversationSession.State.LOGIN_WAITING_MANUAL;
            db.saveSession(chatId, session.serialize());
            sendMessage(chatId, "🌐 @" + manualUsername + " の手動ログインを準備中...");
            seleniumExecutor.submit(() -> startManualLogin(chatId, manualUsername, session));

        } else if (text.equals("login_by_cookie")) {
            if (session.loginUsername == null || session.loginUsername.isEmpty()) {
                showAccountsMenu(chatId);
                return;
            }
            sendMessage(chatId,
                "🍪 Cookie でログインする場合は以下のコマンドを送ってください:\n\n"
                + "/set_token @" + session.loginUsername + " <auth_token> <ct0>\n\n"
                + "auth_token と ct0 はブラウザの開発者ツール → Application → Cookies → twitter.com から取得できます。");

        } else if (text.startsWith("/login ")) {
            String username = text.substring(7).trim().replaceFirst("^@", "");
            session.reset();
            session.loginUsername = username;
            session.state = ConversationSession.State.LOGIN_WAITING_MANUAL;
            sendMessage(chatId, "🌐 @" + username + " の手動ログインを準備中...");
            seleniumExecutor.submit(() -> startManualLogin(chatId, username, session));

        } else if (text.startsWith("switch:")) {
            String username = text.substring(7);
            sendMessage(chatId, "🔄 アカウント切り替え中: @" + username + " ...");
            seleniumExecutor.submit(() -> handleSwitch(chatId, username));

        } else if (text.startsWith("/switch ")) {
            String username = text.substring(8).trim().replaceFirst("^@", "");
            sendMessage(chatId, "🔄 アカウント切り替え中: @" + username + " ...");
            seleniumExecutor.submit(() -> handleSwitch(chatId, username));

        } else if (text.startsWith("logout_ask:")) {
            String username = text.substring(11);
            sendMenuMessage(chatId, "🗑 @" + username + " のCookieを削除しますか？",
                List.of(List.<String[]>of(new String[]{"✅ 削除する",   "logout_do:" + username},
                                new String[]{"⬅️ 戻る",       "accounts"})));

        } else if (text.startsWith("logout_do:")) {
            String username = text.substring(10);
            handleLogout(chatId, username);
            showAccountsMenu(chatId);

        } else if (text.startsWith("/logout ")) {
            String username = text.substring(8).trim().replaceFirst("^@", "");
            handleLogout(chatId, username);
            showAccountsMenu(chatId);

        } else if (text.startsWith("/delete ")) {
            String url = stripBrackets(text.substring(8).trim());
            sendMessage(chatId, "削除中...");
            seleniumExecutor.submit(() -> handleDelete(chatId, url));

        } else if (text.equals("/cancel")) {
            sendMessage(chatId, "現在進行中の操作はありません。");
            showMainMenu(chatId);

        } else if (text.equals("/ping")) {
            sendMessage(chatId, "Pong!");

        } else if (text.startsWith("/set_token ")) {
            String[] parts = text.substring(11).trim().split("\\s+", 3);
            if (parts.length < 3) {
                sendMessage(chatId, "⚠️ 使い方: /set_token @username auth_token ct0");
            } else {
                String uname = parts[0].replaceFirst("^@", "");
                String authToken = parts[1];
                String ct0 = parts[2];
                sendMessage(chatId, "🔑 @" + uname + " のトークンでログイン中...");
                seleniumExecutor.submit(() -> handleSetToken(chatId, uname, authToken, ct0));
            }

        // X.com URL → 自動削除確認
        } else if (isTwitterUrl(text)) {
            String url = stripBrackets(text);
            session.tweetContent = url;
            session.state = ConversationSession.State.CONFIRMING;
            sendMessageWithKeyboard(chatId,
                    "🗑 このツイートを削除しますか？\n" + url,
                    "/confirm_delete", "/cancel");

        } else if (!text.startsWith("/")) {
            showMainMenu(chatId);

        } else {
            showMainMenu(chatId);
        }

        // セッション状態を DB に保存（再起動後も復元できるように）
        ConversationSession current = sessions.get(chatId);
        if (current != null && current.state == ConversationSession.State.IDLE) {
            db.deleteSession(chatId);
        } else if (current != null) {
            db.saveSession(chatId, current.serialize());
        }
    }

    private void handleConversation(long chatId, String text, ConversationSession session) {
        if (text.equals("/cancel")) {
            session.reset();
            db.deleteSession(chatId);
            sendMessage(chatId, "キャンセルしました。");
            return;
        }

        switch (session.state) {

            // ---- URL削除確認 ----
            case CONFIRMING -> {
                if (text.equals("/confirm_delete")) {
                    String url = session.tweetContent;
                    session.reset();
                    sendMessage(chatId, "削除中...");
                    seleniumExecutor.submit(() -> handleDelete(chatId, url));
                } else {
                    sendMessage(chatId, "/confirm_delete で確定、/cancel でキャンセルしてください。");
                }
            }

            // ---- 一括スケジュールウィザード ----
            case BATCH_WAITING_START -> {
                LocalTime t = parseStrictTime(text.trim());
                if (t == null) {
                    sendMessage(chatId, "⚠️ 時間の形式が正しくありません。HH:MM形式で入力してください（例：09:00）");
                    return;
                }
                session.batchStartTime = t;
                session.state = ConversationSession.State.BATCH_WAITING_END;
                sendMessage(chatId, "② 終了時間を教えてください\n（例: 21:00）");
            }
            case BATCH_WAITING_END -> {
                LocalTime t = parseStrictTime(text.trim());
                if (t == null) {
                    sendMessage(chatId, "⚠️ 時間の形式が正しくありません。HH:MM形式で入力してください（例：09:00）");
                    return;
                }
                session.batchEndTime = t;
                session.state = ConversationSession.State.BATCH_WAITING_INTERVAL;
                sendMessage(chatId, "③ 投稿間隔（分）を教えてください\n（15〜240で入力してください。例: 30）");
            }
            case BATCH_WAITING_INTERVAL -> {
                String err = validateInterval(text.trim());
                if (err != null) {
                    sendMessage(chatId, err);
                    return;
                }
                session.batchIntervalMinutes = Integer.parseInt(text.trim());
                session.state = ConversationSession.State.BATCH_WAITING_DELETE;
                sendMessage(chatId, "④ 削除までの時間（分）を教えてください\n（1〜1440で入力してください。例: 60）");
            }
            case BATCH_WAITING_DELETE -> {
                String err = validateDeleteTime(text.trim());
                if (err != null) {
                    sendMessage(chatId, err);
                    return;
                }
                session.batchDeleteAfterMinutes = Integer.parseInt(text.trim());
                session.state = ConversationSession.State.BATCH_WAITING_CONTENT;
                sendMessage(chatId,
                        "⑤ 投稿内容を入力してください\n"
                                + "（改行を含む複数行も1ツイートとして投稿されます）\n\n"
                                + "例:\n都内・東京\n埼玉川口\nニコパフ　小売　業販");
            }
            case BATCH_WAITING_CONTENT -> {
                // 改行を含む全体を1ツイートとして扱う（分割しない）
                String content = text.trim();
                String contentErr = validateContent(content);
                if (contentErr != null) {
                    sendMessage(chatId, contentErr);
                    return;
                }
                session.batchContents = List.of(content);

                // 件数チェック
                int count = session.calcBatchCount();
                int todayExisting = db.getTodayTotalScheduled(chatId);
                if (todayExisting + count > MAX_DAILY) {
                    sendMessage(chatId,
                            "❌ 1日" + MAX_DAILY + "件の上限を超えます\n"
                                    + "現在の予約: " + todayExisting + "件\n"
                                    + "追加しようとした件数: " + count + "件\n"
                                    + "投稿間隔を広げるか時間範囲を狭めてください。\n\n"
                                    + "/cancel でキャンセル後に再設定してください。");
                    return;
                }

                session.state = ConversationSession.State.BATCH_CONFIRMING;
                sendMessageWithKeyboard(chatId, session.batchConfirmText(), "/confirm", "/cancel");
            }
            case BATCH_CONFIRMING -> {
                if (text.equals("/confirm")) {
                    String err = tweetScheduler.scheduleBatch(
                            chatId,
                            session.batchStartTime,
                            session.batchEndTime,
                            session.batchIntervalMinutes,
                            session.batchContents,
                            session.batchDeleteAfterMinutes);
                    if (err != null) sendMessage(chatId, err);
                    session.reset();
                } else {
                    sendMessage(chatId, "/confirm で確定、/cancel でキャンセルしてください。");
                }
            }

            case LOGIN_WAITING_USERNAME -> {
                String username = text.trim().replaceFirst("^@", "");
                if (username.isEmpty()) {
                    sendMessage(chatId, "⚠️ @username を入力してください:");
                    return;
                }
                session.loginUsername = username;
                session.state = ConversationSession.State.IDLE;
                db.deleteSession(chatId);
                // 保存済みトークンがあれば自動ログイン
                Database.TokenRecord saved = db.loadTokens(username);
                if (saved != null) {
                    sendMessage(chatId, "🍪 @" + username + " の保存済みトークンでログイン中...");
                    String u = username;
                    seleniumExecutor.submit(() -> handleSetToken(chatId, u, saved.authToken(), saved.ct0()));
                } else {
                    sendMenuMessage(chatId,
                        "🔑 @" + username + " のログイン方法を選択してください:",
                        List.of(
                            List.<String[]>of(
                                new String[]{"🔐 パスワード", "login_by_pass"},
                                new String[]{"🍪 Cookie (auth_token)", "login_by_cookie"}
                            ),
                            List.<String[]>of(
                                new String[]{"🖥 手動ログイン (noVNC)", "login_by_manual"}
                            ),
                            List.<String[]>of(
                                new String[]{"⬅️ 戻る", "accounts"}
                            )
                        ));
                }
            }

            case LOGIN_WAITING_PASSWORD -> {
                String username = session.loginUsername;
                String password = text;
                session.state = ConversationSession.State.IDLE;
                sendMessage(chatId, "ログイン中: @" + username + " ...\n（ボット検知回避を適用中）");
                seleniumExecutor.submit(() -> {
                    try {
                        TwitterBot.LoginResult result = twitterBot.loginAccount(username, password);
                        switch (result) {
                            case SUCCESS -> {
                                String cookiesJson = twitterBot.getCookiesJson();
                                db.saveCookies(username, cookiesJson);
                                session.reset();
                                db.deleteSession(chatId);
                                sendMessage(chatId, "✅ @" + username + " ログイン成功！\nCookieを保存しました。");
                            }
                            case NEEDS_2FA -> {
                                session.loginUsername = username;
                                session.state = ConversationSession.State.LOGIN_WAITING_2FA;
                                db.saveSession(chatId, session.serialize());
                                byte[] ss = twitterBot.takeScreenshot();
                                if (ss != null) sendPhoto(chatId, ss, "2FA認証画面");
                                sendMessage(chatId, "🔐 認証コード（TOTP/メール）を入力してください:");
                            }
                            case NEEDS_SMS -> {
                                session.loginUsername = username;
                                session.state = ConversationSession.State.LOGIN_WAITING_SMS;
                                db.saveSession(chatId, session.serialize());
                                byte[] ss = twitterBot.takeScreenshot();
                                if (ss != null) sendPhoto(chatId, ss, "SMS認証画面");
                                sendMessage(chatId, "📱 SMS認証が必要です。\n携帯電話に届いた認証コードを入力してください:");
                            }
                            case FAILED -> {
                                byte[] ss = twitterBot.takeScreenshot();
                                if (ss != null) sendPhoto(chatId, ss, "ログイン失敗画面");
                                session.reset();
                                db.deleteSession(chatId);
                                sendMessage(chatId, "❌ ログイン失敗。スクリーンショットを確認してください。\n/login @" + username + " で再試行できます。");
                            }
                        }
                    } catch (Exception e) {
                        byte[] ss = twitterBot.takeScreenshot();
                        if (ss != null) sendPhoto(chatId, ss, "エラー時の画面");
                        session.reset();
                        db.deleteSession(chatId);
                        sendMessage(chatId, "❌ ログインエラー: " + e.getMessage());
                    }
                });
            }

            case LOGIN_WAITING_2FA -> {
                String username = session.loginUsername;
                String code = text.trim();
                sendMessage(chatId, "2FAコード送信中...");
                seleniumExecutor.submit(() -> {
                    try {
                        TwitterBot.LoginResult result = twitterBot.submit2FA(code);
                        if (result == TwitterBot.LoginResult.SUCCESS) {
                            String cookiesJson = twitterBot.getCookiesJson();
                            db.saveCookies(username, cookiesJson);
                            session.reset();
                            db.deleteSession(chatId);
                            sendMessage(chatId, "✅ @" + username + " 2FA認証成功！\nCookieを保存しました。");
                        } else {
                            byte[] ss = twitterBot.takeScreenshot();
                            if (ss != null) sendPhoto(chatId, ss, "2FA失敗画面");
                            session.reset();
                            db.deleteSession(chatId);
                            sendMessage(chatId, "❌ 2FA認証失敗。/login @" + username + " から再試行してください。");
                        }
                    } catch (Exception e) {
                        session.reset();
                        db.deleteSession(chatId);
                        sendMessage(chatId, "❌ 2FAエラー: " + e.getMessage());
                    }
                });
            }

            case LOGIN_WAITING_SMS -> {
                String username = session.loginUsername;
                String code = text.trim();
                sendMessage(chatId, "SMS認証コード送信中...");
                seleniumExecutor.submit(() -> {
                    try {
                        TwitterBot.LoginResult result = twitterBot.submitSmsCode(code);
                        if (result == TwitterBot.LoginResult.SUCCESS) {
                            String cookiesJson = twitterBot.getCookiesJson();
                            db.saveCookies(username, cookiesJson);
                            session.reset();
                            db.deleteSession(chatId);
                            sendMessage(chatId, "✅ @" + username + " SMS認証成功！\nCookieを保存しました。");
                        } else {
                            byte[] ss = twitterBot.takeScreenshot();
                            if (ss != null) sendPhoto(chatId, ss, "SMS認証失敗画面");
                            session.reset();
                            db.deleteSession(chatId);
                            sendMessage(chatId, "❌ SMS認証失敗。/login @" + username + " から再試行してください。");
                        }
                    } catch (Exception e) {
                        session.reset();
                        db.deleteSession(chatId);
                        sendMessage(chatId, "❌ SMSエラー: " + e.getMessage());
                    }
                });
            }
        }
    }

    // ===================== コマンドハンドラ =====================

    private void handleTweet(long chatId, String text) {
        try {
            String url = twitterBot.postTweet(text);
            db.saveTweet(url, text);
            sendMessage(chatId, "✅ 投稿しました!\n" + url);

            try {
                TwitterBot.ShadowBanResult ban = twitterBot.checkShadowBan();
                if (ban.hasBan()) sendMessage(chatId, "⚠️ シャドウBAN検知:\n" + ban.summary());
            } catch (Exception e) {
                System.err.println("[Bot] シャドウBANチェックエラー: " + e.getMessage());
            }
        } catch (Exception e) {
            sendMessage(chatId, "❌ 投稿エラー: " + e.getMessage());
        }
    }

    private void handleDelete(long chatId, String url) {
        try {
            twitterBot.deleteTweet(url);
            db.markDeleted(url);
            sendMessage(chatId, "🗑 削除しました:\n" + url);
        } catch (Exception e) {
            sendMessage(chatId, "❌ 削除エラー: " + e.getMessage());
        }
    }

    private void handleStatus(long chatId) {
        Database.ScheduleStatus s = tweetScheduler.getStatus(chatId);
        String next = s.nextTime() != null ? s.nextTime() : "なし";
        sendMessage(chatId,
                "📊 本日のスケジュール\n\n"
                        + "✅ 投稿済み: " + s.posted() + "件\n"
                        + "⏳ 予約中:   " + s.pending() + "件\n"
                        + "🗑 削除済み: " + s.deleted() + "件\n"
                        + "⏰ 次回投稿: " + next + "\n\n"
                        + "📋 予約一覧 → /list");
    }

    private void handleList(long chatId) {
        // 予約中リスト
        List<Database.PendingItem> pending = tweetScheduler.getPending(chatId);
        // 直近履歴
        List<Database.TweetRecord> recent = db.getRecentTweets(5);

        StringBuilder sb = new StringBuilder();

        if (!pending.isEmpty()) {
            sb.append("📋 予約一覧（").append(pending.size()).append("件）\n\n");
            int i = 1;
            for (Database.PendingItem item : pending) {
                sb.append(i++).append(". ").append(item.scheduledTime())
                  .append(" 「").append(item.shortContent()).append("」\n");
            }
            sb.append("\n全キャンセル → /cancel_all\n");
        } else {
            sb.append("⏳ 予約中の投稿はありません\n");
        }

        if (!recent.isEmpty()) {
            sb.append("\n📝 最近の投稿（最大5件）\n\n");
            for (int i = 0; i < recent.size(); i++) {
                sb.append(i + 1).append(". ").append(recent.get(i)).append("\n\n");
            }
        }

        sendMessage(chatId, sb.toString().trim());
    }

    // ===================== メニュー表示 =====================

    private void showMainMenu(long chatId) {
        sendMenuMessage(chatId, "🤖 AutoTweetWork — メニュー",
            List.of(
                List.<String[]>of(new String[]{"📅 一括スケジュール", "batch"},
                        new String[]{"🐦 即時投稿",         "tweet"}),
                List.<String[]>of(new String[]{"📊 ステータス",       "status"},
                        new String[]{"📋 予約一覧",         "list"}),
                List.<String[]>of(new String[]{"🔑 アカウント管理",   "accounts"},
                        new String[]{"🕵️ シャドウBANチェック", "shadowban"}),
                List.<String[]>of(new String[]{"❌ 全予約キャンセル", "cancel_all_confirm"})
            ));
    }

    private void sendCancelable(long chatId, String text) {
        sendMenuMessage(chatId, text,
            List.of(List.<String[]>of(new String[]{"❌ キャンセル", "/cancel"})));
    }

    private void showAccountsMenu(long chatId) {
        List<Database.AccountRecord> accounts = db.listAccounts();
        List<List<String[]>> rows = new java.util.ArrayList<>();

        rows.add(List.<String[]>of(new String[]{"➕ 新規ログイン", "login_new"}));

        for (Database.AccountRecord a : accounts) {
            rows.add(List.<String[]>of(
                new String[]{"🔄 @" + a.username(), "switch:" + a.username()},
                new String[]{"🗑 削除",             "logout_ask:" + a.username()}
            ));
        }

        rows.add(List.<String[]>of(new String[]{"⬅️ メニューへ戻る", "menu"}));

        String header = accounts.isEmpty()
                ? "🔑 アカウント管理\n\n保存済みアカウントはありません。"
                : "🔑 アカウント管理\n\n保存済み: " + accounts.size() + " アカウント\n"
                  + "🔄 = 切り替え  🗑 = Cookie削除";
        sendMenuMessage(chatId, header, rows);
    }

    private void startManualLogin(long chatId, String username, ConversationSession session) {
        CleanBrowserLogin cleanBrowser = new CleanBrowserLogin(username);
        try {
            // Selenium Chrome ではなく素の Chrome でログインページを開く
            // → $cdc_ 変数や navigator.webdriver が存在しないため Twitter に検知されない
            cleanBrowser.start();
            String vncUrl = vncManager.start();
            sendMessage(chatId,
                "🖥 ブラウザでURLを開いてTwitterにログインしてください:\n\n"
                + vncUrl + "\n\n"
                + "⚠️ ボット検知を避けるため通常の Chrome で起動しています。\n"
                + "ログイン完了後、自動でCookieを保存します。\n"
                + "（タイムアウト: 10分）");

            // バックグラウンドで /home を監視（CDP でポーリング）
            CleanBrowserLogin ref = cleanBrowser;
            Thread watcher = new Thread(() -> {
                long deadline = System.currentTimeMillis() + 10 * 60 * 1000L;
                while (System.currentTimeMillis() < deadline) {
                    try { Thread.sleep(3000); } catch (InterruptedException e) { break; }
                    String[] cookies = ref.tryExtractCookies();
                    if (cookies != null) {
                        String authToken = cookies[0];
                        String ct0 = cookies[1];
                        db.saveTokens(username, authToken, ct0);
                        // Selenium Chrome にもクッキーを注入して切り替え完了
                        try {
                            twitterBot.loginWithToken(username, authToken, ct0);
                            db.saveCookies(username, twitterBot.getCookiesJson());
                        } catch (Exception e) {
                            System.err.println("[Login] Selenium Cookie注入失敗: " + e.getMessage());
                        }
                        ref.stop();
                        vncManager.stop();
                        session.reset();
                        db.deleteSession(chatId);
                        sendMessage(chatId, "✅ @" + username + " ログイン成功！\nCookieを保存しました。");
                        showAccountsMenu(chatId);
                        return;
                    }
                }
                // タイムアウト
                ref.stop();
                vncManager.stop();
                session.reset();
                db.deleteSession(chatId);
                sendMessage(chatId, "⏰ タイムアウト（10分）。再度「新規ログイン」を押してください。");
                showAccountsMenu(chatId);
            }, "manual-login-watcher");
            watcher.setDaemon(true);
            watcher.start();

        } catch (Exception e) {
            cleanBrowser.stop();
            vncManager.stop();
            session.reset();
            sendMessage(chatId, "❌ ブラウザ起動エラー: " + e.getMessage());
        }
    }

    private void handleAccounts(long chatId) {
        List<Database.AccountRecord> accounts = db.listAccounts();
        if (accounts.isEmpty()) {
            sendMessage(chatId, "保存済みアカウントはありません。\n/login @username でログインしてください。");
            return;
        }
        StringBuilder sb = new StringBuilder("📋 保存済みアカウント一覧\n\n");
        int i = 1;
        for (Database.AccountRecord a : accounts) {
            sb.append(i++).append(". @").append(a.username())
              .append(a.hasToken() ? " 🔑" : "")
              .append("\n   保存日時: ").append(a.savedAt()).append("\n\n");
        }
        sb.append("切り替え: /switch @username\n削除: /logout @username\nトークン設定: /set_token @username auth_token ct0");
        sendMessage(chatId, sb.toString().trim());
    }

    private void handleSwitch(long chatId, String username) {
        String cookiesJson = db.loadCookies(username);
        // Cookie がなければ保存済みトークンで自動ログイン
        if (cookiesJson == null || cookiesJson.isBlank()) {
            Database.TokenRecord saved = db.loadTokens(username);
            if (saved != null) {
                sendMessage(chatId, "🍪 @" + username + " の保存済みトークンでログイン中...");
                handleSetToken(chatId, username, saved.authToken(), saved.ct0());
            } else {
                sendMessage(chatId, "❌ @" + username + " のCookieが見つかりません。\n/login @" + username + " でログインしてください。");
            }
            return;
        }
        try {
            twitterBot.applyCookies(cookiesJson);
            String currentUrl = twitterBot.getDriver().getCurrentUrl();
            if (currentUrl.contains("/login") || currentUrl.contains("/i/flow")) {
                // Cookie 無効 → 保存済みトークンにフォールバック
                Database.TokenRecord saved = db.loadTokens(username);
                if (saved != null) {
                    sendMessage(chatId, "🔄 Cookieが無効。保存済みトークンで再ログイン中...");
                    handleSetToken(chatId, username, saved.authToken(), saved.ct0());
                } else {
                    sendMessage(chatId, "⚠️ @" + username + " のCookieが無効です。\n/set_token か /login で再ログインしてください。");
                }
            } else {
                twitterBot.setUsername(username);
                sendMessage(chatId, "✅ @" + username + " に切り替えました。");
            }
        } catch (Exception e) {
            sendMessage(chatId, "❌ アカウント切り替えエラー: " + e.getMessage());
        }
    }

    private void handleLogout(long chatId, String username) {
        boolean deleted = db.deleteCookies(username);
        if (deleted) {
            sendMessage(chatId, "🗑 @" + username + " のCookieを削除しました。");
        } else {
            sendMessage(chatId, "❌ @" + username + " のCookieが見つかりません。");
        }
    }

    private void handleShadowBan(long chatId) {
        try {
            String username = twitterBot.getUsername();
            ExternalShadowBanChecker checker = new ExternalShadowBanChecker(twitterBot.getDriver());
            ExternalShadowBanChecker.Result result = checker.check(username);
            sendMessage(chatId, result.formatNotification(username));
        } catch (Exception e) {
            sendMessage(chatId, "❌ チェックエラー: " + e.getMessage());
        }
    }

    private void handleSetToken(long chatId, String username, String authToken, String ct0) {
        try {
            TwitterBot.LoginResult result = twitterBot.loginWithToken(username, authToken, ct0);
            if (result == TwitterBot.LoginResult.SUCCESS) {
                db.saveTokens(username, authToken, ct0);
                db.saveCookies(username, twitterBot.getCookiesJson());
                lastTokenExpiryNotifMs = 0; // 通知クールダウンをリセット
                twitterBot.setUsername(username);
                sendMessage(chatId, "✅ @" + username + " トークンログイン成功！\nCookieを保存しました。");
            } else {
                sendMessage(chatId, "❌ トークンが無効です。\nauth_token と ct0 を再確認してください。\n\n取得方法: ブラウザの開発者ツール → Application → Cookies → x.com");
            }
        } catch (Exception e) {
            sendMessage(chatId, "❌ トークンログインエラー: " + e.getMessage());
        }
    }

    private void notifyKnownChats(String message) {
        java.util.Set<Long> targets = knownChatIds.isEmpty() ? allowedChatIds : knownChatIds;
        for (long cid : targets) {
            sendMessage(cid, message);
        }
    }

    private String helpText() {
        return "🤖 AutoTweetWork Bot\n\n"
                + "/start, /batch         — 一括スケジュールウィザード\n"
                + "/tweet <テキスト>      — 即時投稿\n"
                + "/delete <URL>          — ツイート削除\n"
                + "/status                — 本日のスケジュール状況\n"
                + "/list                  — 予約一覧 + 直近履歴\n"
                + "/cancel                — ウィザードをキャンセル\n"
                + "/cancel_all            — 予約を全キャンセル\n"
                + "/shadowban             — シャドウBAN手動チェック\n"
                + "/ping                  — 疎通確認 (Pong!)\n"
                + "\n🔑 アカウント管理\n"
                + "/accounts              — 保存済みアカウント一覧\n"
                + "/switch @username      — アカウント切り替え\n"
                + "/set_token @username auth_token ct0  — Cookie注入ログイン\n"
                + "/login @username       — 手動ログイン後Cookie保存\n"
                + "/logout @username      — Cookie削除\n"
                + "\n/help                  — このメッセージ\n\n"
                + "💡 X.comのURLを送ると削除確認\n"
                + "💡 不可視文字は常時自動挿入されます";
    }

    // ===================== バリデーション =====================

    /**
     * HH:MM形式のみ許可（0-23時、0-59分）。不正な場合は null を返す。
     */
    static LocalTime parseStrictTime(String text) {
        if (text == null) return null;
        String t = text.trim();
        if (!t.matches("^[0-2][0-9]:[0-5][0-9]$")) return null;
        String[] parts = t.split(":");
        int h = Integer.parseInt(parts[0]);
        int m = Integer.parseInt(parts[1]);
        if (h > 23) return null;
        return LocalTime.of(h, m);
    }

    /**
     * 投稿間隔バリデーション（15〜240分）。
     * @return エラーメッセージ、問題なければ null
     */
    static String validateInterval(String text) {
        if (text == null || !text.trim().matches("^\\d+$"))
            return "⚠️ 投稿間隔は15〜240の数字で入力してください（例：30）";
        int v = Integer.parseInt(text.trim());
        if (v < 15 || v > 240)
            return "⚠️ 投稿間隔は15〜240の数字で入力してください（例：30）";
        return null;
    }

    /**
     * 削除時間バリデーション（1〜1440分）。
     * @return エラーメッセージ、問題なければ null
     */
    static String validateDeleteTime(String text) {
        if (text == null || !text.trim().matches("^\\d+$"))
            return "⚠️ 削除時間は1〜1440の数字で入力してください（例：60）";
        int v = Integer.parseInt(text.trim());
        if (v < 1 || v > 1440)
            return "⚠️ 削除時間は1〜1440の数字で入力してください（例：60）";
        return null;
    }

    /**
     * 投稿内容バリデーション（空文字・280文字超を拒否）。
     * @return エラーメッセージ、問題なければ null
     */
    static String validateContent(String text) {
        if (text == null || text.isBlank())
            return "⚠️ 投稿内容が空です";
        if (text.length() > 280)
            return "⚠️ 投稿内容が280文字を超えています（現在：" + text.length() + "文字）";
        return null;
    }

    // ===================== ユーティリティ =====================

    private boolean isTwitterUrl(String text) {
        String t = stripBrackets(text);
        return t.startsWith("https://x.com/") || t.startsWith("https://twitter.com/");
    }

    private String stripBrackets(String s) {
        return s.replaceAll("^<(.+)>$", "$1").trim();
    }

    // ===================== Telegram API =====================

    private String getUpdates(long offset, int timeoutSec) throws Exception {
        String url = BASE_URL + token + "/getUpdates?offset=" + offset
                + "&timeout=" + timeoutSec + "&allowed_updates=message";
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(timeoutSec + 10))
                .GET().build();

        HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString());
        if (res.statusCode() == 409) {
            System.err.println("[Bot] 409 Conflict — 他のセッションと競合 (ショートポーリングへ切替)");
            return null;
        }
        if (res.statusCode() != 200) {
            System.err.println("[Bot] HTTP " + res.statusCode());
            Thread.sleep(3000);
            return null;
        }
        return res.body();
    }

    public void sendMessage(long chatId, String text) {
        try {
            String encoded = URLEncoder.encode(text, StandardCharsets.UTF_8);
            String url = BASE_URL + token + "/sendMessage?chat_id=" + chatId + "&text=" + encoded;
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(10))
                    .GET().build();
            http.send(req, HttpResponse.BodyHandlers.ofString());
        } catch (Exception e) {
            System.err.println("[Bot] sendMessage エラー: " + e.getMessage());
        }
    }

    void sendPhoto(long chatId, byte[] imageBytes, String caption) {
        try {
            String boundary = "----FormBoundary" + UUID.randomUUID().toString().replace("-", "");
            String captionPart = "--" + boundary + "\r\n"
                    + "Content-Disposition: form-data; name=\"caption\"\r\n\r\n"
                    + caption + "\r\n";
            String chatIdPart = "--" + boundary + "\r\n"
                    + "Content-Disposition: form-data; name=\"chat_id\"\r\n\r\n"
                    + chatId + "\r\n";
            String photoHeader = "--" + boundary + "\r\n"
                    + "Content-Disposition: form-data; name=\"photo\"; filename=\"screenshot.png\"\r\n"
                    + "Content-Type: image/png\r\n\r\n";
            String closing = "\r\n--" + boundary + "--\r\n";

            byte[] headerBytes = (chatIdPart + captionPart + photoHeader).getBytes(StandardCharsets.UTF_8);
            byte[] closingBytes = closing.getBytes(StandardCharsets.UTF_8);
            byte[] body = new byte[headerBytes.length + imageBytes.length + closingBytes.length];
            System.arraycopy(headerBytes, 0, body, 0, headerBytes.length);
            System.arraycopy(imageBytes, 0, body, headerBytes.length, imageBytes.length);
            System.arraycopy(closingBytes, 0, body, headerBytes.length + imageBytes.length, closingBytes.length);

            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(BASE_URL + token + "/sendPhoto"))
                    .timeout(Duration.ofSeconds(15))
                    .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                    .build();
            http.send(req, HttpResponse.BodyHandlers.ofString());
        } catch (Exception e) {
            System.err.println("[Bot] sendPhoto エラー: " + e.getMessage());
        }
    }

    /**
     * [✅ 確定] [❌ キャンセル] インラインキーボード付きメッセージを送信する
     */
    private void sendMessageWithKeyboard(long chatId, String text,
                                         String confirmData, String cancelData) {
        sendMenuMessage(chatId, text,
                List.of(List.<String[]>of(new String[]{"✅ 確定", confirmData},
                                new String[]{"❌ キャンセル", cancelData})));
    }

    /**
     * 汎用インラインキーボード付きメッセージ送信。
     * rows: List of rows. 各 row は String[]{label, callback_data} の List。
     */
    private void sendMenuMessage(long chatId, String text, List<List<String[]>> rows) {
        try {
            StringBuilder kb = new StringBuilder("{\"inline_keyboard\":[");
            for (int r = 0; r < rows.size(); r++) {
                if (r > 0) kb.append(",");
                kb.append("[");
                List<String[]> row = rows.get(r);
                for (int i = 0; i < row.size(); i++) {
                    if (i > 0) kb.append(",");
                    kb.append("{\"text\":\"").append(escapeKbJson(row.get(i)[0])).append("\","
                            + "\"callback_data\":\"").append(escapeKbJson(row.get(i)[1])).append("\"}");
                }
                kb.append("]");
            }
            kb.append("]}");
            String url = BASE_URL + token + "/sendMessage?chat_id=" + chatId
                    + "&text=" + URLEncoder.encode(text, StandardCharsets.UTF_8)
                    + "&reply_markup=" + URLEncoder.encode(kb.toString(), StandardCharsets.UTF_8);
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(url)).timeout(Duration.ofSeconds(10)).GET().build();
            http.send(req, HttpResponse.BodyHandlers.ofString());
        } catch (Exception e) {
            System.err.println("[Bot] sendMenuMessage エラー: " + e.getMessage());
        }
    }

    private static String escapeKbJson(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    /** callback_query のローディングスピナーを消す */
    private void answerCallbackQuery(String callbackQueryId) {
        try {
            String url = BASE_URL + token + "/answerCallbackQuery?callback_query_id="
                    + URLEncoder.encode(callbackQueryId, StandardCharsets.UTF_8);
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(5))
                    .GET().build();
            http.send(req, HttpResponse.BodyHandlers.ofString());
        } catch (Exception e) {
            System.err.println("[Bot] answerCallbackQuery エラー: " + e.getMessage());
        }
    }

    // ===================== JSON パース =====================

    private long parseAndDispatch(String json, long currentOffset) {
        long maxId = currentOffset - 1;
        int pos = 0;
        while (true) {
            int updateStart = json.indexOf("\"update_id\"", pos);
            if (updateStart < 0) break;

            long updateId = parseLong(json, updateStart + "\"update_id\":".length());
            if (updateId > maxId) maxId = updateId;

            long chatId = 0;
            String text = null;
            String callbackQueryId = null;

            // --- callback_query を優先してチェック（inline button の場合）
            int cbqIdx = json.indexOf("\"callback_query\"", updateStart);
            if (cbqIdx > 0) {
                // callback_query.id
                int cbqIdIdx = json.indexOf("\"id\"", cbqIdx);
                if (cbqIdIdx > 0) {
                    int q1 = json.indexOf('"', cbqIdIdx + "\"id\":".length());
                    if (q1 > 0) {
                        int q2 = findClosingQuote(json, q1 + 1);
                        if (q2 > q1) callbackQueryId = json.substring(q1 + 1, q2);
                    }
                }
                // callback_query.data → コマンドとして使用
                int dataIdx = json.indexOf("\"data\"", cbqIdx);
                if (dataIdx > 0) {
                    int q1 = json.indexOf('"', dataIdx + "\"data\":".length());
                    if (q1 > 0) {
                        int q2 = findClosingQuote(json, q1 + 1);
                        if (q2 > q1) text = unescapeJson(json.substring(q1 + 1, q2));
                    }
                }
                // callback_query.message.chat.id から chatId を取得
                int msgIdx = json.indexOf("\"message\"", cbqIdx);
                if (msgIdx > 0) {
                    int chatIdx = json.indexOf("\"chat\"", msgIdx);
                    if (chatIdx > 0) {
                        int idIdx = json.indexOf("\"id\"", chatIdx);
                        if (idIdx > 0) chatId = parseLong(json, idIdx + "\"id\":".length());
                    }
                }
                // chatId が取れない場合は callback_query.from.id から補完
                if (chatId == 0) {
                    int fromIdx = json.indexOf("\"from\"", cbqIdx);
                    if (fromIdx > 0) {
                        int idIdx = json.indexOf("\"id\"", fromIdx);
                        if (idIdx > 0) chatId = parseLong(json, idIdx + "\"id\":".length());
                    }
                }
            } else {
                // --- 通常メッセージの処理
                int chatIdIdx = json.indexOf("\"chat\"", updateStart);
                if (chatIdIdx > 0) {
                    int idIdx = json.indexOf("\"id\"", chatIdIdx);
                    if (idIdx > 0) chatId = parseLong(json, idIdx + "\"id\":".length());
                }
                int textIdx = json.indexOf("\"text\"", updateStart);
                if (textIdx > 0) {
                    int q1 = json.indexOf('"', textIdx + "\"text\":".length());
                    if (q1 > 0) {
                        int q2 = findClosingQuote(json, q1 + 1);
                        if (q2 > q1) text = unescapeJson(json.substring(q1 + 1, q2));
                    }
                }
            }

            if (chatId != 0 && text != null) {
                if (callbackQueryId != null) answerCallbackQuery(callbackQueryId);
                dispatchCommand(chatId, text);
            }
            pos = updateStart + 1;
        }
        return maxId;
    }

    /** JSON のバックスラッシュエスケープ（uXXXX Unicode / n / t / " など）を正しく展開する */
    private String unescapeJson(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        int i = 0;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) {
                char next = s.charAt(i + 1);
                switch (next) {
                    case 'n'  -> { sb.append('\n');  i += 2; }
                    case 'r'  -> { sb.append('\r');  i += 2; }
                    case 't'  -> { sb.append('\t');  i += 2; }
                    case '"'  -> { sb.append('"');   i += 2; }
                    case '\\' -> { sb.append('\\');  i += 2; }
                    case '/'  -> { sb.append('/');   i += 2; }
                    case 'b'  -> { sb.append('\b');  i += 2; }
                    case 'f'  -> { sb.append('\f');  i += 2; }
                    case 'u'  -> {
                        if (i + 5 < s.length()) {
                            String hex = s.substring(i + 2, i + 6);
                            try {
                                sb.append((char) Integer.parseInt(hex, 16));
                                i += 6;
                            } catch (NumberFormatException e) {
                                sb.append(c); i++;
                            }
                        } else { sb.append(c); i++; }
                    }
                    default -> { sb.append(c); i++; }
                }
            } else {
                sb.append(c); i++;
            }
        }
        return sb.toString();
    }

    private long parseLong(String s, int from) {
        int i = from;
        while (i < s.length() && (s.charAt(i) == ' ' || s.charAt(i) == ':')) i++;
        int start = i;
        while (i < s.length() && Character.isDigit(s.charAt(i))) i++;
        if (i == start) return -1;
        try { return Long.parseLong(s.substring(start, i)); }
        catch (NumberFormatException e) { return -1; }
    }

    private int findClosingQuote(String s, int from) {
        for (int i = from; i < s.length(); i++) {
            if (s.charAt(i) == '\\') { i++; continue; }
            if (s.charAt(i) == '"') return i;
        }
        return -1;
    }
}
