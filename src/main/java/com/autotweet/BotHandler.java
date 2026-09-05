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
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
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
    private static final int MAX_DAILY = 200;
    private static final int MAX_GREETING_LENGTH = 120;
    private static final int MAX_BULK_GREETINGS = 50;
    private static final int TELEGRAM_MESSAGE_CHUNK_LIMIT = 3000;
    private static final String MENU_BUTTON_TEXT = "📋 メニュー";
    private static final Path ACCOUNT_PROFILE_ROOT = Path.of("C:\\profiles");
    private static final int RANDOM_INTERVAL_MIN_MINUTES = 5;
    private static final int RANDOM_INTERVAL_MAX_MINUTES = 10;
    private static final DateTimeFormatter SQLITE_DATETIME_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter TIME_OF_DAY_FORMAT =
            DateTimeFormatter.ofPattern("HH:mm");

    private record InlineButton(String text, String callbackData) {}
    private record BulkGreetingParseResult(List<String> greetings, int blankLines, int overLimitLines,
                                           int overflowLines, List<String> skippedDetails) {}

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
        this.tweetScheduler.restorePendingSchedules();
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
        configureBotCommands();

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
        if (isTopMenuRequest(text)) {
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
        } else if (text.equals("/addgreetings") || text.equals("/addgreetings_prompt")) {
            session.reset();
            session.state = ConversationSession.State.WAITING_ADD_GREETINGS_BULK;
            sendMessage(chatId,
                    "💬 挨拶文をまとめて送ってください。\n"
                            + "1行 = 1つの挨拶文として登録します。\n"
                            + "最大 " + MAX_BULK_GREETINGS + " 件、各 " + MAX_GREETING_LENGTH + " 文字以内です。\n"
                            + "空行は無視します。\n/cancel で中止できます。");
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
        } else if (text.equals("/removegreetings_all_confirm")) {
            sendRemoveAllGreetingsConfirm(chatId);
        } else if (text.equals("/removegreetings_all")) {
            handleRemoveAllGreetings(chatId);
        } else if (text.equals("/delete_today_scheduled_confirm")) {
            sendDeleteTodayScheduledConfirm(chatId);
        } else if (text.equals("/delete_today_scheduled")) {
            if (rejectIfAccountSwitching(chatId)) return;
            sendMessage(chatId, "🧹 今日の予約投稿済みツイートを一括削除します。インプレッション取得後に削除します...");
            seleniumExecutor.submit(() -> handleDeleteTodayScheduled(chatId));
        } else if (text.equals("/delete_yesterday_scheduled_confirm")) {
            sendDeleteYesterdayScheduledConfirm(chatId);
        } else if (text.equals("/delete_yesterday_scheduled")) {
            if (rejectIfAccountSwitching(chatId)) return;
            sendMessage(chatId, "🧹 昨日の予約投稿済みツイートを一括削除します。インプレッション取得後に削除します...");
            seleniumExecutor.submit(() -> handleDeleteYesterdayScheduled(chatId));
        } else if (text.equals("/use_last_schedule_settings")) {
            sendMessage(chatId, "前回予約条件の再利用は、予約投稿フローの終了時刻入力後に使えます。");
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
        } else if (text.startsWith("/addgreetings ")) {
            handleAddGreetingsBulk(chatId, text.substring(14).trim());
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
        if (text.equals("/use_last_schedule_settings")) {
            applyLastScheduleSettings(chatId, session);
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
                if (greeting.length() > MAX_GREETING_LENGTH) {
                    sendMessage(chatId, "❌ 挨拶文は" + MAX_GREETING_LENGTH + "文字以内で指定してください。");
                    return;
                }
                session.reset();
                handleAddGreeting(chatId, greeting);
            }
            case WAITING_ADD_GREETINGS_BULK -> {
                session.reset();
                handleAddGreetingsBulk(chatId, text);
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
                sendBatchIntervalPrompt(chatId);
            }
            case BATCH_WAITING_INTERVAL -> {
                String err = validateInterval(text.trim());
                if (err != null) {
                    sendMessage(chatId, err);
                    return;
                }
                session.batchIntervalMinutes = Integer.parseInt(text.trim());
                session.state = ConversationSession.State.BATCH_WAITING_DELETE;
                sendBatchDeletePrompt(chatId);
            }
            case BATCH_WAITING_DELETE -> {
                String err = validateDeleteTime(text.trim());
                if (err != null) {
                    sendMessage(chatId, err);
                    return;
                }
                session.batchDeleteAfterMinutes = Integer.parseInt(text.trim());
                session.state = ConversationSession.State.BATCH_WAITING_CONTENT_MODE;
                sendBatchContentModePrompt(chatId);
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
                    if (err != null) {
                        sendMessage(chatId, err);
                    } else {
                        db.saveSchedulePreference(chatId, twitterBot.getUsername(),
                                session.batchIntervalMinutes,
                                session.batchDeleteAfterMinutes,
                                session.batchContentMode);
                    }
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

    private void applyLastScheduleSettings(long chatId, ConversationSession session) {
        if (session.state != ConversationSession.State.BATCH_WAITING_INTERVAL
                || session.batchStartTime == null
                || session.batchEndTime == null) {
            sendMessage(chatId, "前回条件は、予約投稿フローで終了時刻を入力した後に使えます。");
            return;
        }

        Database.SchedulePreference preference =
                db.getSchedulePreference(chatId, twitterBot.getUsername());
        if (preference == null) {
            sendMessage(chatId, "前回保存済みの予約条件はまだありません。");
            sendBatchIntervalPrompt(chatId);
            return;
        }

        session.batchIntervalMinutes = preference.intervalMinutes();
        session.batchDeleteAfterMinutes = preference.deleteAfterMinutes();
        session.batchContentMode = preference.contentMode();
        if (session.batchContentMode == ConversationSession.BatchContentMode.TEMPLATE) {
            session.batchContents = List.of(TemplatePostComposer.SCHEDULED_TEMPLATE_PLACEHOLDER);
            sendMessage(chatId, "前回条件を適用しました。\n" + schedulePreferenceSummary(preference));
            prepareBatchConfirmation(chatId, session);
            return;
        }

        session.state = ConversationSession.State.BATCH_WAITING_CONTENT;
        sendMessage(chatId,
                "前回条件を適用しました。\n"
                        + schedulePreferenceSummary(preference)
                        + "\n\n⑥ 投稿内容を入力してください\n"
                        + "（改行を含む複数行も1ツイートとして投稿されます）");
    }

    private void sendBatchIntervalPrompt(long chatId) {
        Database.SchedulePreference preference =
                db.getSchedulePreference(chatId, twitterBot.getUsername());
        StringBuilder message = new StringBuilder(
                "③ 投稿間隔（分）を教えてください\n"
                        + "（0 または 15〜240で入力してください。0=5〜10分ランダム、例: 30）");
        List<List<InlineButton>> rows = new ArrayList<>();
        if (preference != null) {
            message.append("\n\n前回条件:\n").append(schedulePreferenceSummary(preference));
            rows.add(List.of(button("前回条件を使う", "/use_last_schedule_settings")));
        }
        rows.add(List.of(button("0 ランダム", "0"), button("15分", "15"), button("30分", "30")));
        sendMessageWithInlineKeyboard(chatId, message.toString(), rows);
    }

    private void sendBatchDeletePrompt(long chatId) {
        sendMessageWithInlineKeyboard(chatId,
                "④ 削除までの時間（分）を教えてください\n"
                        + "（0〜1440で入力してください。0=削除しない、例: 60）",
                List.of(
                        List.of(button("0 削除しない", "0"), button("30分", "30"), button("60分", "60"))
                ));
    }

    private void sendBatchContentModePrompt(long chatId) {
        sendMessageWithInlineKeyboard(chatId,
                "⑤ 投稿内容の方式を選んでください\n\n"
                        + "1 = 手入力\n"
                        + "2 = /postと同じ自動組み立て（挨拶ランダム + 定型文ローテーション）",
                List.of(
                        List.of(button("1 手入力", "1"), button("2 自動組み立て", "2"))
                ));
    }

    private String schedulePreferenceSummary(Database.SchedulePreference preference) {
        return "間隔: " + intervalLabel(preference.intervalMinutes()) + "\n"
                + "削除: " + deleteLabel(preference.deleteAfterMinutes()) + "\n"
                + "投稿方式: " + contentModeLabel(preference.contentMode());
    }

    private String intervalLabel(int intervalMinutes) {
        return intervalMinutes == 0 ? "5〜10分ランダム" : intervalMinutes + "分ごと";
    }

    private String deleteLabel(int deleteAfterMinutes) {
        return deleteAfterMinutes > 0 ? deleteAfterMinutes + "分後に削除" : "削除しない";
    }

    private String contentModeLabel(ConversationSession.BatchContentMode mode) {
        return mode == ConversationSession.BatchContentMode.TEMPLATE
                ? "/postと同じ自動組み立て"
                : "手入力";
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
            LocalTime currentTime = startTime.plusMinutes(elapsedMinutes);
            int stepMinutes = intervalMinutes == 0
                    ? randomIntervalMinutes()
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

    private int randomIntervalMinutes() {
        return ThreadLocalRandom.current().nextInt(
                RANDOM_INTERVAL_MIN_MINUTES,
                RANDOM_INTERVAL_MAX_MINUTES + 1);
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
                        List.of(button("➕ 追加", "/addgreeting_prompt"), button("➕ 一括追加", "/addgreetings_prompt")),
                        List.of(button("🗑 削除", "/removegreeting_select"), button("🧹 全削除", "/removegreetings_all_confirm")),
                        List.of(button("⬅️ 戻る", "/menu"))
                ));
    }

    private void sendStatusMenu(long chatId) {
        sendMessageWithInlineKeyboard(chatId,
                "📊 ステータス/その他",
                List.of(
                        List.of(button("📊 状況", "/status"), button("📋 予約一覧", "/list")),
                        List.of(button("🗑 予約全キャンセル", "/cancel_all"), button("🧹 投稿削除", "/delete_prompt")),
                        List.of(button("🧹 今日の予約投稿削除", "/delete_today_scheduled_confirm")),
                        List.of(button("🧹 昨日の予約投稿削除", "/delete_yesterday_scheduled_confirm")),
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

    private void sendRemoveAllGreetingsConfirm(long chatId) {
        int count = db.getGreetings().size();
        if (count == 0) {
            sendMessage(chatId, "登録済みの挨拶文はありません。");
            return;
        }

        sendMessageWithInlineKeyboard(chatId,
                "⚠️ 登録済みの挨拶文 " + count + " 件をすべて削除します。\n"
                        + "この操作は元に戻せません。",
                List.of(
                        List.of(button("🧹 全削除する", "/removegreetings_all")),
                        List.of(button("キャンセル", "/menu_greetings"))
                ));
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
            db.saveTweet(url, result.postedText());
            db.advancePart2Rotation(accountName, composed.part2TemplateIndex());
            if (composed.greetingId() != null) {
                db.setLastGreetingId(accountName, composed.greetingId());
            }
            sendMessage(chatId, "✅ 投稿しました!\n" + url + "\n\n② 定型文: " + composed.part2TemplateIndex() + "番"
                    + postNoticeSuffix(result));
        } catch (Exception e) {
            sendMessage(chatId, "❌ テンプレート投稿エラー: " + e.getMessage());
        }
    }

    private void handleAddGreeting(long chatId, String greetingText) {
        if (greetingText == null || greetingText.isBlank()) {
            sendMessage(chatId, "❌ 挨拶文を指定してください。");
            return;
        }
        if (greetingText.length() > MAX_GREETING_LENGTH) {
            sendMessage(chatId, "❌ 挨拶文は" + MAX_GREETING_LENGTH + "文字以内で指定してください。");
            return;
        }
        if (db.addGreeting(greetingText)) {
            sendMessage(chatId, "✅ 挨拶文を登録しました。\n" + greetingText);
        } else {
            sendMessage(chatId, "❌ 挨拶文の登録に失敗しました。");
        }
    }

    private void handleAddGreetingsBulk(long chatId, String rawText) {
        BulkGreetingParseResult parsed = parseBulkGreetings(rawText);
        if (parsed.greetings().isEmpty()) {
            StringBuilder sb = new StringBuilder("❌ 登録できる挨拶文がありません。\n")
                    .append("1行 = 1つの挨拶文、最大 ")
                    .append(MAX_BULK_GREETINGS)
                    .append(" 件、各 ")
                    .append(MAX_GREETING_LENGTH)
                    .append(" 文字以内で送ってください。");
            appendBulkSkipSummary(sb, parsed);
            sendMessage(chatId, sb.toString());
            return;
        }

        int inserted = db.addGreetings(parsed.greetings());
        StringBuilder sb = new StringBuilder();
        if (inserted == parsed.greetings().size()) {
            sb.append("✅ 挨拶文を一括登録しました。");
        } else {
            sb.append("⚠️ 挨拶文の一括登録が一部失敗しました。");
        }
        sb.append("\n登録: ").append(inserted).append(" 件");
        appendBulkSkipSummary(sb, parsed);

        int previewCount = Math.min(5, parsed.greetings().size());
        if (previewCount > 0) {
            sb.append("\n\n登録内容プレビュー:");
            for (int i = 0; i < previewCount; i++) {
                sb.append("\n").append(i + 1).append(". ").append(parsed.greetings().get(i));
            }
            if (parsed.greetings().size() > previewCount) {
                sb.append("\n...ほか ").append(parsed.greetings().size() - previewCount).append(" 件");
            }
        }
        sendMessage(chatId, sb.toString());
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

    private void handleRemoveAllGreetings(long chatId) {
        int before = db.getGreetings().size();
        if (before == 0) {
            sendMessage(chatId, "登録済みの挨拶文はありません。");
            return;
        }

        int deleted = db.deleteAllGreetings();
        if (deleted >= 0) {
            sendMessage(chatId, "🧹 挨拶文を全削除しました。\n削除: " + deleted + " 件");
        } else {
            sendMessage(chatId, "❌ 挨拶文の全削除に失敗しました。");
        }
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

    private BulkGreetingParseResult parseBulkGreetings(String rawText) {
        List<String> greetings = new ArrayList<>();
        List<String> skippedDetails = new ArrayList<>();
        int blankLines = 0;
        int overLimitLines = 0;
        int overflowLines = 0;

        String normalized = rawText == null ? "" : rawText.replace("\r\n", "\n").replace('\r', '\n');
        String[] lines = normalized.split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            String greeting = lines[i].trim();
            int lineNumber = i + 1;
            if (greeting.isBlank()) {
                blankLines++;
                continue;
            }
            if (greeting.length() > MAX_GREETING_LENGTH) {
                overLimitLines++;
                addBulkSkipDetail(skippedDetails, lineNumber + "行目: " + MAX_GREETING_LENGTH + "文字超過");
                continue;
            }
            if (greetings.size() >= MAX_BULK_GREETINGS) {
                overflowLines++;
                addBulkSkipDetail(skippedDetails, lineNumber + "行目以降: " + MAX_BULK_GREETINGS + "件上限超過");
                continue;
            }
            greetings.add(greeting);
        }
        return new BulkGreetingParseResult(greetings, blankLines, overLimitLines, overflowLines, skippedDetails);
    }

    private void addBulkSkipDetail(List<String> skippedDetails, String detail) {
        if (skippedDetails.size() < 5) {
            skippedDetails.add(detail);
        }
    }

    private void appendBulkSkipSummary(StringBuilder sb, BulkGreetingParseResult parsed) {
        if (parsed.blankLines() > 0) {
            sb.append("\n空行スキップ: ").append(parsed.blankLines()).append(" 件");
        }
        if (parsed.overLimitLines() > 0) {
            sb.append("\n文字数超過スキップ: ").append(parsed.overLimitLines()).append(" 件");
        }
        if (parsed.overflowLines() > 0) {
            sb.append("\n上限超過スキップ: ").append(parsed.overflowLines()).append(" 件");
        }
        if (!parsed.skippedDetails().isEmpty()) {
            sb.append("\nスキップ詳細:");
            for (String detail : parsed.skippedDetails()) {
                sb.append("\n- ").append(detail);
            }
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

    private String postNoticeSuffix(TwitterBot.TweetPostResult result) {
        StringBuilder sb = new StringBuilder();
        if (result.hasTextNotice()) {
            sb.append("\n\n⚠️ ").append(result.textNotice());
        }
        return sb.toString();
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
            db.saveTweet(url, result.postedText());
            sendMessage(chatId, "✅ 投稿しました!\n" + url + postNoticeSuffix(result));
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

    private void sendDeleteTodayScheduledConfirm(long chatId) {
        sendDeleteScheduledConfirm(chatId, LocalDate.now(), "今日", "/delete_today_scheduled");
    }

    private void sendDeleteYesterdayScheduledConfirm(long chatId) {
        sendDeleteScheduledConfirm(chatId, LocalDate.now().minusDays(1), "昨日", "/delete_yesterday_scheduled");
    }

    private void sendDeleteScheduledConfirm(long chatId, LocalDate targetDate, String label, String executeCommand) {
        String accountName = twitterBot.getUsername();
        List<Database.ScheduledPostedTweetRecord> targets =
                db.getPostedScheduledTweetsOnDate(chatId, accountName, targetDate);
        if (targets.isEmpty()) {
            sendMessage(chatId,
                    label + "削除できる予約投稿済みツイートはありません。\n"
                            + "対象は、このツールの予約投稿で" + label + "投稿済み、かつ現在のアカウント @"
                            + accountName + " のURLだけです。\n"
                            + "対象日: " + targetDate);
            return;
        }

        sendMessageWithInlineKeyboard(chatId,
                "⚠️ " + label + "の予約投稿済みツイート " + targets.size() + " 件を一括削除します。\n"
                        + "対象: @" + accountName + "\n\n"
                        + "対象日: " + targetDate + "\n"
                        + "削除前に各ツイートの表示回数を取得し、投稿からの経過時間と一緒にレポートします。\n"
                        + "この操作は元に戻せません。",
                List.of(
                        List.of(button("🧹 削除を実行", executeCommand)),
                        List.of(button("キャンセル", "/menu_status"))
                ));
    }

    private void handleDeleteTodayScheduled(long chatId) {
        handleDeleteScheduled(chatId, LocalDate.now(), "今日");
    }

    private void handleDeleteYesterdayScheduled(long chatId) {
        handleDeleteScheduled(chatId, LocalDate.now().minusDays(1), "昨日");
    }

    private void handleDeleteScheduled(long chatId, LocalDate targetDate, String label) {
        String accountName = twitterBot.getUsername();
        List<Database.ScheduledPostedTweetRecord> targets =
                db.getPostedScheduledTweetsOnDate(chatId, accountName, targetDate);
        if (targets.isEmpty()) {
            sendMessage(chatId, label + "削除できる予約投稿済みツイートはありません。");
            return;
        }

        int deleted = 0;
        int failed = 0;
        int impressionOk = 0;
        int impressionFailed = 0;
        StringBuilder details = new StringBuilder();

        for (int i = 0; i < targets.size(); i++) {
            Database.ScheduledPostedTweetRecord target = targets.get(i);
            LocalDateTime postedAt = parseRecordTime(target);
            String timing = postedAt != null
                    ? postedAt.format(TIME_OF_DAY_FORMAT) + " / " + formatElapsed(postedAt)
                    : "投稿時刻不明";

            String impressionText;
            try {
                TwitterBot.TweetImpressionResult impressions =
                        twitterBot.fetchTweetImpressions(target.url());
                impressionOk++;
                String rawImpressionText = impressions.rawText() != null ? impressions.rawText() : "";
                impressionText = impressions.count() + " 表示"
                        + (rawImpressionText.isBlank() ? "" : "（" + rawImpressionText + "）");
            } catch (Exception e) {
                impressionFailed++;
                impressionText = "取得失敗: " + compactExceptionMessage(e);
            }

            try {
                deleteWithReconnect(chatId, target.url());
                db.markDeleted(target.url());
                deleted++;
                details.append(i + 1).append(". ✅ 削除成功\n");
            } catch (Exception e) {
                failed++;
                details.append(i + 1).append(". ❌ 削除失敗: ")
                        .append(compactExceptionMessage(e)).append("\n");
            }
            details.append("   投稿: ").append(timing).append("\n")
                    .append("   表示回数: ").append(impressionText).append("\n")
                    .append("   ").append(target.url()).append("\n\n");
        }

        String report = "🧹 " + label + "の予約投稿一括削除レポート\n"
                + "対象: @" + accountName + "\n"
                + "対象日: " + targetDate + "\n"
                + "対象件数: " + targets.size() + " 件\n"
                + "削除成功: " + deleted + " 件\n"
                + "削除失敗: " + failed + " 件\n"
                + "表示回数取得成功: " + impressionOk + " 件\n"
                + "表示回数取得失敗: " + impressionFailed + " 件\n\n"
                + details;
        sendLongMessage(chatId, report.trim());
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

    private void deleteWithReconnect(long chatId, String url) throws Exception {
        try {
            twitterBot.deleteTweet(url);
        } catch (Exception e) {
            if (!twitterBot.isAlive()) {
                sendMessage(chatId, "⚠️ Chrome が停止しました。再起動します...");
                twitterBot.reconnect();
                Thread.sleep(3000);
                twitterBot.deleteTweet(url);
                return;
            }
            throw e;
        }
    }

    private LocalDateTime parseRecordTime(Database.ScheduledPostedTweetRecord record) {
        LocalDateTime postedAt = parseDateTime(record.postedAt());
        if (postedAt != null) return postedAt;
        postedAt = parseDateTime(record.targetAt());
        if (postedAt != null) return postedAt;
        return parseDateTime(record.createdAt());
    }

    private LocalDateTime parseDateTime(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return LocalDateTime.parse(value, SQLITE_DATETIME_FORMAT);
        } catch (DateTimeParseException ignored) {
            // target_at は ISO-8601 形式で保存される
        }
        try {
            return LocalDateTime.parse(value);
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    private String formatElapsed(LocalDateTime postedAt) {
        Duration elapsed = Duration.between(postedAt, LocalDateTime.now());
        if (elapsed.isNegative()) {
            return "0分経過";
        }
        long minutes = elapsed.toMinutes();
        if (minutes < 60) {
            return minutes + "分経過";
        }
        long hours = elapsed.toHours();
        long restMinutes = minutes % 60;
        if (hours < 24) {
            return restMinutes == 0
                    ? hours + "時間経過"
                    : hours + "時間" + restMinutes + "分経過";
        }
        long days = elapsed.toDays();
        long restHours = hours % 24;
        return restHours == 0
                ? days + "日経過"
                : days + "日" + restHours + "時間経過";
    }

    private String compactExceptionMessage(Exception e) {
        String message = e.getMessage();
        if (message == null || message.isBlank()) {
            message = e.getClass().getSimpleName();
        }
        message = message.split("\\R", 2)[0].trim();
        return message.length() > 160 ? message.substring(0, 160) + "..." : message;
    }

    private void sendLongMessage(long chatId, String text) {
        if (text == null || text.isBlank()) {
            return;
        }
        String[] lines = text.split("\\R", -1);
        StringBuilder chunk = new StringBuilder();
        for (String line : lines) {
            int additional = line.length() + 1;
            if (chunk.length() > 0 && chunk.length() + additional > TELEGRAM_MESSAGE_CHUNK_LIMIT) {
                sendMessage(chatId, chunk.toString().trim());
                chunk.setLength(0);
            }
            if (line.length() > TELEGRAM_MESSAGE_CHUNK_LIMIT) {
                if (chunk.length() > 0) {
                    sendMessage(chatId, chunk.toString().trim());
                    chunk.setLength(0);
                }
                for (int start = 0; start < line.length(); start += TELEGRAM_MESSAGE_CHUNK_LIMIT) {
                    int end = Math.min(line.length(), start + TELEGRAM_MESSAGE_CHUNK_LIMIT);
                    sendMessage(chatId, line.substring(start, end));
                }
            } else {
                chunk.append(line).append('\n');
            }
        }
        if (chunk.length() > 0) {
            sendMessage(chatId, chunk.toString().trim());
        }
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
                + "下部の「" + MENU_BUTTON_TEXT + "」ボタン、/、menu、メニュー でメニューを表示できます。\n\n"
                + "/menu              — ボタンメニューを表示\n"
                + "/start, /batch     — 一括スケジュールウィザード\n"
                + "/post              — 挨拶文 + 定型文で投稿\n"
                + "/tweet <テキスト>  — 即時投稿\n"
                + "/addgreeting <文>  — 挨拶文を登録\n"
                + "/addgreetings      — 挨拶文を改行区切りで一括登録\n"
                + "/greetings         — 挨拶文一覧\n"
                + "/removegreeting <番号> — 挨拶文を削除\n"
                + "/removegreetings_all_confirm — 挨拶文を全削除\n"
                + "/delete <URL>      — ツイート削除\n"
                + "/delete_today_scheduled_confirm — 今日の予約投稿済みツイートを一括削除\n"
                + "/delete_yesterday_scheduled_confirm — 昨日の予約投稿済みツイートを一括削除\n"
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
            return "⚠️ 投稿間隔は0 または 15〜240の数字で入力してください（0=5〜10分ランダム、例：30）";
        int v = Integer.parseInt(text.trim());
        if (v != 0 && (v < 15 || v > 240))
            return "⚠️ 投稿間隔は0 または 15〜240の数字で入力してください（0=5〜10分ランダム、例：30）";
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

    private boolean isTopMenuRequest(String text) {
        return text.equals("/menu")
                || text.equals("/")
                || text.equals("メニュー")
                || text.equalsIgnoreCase("menu")
                || text.equals(MENU_BUTTON_TEXT);
    }

    private boolean isMenuNavigation(String text) {
        return isTopMenuRequest(text)
                || text.equals("/menu_accounts")
                || text.equals("/menu_greetings")
                || text.equals("/menu_status")
                || text.equals("/use_select")
                || text.equals("/removeaccount_select")
                || text.equals("/removegreeting_select")
                || text.equals("/removegreetings_all_confirm")
                || text.equals("/removegreetings_all")
                || text.equals("/delete_today_scheduled_confirm")
                || text.equals("/delete_today_scheduled")
                || text.equals("/delete_yesterday_scheduled_confirm")
                || text.equals("/delete_yesterday_scheduled")
                || text.equals("/tweet_prompt")
                || text.equals("/addaccount_prompt")
                || text.equals("/addgreeting_prompt")
                || text.equals("/addgreetings_prompt")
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
            String url = BASE_URL + token + "/sendMessage?chat_id=" + chatId
                    + "&text=" + encoded
                    + "&reply_markup=" + URLEncoder.encode(buildPersistentMenuKeyboardJson(), StandardCharsets.UTF_8);
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(10))
                    .GET().build();
            http.send(req, HttpResponse.BodyHandlers.ofString());
        } catch (Exception e) {
            System.err.println("[Bot] sendMessage エラー: " + e.getMessage());
        }
    }

    private void configureBotCommands() {
        try {
            String commands = "["
                    + "{\"command\":\"menu\",\"description\":\"メニューを表示\"},"
                    + "{\"command\":\"post\",\"description\":\"テンプレート投稿\"},"
                    + "{\"command\":\"batch\",\"description\":\"予約投稿を開始\"},"
                    + "{\"command\":\"status\",\"description\":\"本日の予約状況\"},"
                    + "{\"command\":\"list\",\"description\":\"予約一覧\"},"
                    + "{\"command\":\"delete_today_scheduled_confirm\",\"description\":\"今日の予約投稿を一括削除\"},"
                    + "{\"command\":\"delete_yesterday_scheduled_confirm\",\"description\":\"昨日の予約投稿を一括削除\"},"
                    + "{\"command\":\"help\",\"description\":\"コマンド一覧\"}"
                    + "]";
            String url = BASE_URL + token + "/setMyCommands?commands="
                    + URLEncoder.encode(commands, StandardCharsets.UTF_8);
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(10))
                    .GET().build();
            HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() != 200) {
                System.err.println("[Bot] setMyCommands HTTP " + res.statusCode() + ": " + res.body());
            }
        } catch (Exception e) {
            System.err.println("[Bot] setMyCommands エラー: " + e.getMessage());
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

    private String buildPersistentMenuKeyboardJson() {
        return "{\"keyboard\":[[{\"text\":\"" + jsonEscape(MENU_BUTTON_TEXT)
                + "\"}]],\"resize_keyboard\":true,\"is_persistent\":true,\"one_time_keyboard\":false}";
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
