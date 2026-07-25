package com.autotweet;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Telegram Bot — 独自ポーリング実装
 *
 * コマンド:
 *   /menu — ボタンメニュー
 *   /start, /batch — 一括スケジュールウィザード
 *   /post — 挨拶文 + 定型文で投稿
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
    private static final Path ACCOUNT_PROFILE_ROOT = Path.of("C:\\profiles");

    private record InlineButton(String text, String callbackData) {}

    private final String token;
    private final long allowedChatId;
    private final TwitterBot twitterBot;
    private final Database db;
    private final TweetScheduler tweetScheduler;
    private final HttpClient http;
    private final ExecutorService seleniumExecutor = Executors.newSingleThreadExecutor();
    private final ScheduledExecutorService heartbeat = Executors.newSingleThreadScheduledExecutor();
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean accountSwitching = new AtomicBoolean(false);
    private final BanCheckService banCheckService;

    private final ConcurrentHashMap<Long, ConversationSession> sessions = new ConcurrentHashMap<>();

    public BotHandler(String token, String botUsername, long allowedChatId,
                      TwitterBot twitterBot, Database db) {
        this.token = token;
        this.allowedChatId = allowedChatId;
        this.twitterBot = twitterBot;
        this.db = db;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();
        this.tweetScheduler  = new TweetScheduler(seleniumExecutor, twitterBot, db, this::sendMessage);
        this.banCheckService = BanCheckService.createProduction(db);

        // Chrome keepalive: 5分ごとに生存確認。死んでいれば seleniumExecutor 上で再起動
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
        });
    }

    // ===================== ポーリングループ =====================

    public void start() {
        running.set(true);
        long offset = 0;
        System.out.println("[Bot] ポーリング開始");

        while (running.get()) {
            try {
                String json = getUpdates(offset, 30);
                if (json == null) continue;
                long maxId = parseAndDispatch(json, offset);
                if (maxId >= offset) offset = maxId + 1;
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
        if (allowedChatId != 0 && chatId != allowedChatId) {
            sendMessage(chatId, "このチャットは許可されていません。");
            return;
        }

        String text = rawText.trim().replaceAll("^<(.+)>$", "$1");
        System.out.println("[Bot] 受信 [" + chatId + "]: " + text);

        ConversationSession session = sessions.computeIfAbsent(chatId, id -> new ConversationSession());

        // 対話中のメッセージを先にハンドル
        if (session.state != ConversationSession.State.IDLE) {
            handleConversation(chatId, text, session);
            persistSession(chatId, session);
            return;
        }

        // /コマンド
        if (text.equals("/menu")) {
            sendTopMenu(chatId);
        } else if (text.equals("/menu_accounts")) {
            sendAccountMenu(chatId);
        } else if (text.equals("/menu_greetings")) {
            sendGreetingMenu(chatId);
        } else if (text.equals("/menu_status")) {
            sendStatusMenu(chatId);
        } else if (text.equals("/tweet") || text.equals("/tweet_prompt")) {
            session.reset();
            session.state = ConversationSession.State.WAITING_TWEET_TEXT;
            sendMessage(chatId, "✍️ 投稿本文を入力してください。\n/cancel で中止できます。");
        } else if (text.equals("/addaccount") || text.equals("/addaccount_prompt")) {
            session.reset();
            session.state = ConversationSession.State.WAITING_ADD_ACCOUNT;
            sendMessage(chatId, "👤 追加するアカウント名を入力してください。\n例: account_name\n/cancel で中止できます。");
        } else if (text.equals("/addgreeting") || text.equals("/addgreeting_prompt")) {
            session.reset();
            session.state = ConversationSession.State.WAITING_ADD_GREETING;
            sendMessage(chatId, "💬 追加する挨拶文を入力してください。\n/cancel で中止できます。");
        } else if (text.equals("/delete") || text.equals("/delete_prompt")) {
            session.reset();
            session.state = ConversationSession.State.WAITING_DELETE_URL;
            sendMessage(chatId, "🗑 削除するX/TwitterのURLを送ってください。\n/cancel で中止できます。");
        } else if (text.equals("/use_select")) {
            sendAccountSelectionMenu(chatId, false);
        } else if (text.equals("/removeaccount_select")) {
            sendAccountSelectionMenu(chatId, true);
        } else if (text.equals("/removegreeting_select")) {
            sendGreetingRemovalMenu(chatId);
        } else if (text.equals("/start") || text.equals("/batch")) {
            session.reset();
            session.state = ConversationSession.State.BATCH_WAITING_START;
            sendMessage(chatId, "📅 一括スケジュール\n\n① 開始時間を教えてください\n（例: 09:00）");
        } else if (text.equals("/post")) {
            if (rejectIfAccountSwitching(chatId)) return;
            sendMessage(chatId, "テンプレート投稿中...");
            seleniumExecutor.submit(() -> handleTemplatePost(chatId));
        } else if (text.startsWith("/tweet ")) {
            if (rejectIfAccountSwitching(chatId)) return;
            String t = text.substring(7).trim();
            sendMessage(chatId, "投稿中...");
            seleniumExecutor.submit(() -> handleTweet(chatId, t));
        } else if (text.startsWith("/addgreeting ")) {
            handleAddGreeting(chatId, text.substring(13).trim());
        } else if (text.equals("/greetings")) {
            handleGreetings(chatId);
        } else if (text.startsWith("/removegreeting ")) {
            handleRemoveGreeting(chatId, text.substring(16).trim());
        } else if (text.equals("/accounts")) {
            handleAccounts(chatId);
        } else if (text.startsWith("/use ")) {
            handleUseAccount(chatId, text.substring(5).trim());
        } else if (text.startsWith("/addaccount ")) {
            handleAddAccount(chatId, text.substring(12).trim());
        } else if (text.startsWith("/removeaccount ")) {
            handleRemoveAccount(chatId, text.substring(15).trim());
        } else if (text.startsWith("/delete ")) {
            if (rejectIfAccountSwitching(chatId)) return;
            String url = stripBrackets(text.substring(8).trim());
            sendMessage(chatId, "削除中...");
            seleniumExecutor.submit(() -> handleDelete(chatId, url));
        } else if (text.equals("/status")) {
            handleStatus(chatId);
        } else if (text.equals("/list")) {
            handleList(chatId);
        } else if (text.equals("/cancel")) {
            sendMessage(chatId, "現在進行中の操作はありません。");
        } else if (text.equals("/cancel_all")) {
            tweetScheduler.cancelAllPending(chatId);
        } else if (text.equals("/shadowban")) {
            if (rejectIfAccountSwitching(chatId)) return;
            sendMessage(chatId, "シャドウBANチェック中...");
            seleniumExecutor.submit(() -> handleShadowBan(chatId));
        } else if (text.equals("/help")) {
            sendMessage(chatId, helpText());

        // コマンドなし: X.com URL → 自動削除確認
        } else if (isTwitterUrl(text)) {
            if (rejectIfAccountSwitching(chatId)) return;
            String url = stripBrackets(text);
            session.tweetContent = url;
            session.state = ConversationSession.State.CONFIRMING;
            sendMessageWithKeyboard(chatId,
                    "🗑 このツイートを削除しますか？\n" + url,
                    "/confirm_delete", "/cancel");

        // コマンドなし: テキスト送信 → エラー
        } else if (!text.startsWith("/")) {
            sendMessage(chatId, "コマンドを使用してください。/help で一覧確認");

        } else {
            sendMessage(chatId, "不明なコマンドです。/help でコマンド一覧を確認してください。");
        }

        // セッション状態を DB に保存（再起動後も復元できるように）
        persistSession(chatId, sessions.get(chatId));
    }

    private void handleConversation(long chatId, String text, ConversationSession session) {
        if (text.equals("/cancel")) {
            session.reset();
            db.deleteSession(chatId);
            sendMessage(chatId, "キャンセルしました。");
            return;
        }
        if (isMenuNavigation(text)) {
            session.reset();
            db.deleteSession(chatId);
            dispatchCommand(chatId, text);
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

            // ---- ボタン起点の入力待ち ----
            case WAITING_TWEET_TEXT -> {
                String content = text.trim();
                String contentErr = validateContent(content);
                if (contentErr != null) {
                    sendMessage(chatId, contentErr);
                    return;
                }
                if (rejectIfAccountSwitching(chatId)) return;
                session.reset();
                sendMessage(chatId, "投稿中...");
                seleniumExecutor.submit(() -> handleTweet(chatId, content));
            }
            case WAITING_ADD_ACCOUNT -> {
                String name = normalizeAccountName(text);
                String err = validateAccountName(name);
                if (err != null) {
                    sendMessage(chatId, err);
                    return;
                }
                session.reset();
                handleAddAccount(chatId, name);
            }
            case WAITING_ADD_GREETING -> {
                String greeting = text.trim();
                if (greeting.isBlank()) {
                    sendMessage(chatId, "❌ 挨拶文を入力してください。");
                    return;
                }
                if (greeting.length() > 120) {
                    sendMessage(chatId, "❌ 挨拶文は120文字以内で指定してください。");
                    return;
                }
                session.reset();
                handleAddGreeting(chatId, greeting);
            }
            case WAITING_DELETE_URL -> {
                String url = stripBrackets(text.trim());
                if (!isTwitterUrl(url)) {
                    sendMessage(chatId, "❌ X/TwitterのURLを送ってください。\n/cancel で中止できます。");
                    return;
                }
                if (rejectIfAccountSwitching(chatId)) return;
                session.tweetContent = url;
                session.state = ConversationSession.State.CONFIRMING;
                sendMessageWithKeyboard(chatId,
                        "🗑 このツイートを削除しますか？\n" + url,
                        "/confirm_delete", "/cancel");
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
                sendMessage(chatId, "③ 投稿間隔（分）を教えてください\n（0 または 15〜240で入力してください。0=15〜25分ランダム、例: 30）");
            }
            case BATCH_WAITING_INTERVAL -> {
                String err = validateInterval(text.trim());
                if (err != null) {
                    sendMessage(chatId, err);
                    return;
                }
                session.batchIntervalMinutes = Integer.parseInt(text.trim());
                session.state = ConversationSession.State.BATCH_WAITING_DELETE;
                sendMessage(chatId, "④ 削除までの時間（分）を教えてください\n（0〜1440で入力してください。0=削除しない、例: 60）");
            }
            case BATCH_WAITING_DELETE -> {
                String err = validateDeleteTime(text.trim());
                if (err != null) {
                    sendMessage(chatId, err);
                    return;
                }
                session.batchDeleteAfterMinutes = Integer.parseInt(text.trim());
                session.state = ConversationSession.State.BATCH_WAITING_CONTENT_MODE;
                sendMessage(chatId,
                        "⑤ 投稿内容の方式を選んでください\n\n"
                                + "1 = 手入力\n"
                                + "2 = /postと同じ自動組み立て（挨拶ランダム + 定型文ローテーション）");
            }
            case BATCH_WAITING_CONTENT_MODE -> {
                String choice = text.trim();
                if (choice.equals("1")) {
                    session.batchContentMode = ConversationSession.BatchContentMode.MANUAL;
                    session.state = ConversationSession.State.BATCH_WAITING_CONTENT;
                    sendMessage(chatId,
                            "⑥ 投稿内容を入力してください\n"
                                    + "（改行を含む複数行も1ツイートとして投稿されます）\n\n"
                                    + "例:\n都内・東京\n埼玉川口\nニコパフ　小売　業販");
                } else if (choice.equals("2")) {
                    session.batchContentMode = ConversationSession.BatchContentMode.TEMPLATE;
                    session.batchContents = List.of(TemplatePostComposer.SCHEDULED_TEMPLATE_PLACEHOLDER);
                    prepareBatchConfirmation(chatId, session);
                } else {
                    sendMessage(chatId, "1 または 2 を入力してください。\n1 = 手入力 / 2 = 自動組み立て");
                }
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
                prepareBatchConfirmation(chatId, session);
            }
            case BATCH_CONFIRMING -> {
                if (text.equals("/confirm")) {
                    String err = tweetScheduler.scheduleBatch(
                            chatId,
                            session.batchStartTime,
                            session.batchEndTime,
                            session.batchIntervalMinutes,
                            session.batchScheduledTimes,
                            session.batchContentMode,
                            session.batchContents,
                            session.batchDeleteAfterMinutes);
                    if (err != null) sendMessage(chatId, err);
                    session.reset();
                } else {
                    sendMessage(chatId, "/confirm で確定、/cancel でキャンセルしてください。");
                }
            }
        }
    }

    private void prepareBatchConfirmation(long chatId, ConversationSession session) {
        List<LocalTime> scheduledTimes = buildBatchScheduleTimes(
                session.batchStartTime,
                session.batchEndTime,
                session.batchIntervalMinutes);
        if (scheduledTimes.isEmpty()) {
            sendMessage(chatId, "❌ 予約時刻を作成できませんでした。開始・終了時間を確認してください。");
            return;
        }
        session.batchScheduledTimes = scheduledTimes;

        int count = scheduledTimes.size();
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

    private List<LocalTime> buildBatchScheduleTimes(LocalTime startTime, LocalTime endTime, int intervalMinutes) {
        List<LocalTime> times = new ArrayList<>();
        if (startTime == null || endTime == null) {
            return times;
        }

        int totalMinutes = endTime.toSecondOfDay() / 60 - startTime.toSecondOfDay() / 60;
        if (totalMinutes <= 0) {
            totalMinutes += 24 * 60;
        }

        int elapsedMinutes = 0;
        times.add(startTime);
        while (true) {
            int stepMinutes = intervalMinutes == 0
                    ? ThreadLocalRandom.current().nextInt(15, 26)
                    : intervalMinutes;
            elapsedMinutes += stepMinutes;
            if (elapsedMinutes > totalMinutes) {
                break;
            }
            times.add(startTime.plusMinutes(elapsedMinutes));
            if (elapsedMinutes >= 24 * 60) {
                break;
            }
        }
        return times;
    }

    // ===================== ボタンメニュー =====================

    private void sendTopMenu(long chatId) {
        sendMessageWithInlineKeyboard(chatId,
                "📋 メニュー\n操作を選んでください。",
                List.of(
                        List.of(button("📝 今すぐ投稿", "/post")),
                        List.of(button("✍️ 手入力投稿", "/tweet_prompt"), button("📅 予約投稿", "/start")),
                        List.of(button("👤 アカウント", "/menu_accounts"), button("💬 挨拶文", "/menu_greetings")),
                        List.of(button("📊 ステータス/その他", "/menu_status"))
                ));
    }

    private void sendAccountMenu(long chatId) {
        sendMessageWithInlineKeyboard(chatId,
                "👤 アカウント管理",
                List.of(
                        List.of(button("📋 一覧", "/accounts")),
                        List.of(button("🔄 切り替え", "/use_select")),
                        List.of(button("➕ 追加", "/addaccount_prompt"), button("🗑 削除", "/removeaccount_select")),
                        List.of(button("⬅️ 戻る", "/menu"))
                ));
    }

    private void sendGreetingMenu(long chatId) {
        sendMessageWithInlineKeyboard(chatId,
                "💬 挨拶文管理",
                List.of(
                        List.of(button("📋 一覧", "/greetings")),
                        List.of(button("➕ 追加", "/addgreeting_prompt"), button("🗑 削除", "/removegreeting_select")),
                        List.of(button("⬅️ 戻る", "/menu"))
                ));
    }

    private void sendStatusMenu(long chatId) {
        sendMessageWithInlineKeyboard(chatId,
                "📊 ステータス/その他",
                List.of(
                        List.of(button("📊 状況", "/status"), button("📋 予約一覧", "/list")),
                        List.of(button("🗑 予約全キャンセル", "/cancel_all"), button("🧹 投稿削除", "/delete_prompt")),
                        List.of(button("🔎 シャドウBAN", "/shadowban"), button("❓ ヘルプ", "/help")),
                        List.of(button("⬅️ 戻る", "/menu"))
                ));
    }

    private void sendAccountSelectionMenu(long chatId, boolean removeMode) {
        List<Database.AccountRecord> accounts = db.getAccounts();
        if (accounts.isEmpty()) {
            sendMessage(chatId, "登録済みのアカウントはありません。");
            return;
        }

        List<List<InlineButton>> rows = new ArrayList<>();
        for (Database.AccountRecord account : accounts) {
            String prefix = account.current() ? "✅ " : (removeMode ? "🗑 " : "🔄 ");
            String action = removeMode ? "/removeaccount " : "/use ";
            rows.add(List.of(button(prefix + "@" + account.name(), action + account.name())));
        }
        rows.add(List.of(button("⬅️ アカウント管理", "/menu_accounts"), button("🏠 トップ", "/menu")));

        sendMessageWithInlineKeyboard(chatId,
                removeMode ? "🗑 削除するアカウントを選んでください。" : "🔄 切り替えるアカウントを選んでください。",
                rows);
    }

    private void sendGreetingRemovalMenu(long chatId) {
        List<Database.GreetingRecord> greetings = db.getGreetings();
        if (greetings.isEmpty()) {
            sendMessage(chatId, "登録済みの挨拶文はありません。\n/addgreeting テキスト で登録できます。");
            return;
        }

        List<List<InlineButton>> rows = new ArrayList<>();
        for (int i = 0; i < greetings.size(); i++) {
            int number = i + 1;
            String label = "🗑 " + number + ". " + abbreviateForButton(greetings.get(i).text(), 24);
            rows.add(List.of(button(label, "/removegreeting " + number)));
        }
        rows.add(List.of(button("⬅️ 挨拶文管理", "/menu_greetings"), button("🏠 トップ", "/menu")));

        sendMessageWithInlineKeyboard(chatId, "🗑 削除する挨拶文を選んでください。", rows);
    }

    private InlineButton button(String text, String callbackData) {
        return new InlineButton(text, callbackData);
    }

    private String abbreviateForButton(String text, int maxCodePoints) {
        if (text == null) return "";
        int count = text.codePointCount(0, text.length());
        if (count <= maxCodePoints) return text;
        int end = text.offsetByCodePoints(0, Math.max(0, maxCodePoints - 1));
        return text.substring(0, end) + "…";
    }

    // ===================== コマンドハンドラ =====================

    private void handleTemplatePost(long chatId) {
        try {
            String accountName = twitterBot.getUsername();
            TemplatePostComposer.Composed composed = TemplatePostComposer.compose(db, accountName);
            if (composed.greetingMissing()) {
                sendMessage(chatId, "ℹ️ 挨拶文が未登録のため、定型文のみで投稿します。");
            }

            String content = composed.content();
            TwitterBot.TweetPostResult result = twitterBot.postTweet(content);
            String url = result.url();
            db.saveTweet(url, content);
            db.advancePart2Rotation(accountName, composed.part2TemplateIndex());
            sendMessage(chatId, "✅ 投稿しました!\n" + url + "\n\n② 定型文: " + composed.part2TemplateIndex() + "番"
                    + imageNoticeSuffix(result));
        } catch (Exception e) {
            sendMessage(chatId, "❌ テンプレート投稿エラー: " + e.getMessage());
        }
    }

    private void handleAddGreeting(long chatId, String greetingText) {
        if (greetingText == null || greetingText.isBlank()) {
            sendMessage(chatId, "❌ 挨拶文を指定してください。");
            return;
        }
        if (greetingText.length() > 120) {
            sendMessage(chatId, "❌ 挨拶文は120文字以内で指定してください。");
            return;
        }
        if (db.addGreeting(greetingText)) {
            sendMessage(chatId, "✅ 挨拶文を登録しました。\n" + greetingText);
        } else {
            sendMessage(chatId, "❌ 挨拶文の登録に失敗しました。");
        }
    }

    private void handleGreetings(long chatId) {
        List<Database.GreetingRecord> greetings = db.getGreetings();
        if (greetings.isEmpty()) {
            sendMessage(chatId, "登録済みの挨拶文はありません。\n/addgreeting テキスト で登録できます。");
            return;
        }

        StringBuilder sb = new StringBuilder("📋 登録済み挨拶文\n\n");
        for (int i = 0; i < greetings.size(); i++) {
            sb.append(i + 1).append(". ").append(greetings.get(i).text()).append("\n");
        }
        sendMessage(chatId, sb.toString().trim());
    }

    private void handleRemoveGreeting(long chatId, String rawNumber) {
        int number;
        try {
            number = Integer.parseInt(rawNumber.trim());
        } catch (Exception e) {
            sendMessage(chatId, "❌ 削除する番号を指定してください。例: /removegreeting 1");
            return;
        }
        if (db.removeGreetingByListNumber(number)) {
            sendMessage(chatId, "🗑 挨拶文 " + number + " 番を削除しました。");
        } else {
            sendMessage(chatId, "❌ 指定された番号の挨拶文が見つかりません。/greetings で確認してください。");
        }
    }

    private void handleAccounts(long chatId) {
        List<Database.AccountRecord> accounts = db.getAccounts();
        if (accounts.isEmpty()) {
            sendMessage(chatId, "登録済みアカウントはありません。");
            return;
        }

        StringBuilder sb = new StringBuilder("📋 登録済みアカウント\n\n");
        for (Database.AccountRecord account : accounts) {
            sb.append(account.current() ? "✅ " : "・")
              .append("@").append(account.name());
            if (account.current()) sb.append("（使用中）");
            sb.append("\n")
              .append("   ").append(account.profilePath()).append("\n");
        }
        sendMessage(chatId, sb.toString().trim());
    }

    private void handleUseAccount(long chatId, String rawName) {
        String name = normalizeAccountName(rawName);
        String err = validateAccountName(name);
        if (err != null) {
            sendMessage(chatId, err);
            return;
        }

        Database.AccountRecord account = db.getAccount(name);
        if (account == null) {
            sendMessage(chatId, "❌ @" + name + " は登録されていません。/accounts で確認してください。");
            return;
        }
        if (!Files.exists(Path.of(account.profilePath()))) {
            sendMessage(chatId,
                    "❌ @" + name + " のプロファイルが見つかりません。\n"
                            + account.profilePath() + "\n\n"
                            + "先にPCでこのプロファイルを使ってChromeに手動ログインしてから、再度 /use "
                            + name + " を実行してください。");
            return;
        }
        if (account.current() && name.equals(twitterBot.getUsername())) {
            sendMessage(chatId, "✅ すでに @" + name + " を使用中です。");
            return;
        }
        if (!accountSwitching.compareAndSet(false, true)) {
            sendMessage(chatId, "⏳ アカウント切り替え中です。完了後にもう一度お試しください。");
            return;
        }

        sendMessage(chatId, "🔄 アカウントを @" + name + " に切り替えています...");
        seleniumExecutor.submit(() -> switchAccount(chatId, account));
    }

    private void handleAddAccount(long chatId, String rawName) {
        String name = normalizeAccountName(rawName);
        String err = validateAccountName(name);
        if (err != null) {
            sendMessage(chatId, err);
            return;
        }
        if (db.getAccount(name) != null) {
            sendMessage(chatId, "⚠️ @" + name + " はすでに登録されています。");
            return;
        }

        String profilePath = ACCOUNT_PROFILE_ROOT.resolve(name).toString();
        boolean added = db.addAccount(name, profilePath);
        if (!added) {
            sendMessage(chatId, "❌ @" + name + " の登録に失敗しました。");
            return;
        }

        if (Files.exists(Path.of(profilePath))) {
            sendMessage(chatId, "✅ @" + name + " を登録しました。\n" + profilePath);
        } else {
            sendMessage(chatId,
                    "✅ @" + name + " を登録しました。\n"
                            + "まだログイン用プロファイルが無いようです。\n"
                            + profilePath + " でChromeを起動し、手動ログインを済ませてから /use "
                            + name + " で切り替えてください。");
        }
    }

    private void handleRemoveAccount(long chatId, String rawName) {
        String name = normalizeAccountName(rawName);
        String err = validateAccountName(name);
        if (err != null) {
            sendMessage(chatId, err);
            return;
        }

        Database.AccountRecord account = db.getAccount(name);
        if (account == null) {
            sendMessage(chatId, "❌ @" + name + " は登録されていません。");
            return;
        }
        if (account.current()) {
            sendMessage(chatId, "❌ @" + name + " は現在使用中のため削除できません。先に /use で別アカウントへ切り替えてください。");
            return;
        }
        if (db.removeAccount(name)) {
            sendMessage(chatId, "🗑 @" + name + " の登録を削除しました。\nプロファイルフォルダは削除していません。");
        } else {
            sendMessage(chatId, "❌ @" + name + " の削除に失敗しました。");
        }
    }

    private void switchAccount(long chatId, Database.AccountRecord account) {
        try {
            System.out.println("[Account] 既存Chromeを終了し、@" + account.name()
                    + " のプロファイルで再起動します: " + account.profilePath());
            twitterBot.switchAccount(account.name(), account.profilePath());
            if (!db.setCurrentAccount(account.name())) {
                sendMessage(chatId, "⚠️ @" + account.name() + " に切り替えましたが、DBの使用中アカウント更新に失敗しました。");
                return;
            }
            db.resetPart2Rotation(account.name());
            sendMessage(chatId, "✅ @" + account.name() + " に切り替えました。");
        } catch (Exception e) {
            System.err.println("[Account] 切り替えエラー: " + e.getMessage());
            sendMessage(chatId, "❌ アカウント切り替えエラー: " + e.getMessage());
        } finally {
            accountSwitching.set(false);
        }
    }

    private boolean rejectIfAccountSwitching(long chatId) {
        if (!accountSwitching.get()) return false;
        sendMessage(chatId, "⏳ アカウント切り替え中です。完了後にもう一度お試しください。");
        return true;
    }

    private String imageNoticeSuffix(TwitterBot.TweetPostResult result) {
        return result.hasImageNotice() ? "\n\n⚠️ " + result.imageNotice() : "";
    }

    private String normalizeAccountName(String rawName) {
        return rawName == null ? "" : rawName.trim().replaceFirst("^@", "");
    }

    private String validateAccountName(String name) {
        if (name == null || name.isBlank()) {
            return "❌ アカウント名を指定してください。";
        }
        if (!name.matches("^[A-Za-z0-9_]{1,15}$")) {
            return "❌ アカウント名は英数字とアンダースコアのみ、15文字以内で指定してください。";
        }
        return null;
    }

    private void handleTweet(long chatId, String text) {
        try {
            TwitterBot.TweetPostResult result = twitterBot.postTweet(text);
            String url = result.url();
            db.saveTweet(url, text);
            sendMessage(chatId, "✅ 投稿しました!\n" + url + imageNoticeSuffix(result));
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

    private void handleShadowBan(long chatId) {
        try {
            BanCheckContext ctx = new BanCheckContext(
                    twitterBot.getUsername(), null, twitterBot.getDriver());
            BanCheckResult result = banCheckService.check(ctx);
            sendMessage(chatId, banCheckService.formatNotification(result));
        } catch (Exception e) {
            sendMessage(chatId, "❌ チェックエラー: " + e.getMessage());
        }
    }

    private String helpText() {
        return "🤖 AutoTweetWork Bot\n\n"
                + "/menu              — ボタンメニューを表示\n"
                + "/start, /batch     — 一括スケジュールウィザード\n"
                + "/post              — 挨拶文 + 定型文で投稿\n"
                + "/tweet <テキスト>  — 即時投稿\n"
                + "/addgreeting <文>  — 挨拶文を登録\n"
                + "/greetings         — 挨拶文一覧\n"
                + "/removegreeting <番号> — 挨拶文を削除\n"
                + "/delete <URL>      — ツイート削除\n"
                + "/status            — 本日のスケジュール状況\n"
                + "/list              — 予約一覧 + 直近履歴\n"
                + "/cancel            — ウィザードをキャンセル（どの手順でも即中断）\n"
                + "/cancel_all        — 予約を全キャンセル\n"
                + "/accounts          — 登録済みアカウント一覧\n"
                + "/use <アカウント>  — 投稿先アカウントを切り替え\n"
                + "/addaccount <名>   — アカウントを登録\n"
                + "/removeaccount <名> — アカウント登録を削除\n"
                + "/shadowban         — シャドウBAN手動チェック\n"
                + "/help              — このメッセージ\n\n"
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
     * 投稿間隔バリデーション（0 または 15〜240分）。
     * @return エラーメッセージ、問題なければ null
     */
    static String validateInterval(String text) {
        if (text == null || !text.trim().matches("^\\d+$"))
            return "⚠️ 投稿間隔は0 または 15〜240の数字で入力してください（0=15〜25分ランダム、例：30）";
        int v = Integer.parseInt(text.trim());
        if (v != 0 && (v < 15 || v > 240))
            return "⚠️ 投稿間隔は0 または 15〜240の数字で入力してください（0=15〜25分ランダム、例：30）";
        return null;
    }

    /**
     * 削除時間バリデーション（0〜1440分）。
     * @return エラーメッセージ、問題なければ null
     */
    static String validateDeleteTime(String text) {
        if (text == null || !text.trim().matches("^\\d+$"))
            return "⚠️ 削除時間は0〜1440の数字で入力してください（0=削除しない、例：60）";
        int v = Integer.parseInt(text.trim());
        if (v < 0 || v > 1440)
            return "⚠️ 削除時間は0〜1440の数字で入力してください（0=削除しない、例：60）";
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

    private boolean isMenuNavigation(String text) {
        return text.equals("/menu")
                || text.equals("/menu_accounts")
                || text.equals("/menu_greetings")
                || text.equals("/menu_status")
                || text.equals("/use_select")
                || text.equals("/removeaccount_select")
                || text.equals("/removegreeting_select")
                || text.equals("/tweet_prompt")
                || text.equals("/addaccount_prompt")
                || text.equals("/addgreeting_prompt")
                || text.equals("/delete_prompt");
    }

    private void persistSession(long chatId, ConversationSession session) {
        if (session == null || session.state == ConversationSession.State.IDLE) {
            db.deleteSession(chatId);
        } else {
            db.saveSession(chatId, session.serialize());
        }
    }

    private String stripBrackets(String s) {
        return s.replaceAll("^<(.+)>$", "$1").trim();
    }

    // ===================== Telegram API =====================

    private String getUpdates(long offset, int timeoutSec) throws Exception {
        String allowedUpdates = URLEncoder.encode("[\"message\",\"callback_query\"]", StandardCharsets.UTF_8);
        String url = BASE_URL + token + "/getUpdates?offset=" + offset
                + "&timeout=" + timeoutSec + "&allowed_updates=" + allowedUpdates;
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(timeoutSec + 10))
                .GET().build();

        HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString());
        if (res.statusCode() == 409) {
            System.err.println("[Bot] 409 Conflict — 5秒後リトライ");
            Thread.sleep(5000);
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

    /**
     * [✅ 確定] [❌ キャンセル] インラインキーボード付きメッセージを送信する
     * @param confirmData  確定ボタンの callback_data
     * @param cancelData   キャンセルボタンの callback_data
     */
    private void sendMessageWithKeyboard(long chatId, String text,
                                         String confirmData, String cancelData) {
        sendMessageWithInlineKeyboard(chatId, text,
                List.of(List.of(
                        button("✅ 確定", confirmData),
                        button("❌ キャンセル", cancelData)
                )));
    }

    private void sendMessageWithInlineKeyboard(long chatId, String text, List<List<InlineButton>> rows) {
        try {
            String keyboard = buildInlineKeyboardJson(rows);
            String url = BASE_URL + token + "/sendMessage?chat_id=" + chatId
                    + "&text=" + URLEncoder.encode(text, StandardCharsets.UTF_8)
                    + "&reply_markup=" + URLEncoder.encode(keyboard, StandardCharsets.UTF_8);
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(10))
                    .GET().build();
            http.send(req, HttpResponse.BodyHandlers.ofString());
        } catch (Exception e) {
            System.err.println("[Bot] sendMessageWithInlineKeyboard エラー: " + e.getMessage());
        }
    }

    private String buildInlineKeyboardJson(List<List<InlineButton>> rows) {
        StringBuilder sb = new StringBuilder("{\"inline_keyboard\":[");
        for (int i = 0; i < rows.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append('[');
            List<InlineButton> row = rows.get(i);
            for (int j = 0; j < row.size(); j++) {
                if (j > 0) sb.append(',');
                InlineButton button = row.get(j);
                sb.append("{\"text\":\"")
                        .append(jsonEscape(button.text()))
                        .append("\",\"callback_data\":\"")
                        .append(jsonEscape(button.callbackData()))
                        .append("\"}");
            }
            sb.append(']');
        }
        sb.append("]}");
        return sb.toString();
    }

    private String jsonEscape(String value) {
        if (value == null) return "";
        StringBuilder sb = new StringBuilder(value.length() + 16);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.toString();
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

            int updateEnd = json.indexOf("\"update_id\"", updateStart + 1);
            if (updateEnd < 0) updateEnd = json.length();

            String text = null;
            String callbackQueryId = null;
            int cbqIdx = indexOfWithin(json, "\"callback_query\"", updateStart, updateEnd);
            if (cbqIdx > 0) {
                // callback_query の id（文字列値）
                int cbqIdIdx = indexOfWithin(json, "\"id\"", cbqIdx, updateEnd);
                if (cbqIdIdx > 0) {
                    int q1 = indexOfWithin(json, "\"", cbqIdIdx + "\"id\":".length(), updateEnd);
                    if (q1 > 0) {
                        int q2 = findClosingQuote(json, q1 + 1);
                        if (q2 > q1 && q2 < updateEnd) callbackQueryId = json.substring(q1 + 1, q2);
                    }
                }

                // callback_query.data を最優先でコマンド文字列として扱う
                int dataIdx = indexOfWithin(json, "\"data\"", cbqIdx, updateEnd);
                if (dataIdx > 0) {
                    int q1 = indexOfWithin(json, "\"", dataIdx + "\"data\":".length(), updateEnd);
                    if (q1 > 0) {
                        int q2 = findClosingQuote(json, q1 + 1);
                        if (q2 > q1 && q2 < updateEnd) text = unescapeJson(json.substring(q1 + 1, q2));
                    }
                }
            }

            // --- chatId: "chat"."id" （message / callback_query.message.chat 両方で共通）
            int chatIdIdx = indexOfWithin(json, "\"chat\"", updateStart, updateEnd);
            long chatId = 0;
            if (chatIdIdx > 0) {
                int idIdx = indexOfWithin(json, "\"id\"", chatIdIdx, updateEnd);
                if (idIdx > 0) chatId = parseLong(json, idIdx + "\"id\":".length());
            }

            if (text == null) {
                // --- message の "text"
                int textIdx = indexOfWithin(json, "\"text\"", updateStart, updateEnd);
                if (textIdx > 0) {
                    int q1 = indexOfWithin(json, "\"", textIdx + "\"text\":".length(), updateEnd);
                    if (q1 > 0) {
                        int q2 = findClosingQuote(json, q1 + 1);
                        if (q2 > q1 && q2 < updateEnd) text = unescapeJson(json.substring(q1 + 1, q2));
                    }
                }
            }

            // chatId が取れていない場合は callback_query.from.id から補完
            if (chatId == 0 && cbqIdx > 0) {
                int fromIdx = indexOfWithin(json, "\"from\"", cbqIdx, updateEnd);
                if (fromIdx > 0) {
                    int idIdx = indexOfWithin(json, "\"id\"", fromIdx, updateEnd);
                    if (idIdx > 0) {
                        chatId = parseLong(json, idIdx + "\"id\":".length());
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

    private int indexOfWithin(String s, String pattern, int from, int to) {
        int idx = s.indexOf(pattern, from);
        return idx >= 0 && idx < to ? idx : -1;
    }

    private int findClosingQuote(String s, int from) {
        for (int i = from; i < s.length(); i++) {
            if (s.charAt(i) == '\\') { i++; continue; }
            if (s.charAt(i) == '"') return i;
        }
        return -1;
    }
}
