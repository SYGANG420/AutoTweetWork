package com.autotweet;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BiConsumer;

/**
 * 予約投稿・自動削除・一括スケジュールスケジューラー
 */
public class TweetScheduler {

    private static final int MAX_DAILY = 200;
    private static final int LOW_IMPRESSION_THRESHOLD = 10;
    private static final DateTimeFormatter SQLITE_DATETIME_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter TIME_OF_DAY_FORMAT =
            DateTimeFormatter.ofPattern("HH:mm");
    private static final int MIN_SCHEDULE_LEAD_SECONDS = 30;

    record BatchTarget(LocalTime scheduledTime, LocalDateTime targetAt) {}

    private final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(10);
    private final ExecutorService seleniumExecutor;
    private final TwitterBot twitterBot;
    private final Database db;
    private final BiConsumer<Long, String> notifier;
    private final Random random = new Random();

    // チャットIDごとの ScheduledFuture リスト（一括キャンセル用）
    private final ConcurrentHashMap<Long, List<ScheduledFuture<?>>> chatFutures = new ConcurrentHashMap<>();

    // 不可視文字（同一文言回避） — デフォルト ON（常時有効）
    private static final char[] INVISIBLE = {'\u200B', '\u200C', '\u200D', '\uFEFF'};
    private volatile boolean useInvisibleChars = true;

    /** 不可視文字インジェクションの有効/無効を切り替える */
    public void setUseInvisibleChars(boolean enabled) {
        this.useInvisibleChars = enabled;
        System.out.println("[Scheduler] 不可視文字インジェクション: " + (enabled ? "ON" : "OFF"));
    }

    public boolean isUseInvisibleChars() { return useInvisibleChars; }

    public TweetScheduler(ExecutorService seleniumExecutor, TwitterBot twitterBot,
                          Database db, BiConsumer<Long, String> notifier) {
        this.seleniumExecutor = seleniumExecutor;
        this.twitterBot = twitterBot;
        this.db = db;
        this.notifier = notifier;
    }

    // ===================== 1件予約 =====================

    public void restorePendingSchedules() {
        List<Database.PendingScheduledRecord> pending = db.getRestorablePendingScheduled();
        if (pending.isEmpty()) {
            return;
        }

        LocalDateTime now = LocalDateTime.now();
        int restored = 0;
        int ignored = 0;

        for (Database.PendingScheduledRecord record : pending) {
            LocalDateTime target = parseTargetAt(record.targetAt());
            if (target == null || !target.isAfter(now.plusSeconds(30))) {
                ignored++;
                continue;
            }

            ConversationSession.BatchContentMode contentMode = parseContentMode(record.contentMode(), record.content());
            long delaySec = ChronoUnit.SECONDS.between(now, target);
            ScheduledFuture<?> future = scheduler.schedule(
                    () -> executeBatchPost(record.chatId(), record.content(), record.deleteAfterMinutes(),
                            record.scheduledTime(), contentMode, record.id()),
                    delaySec, TimeUnit.SECONDS);
            chatFutures.computeIfAbsent(record.chatId(), id -> new CopyOnWriteArrayList<>()).add(future);
            restored++;
        }

        System.out.println("[Scheduler] pending予約復元: restored=" + restored + " ignored=" + ignored);
    }

    private LocalDateTime parseTargetAt(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return LocalDateTime.parse(raw);
        } catch (DateTimeParseException e) {
            try {
                return LocalDateTime.parse(raw, SQLITE_DATETIME_FORMAT);
            } catch (DateTimeParseException ignored) {
                return null;
            }
        }
    }

    private ConversationSession.BatchContentMode parseContentMode(String raw, String content) {
        if (raw != null && !raw.isBlank()) {
            try {
                return ConversationSession.BatchContentMode.valueOf(raw);
            } catch (IllegalArgumentException ignored) {
                // fall through
            }
        }
        if (TemplatePostComposer.SCHEDULED_TEMPLATE_PLACEHOLDER.equals(content)) {
            return ConversationSession.BatchContentMode.TEMPLATE;
        }
        return ConversationSession.BatchContentMode.MANUAL;
    }

    public void schedule(long chatId, LocalTime time, String content, int deleteAfterMinutes) {
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime target = LocalDateTime.of(now.toLocalDate(), time);
        if (!target.isAfter(now.plusSeconds(30))) target = target.plusDays(1);

        long delaySec = ChronoUnit.SECONDS.between(now, target);
        System.out.printf("[Scheduler] %s に投稿予約 (%.1f時間後)%n", time, delaySec / 3600.0);

        scheduler.schedule(
                () -> executePost(chatId, content, deleteAfterMinutes, null),
                delaySec, TimeUnit.SECONDS);

        notifier.accept(chatId,
                "予約完了！\n⏰ " + target.toLocalTime()
                        + (deleteAfterMinutes > 0 ? "\n🗑 " + deleteAfterMinutes + "分後に自動削除" : ""));
    }

    // ===================== 一括スケジュール =====================

    /**
     * 開始時刻〜終了時刻を interval 分ごとに投稿予約する
     * @return エラーメッセージ（成功時 null）
     */
    public String scheduleBatch(long chatId, LocalTime startTime, LocalTime endTime,
                                int intervalMinutes, List<LocalTime> scheduledTimes,
                                ConversationSession.BatchContentMode contentMode,
                                List<String> contents, int deleteAfterMinutes) {
        if (scheduledTimes == null || scheduledTimes.isEmpty()) {
            return "❌ 予約時刻が作成されていません。もう一度 /start から設定してください。";
        }
        if (contentMode == null) {
            contentMode = ConversationSession.BatchContentMode.MANUAL;
        }

        LocalDateTime now = LocalDateTime.now();
        List<BatchTarget> targets = resolveBatchTargets(scheduledTimes, now);
        int count = targets.size();
        if (count == 0) {
            return "❌ 予約可能な時刻がありません。開始・終了時間を確認してください。";
        }

        // 上限チェック
        int todayExisting = db.getTodayTotalScheduled(chatId);
        if (todayExisting + count > MAX_DAILY) {
            return "❌ 1日" + MAX_DAILY + "件の上限を超えます\n"
                    + "現在の予約: " + todayExisting + "件 / 追加しようとした件数: " + count + "件\n"
                    + "投稿間隔を広げるか、件数を減らしてください。";
        }

        String scheduleId = UUID.randomUUID().toString();
        List<ScheduledFuture<?>> futures = new ArrayList<>();
        int scheduled = 0;
        int skippedTooSoon = scheduledTimes.size() - targets.size();

        for (BatchTarget batchTarget : targets) {
            LocalTime scheduledTime = batchTarget.scheduledTime();
            LocalDateTime target = batchTarget.targetAt();

            long delaySec = ChronoUnit.SECONDS.between(now, target);
            String content = contentForSchedule(contentMode, contents);
            final String finalContent = content;
            final String slotKey = scheduledTime.toString();
            final ConversationSession.BatchContentMode finalContentMode = contentMode;

            long scheduledTweetId = db.saveScheduledTweet(scheduleId, chatId, finalContent, slotKey,
                    target, finalContentMode, deleteAfterMinutes);
            if (scheduledTweetId <= 0) {
                System.err.println("[Scheduler] 予約DB保存に失敗したためスキップ: " + slotKey);
                continue;
            }
            final long finalScheduledTweetId = scheduledTweetId;

            ScheduledFuture<?> future = scheduler.schedule(
                    () -> executeBatchPost(chatId, finalContent, deleteAfterMinutes, slotKey, finalContentMode, finalScheduledTweetId),
                    delaySec, TimeUnit.SECONDS);
            futures.add(future);
            scheduled++;
        }

        // Futures を登録（既存と結合）
        if (scheduled == 0) {
            return "❌ 予約のDB保存に失敗しました。予約は登録されていません。";
        }

        chatFutures.merge(chatId, futures, (old, neo) -> { old.addAll(neo); return old; });

        String intervalText = intervalMinutes == 0 ? "5〜10分ランダム（登録時に確定）" : intervalMinutes + "分ごと";
        String contentText = contentMode == ConversationSession.BatchContentMode.TEMPLATE
                ? "\n📝 /postと同じ自動組み立て"
                : "";
        notifier.accept(chatId, "✅ 一括予約完了！\n"
                + "⏰ " + startTime + "〜" + endTime + "（" + intervalText + "）\n"
                + "📊 " + scheduled + "件を予約しました\n"
                + (deleteAfterMinutes > 0 ? "🗑 各投稿 " + deleteAfterMinutes + "分後に自動削除" : "🗑 削除しない")
                + contentText
                + (skippedTooSoon > 0 ? "\n⚠️ 現在時刻に近すぎる枠をスキップ: " + skippedTooSoon + "件" : ""));
        return null; // success
    }

    static List<BatchTarget> resolveBatchTargets(List<LocalTime> scheduledTimes, LocalDateTime now) {
        if (scheduledTimes == null || scheduledTimes.isEmpty() || now == null) {
            return List.of();
        }

        List<BatchTarget> todayTargets = buildTargetsOnDate(scheduledTimes, now.toLocalDate());
        LocalDateTime threshold = now.plusSeconds(MIN_SCHEDULE_LEAD_SECONDS);
        List<BatchTarget> futureTodayTargets = todayTargets.stream()
                .filter(target -> target.targetAt().isAfter(threshold))
                .toList();

        if (!futureTodayTargets.isEmpty()) {
            return futureTodayTargets;
        }
        return buildTargetsOnDate(scheduledTimes, now.toLocalDate().plusDays(1));
    }

    private static List<BatchTarget> buildTargetsOnDate(List<LocalTime> scheduledTimes, LocalDate baseDate) {
        List<BatchTarget> targets = new ArrayList<>();
        LocalDate targetDate = baseDate;
        LocalTime previousTime = null;

        for (LocalTime scheduledTime : scheduledTimes) {
            if (previousTime != null && !scheduledTime.isAfter(previousTime)) {
                targetDate = targetDate.plusDays(1);
            }
            targets.add(new BatchTarget(scheduledTime, LocalDateTime.of(targetDate, scheduledTime)));
            previousTime = scheduledTime;
        }
        return targets;
    }

    private String contentForSchedule(ConversationSession.BatchContentMode contentMode, List<String> contents) {
        if (contentMode == ConversationSession.BatchContentMode.TEMPLATE) {
            return TemplatePostComposer.SCHEDULED_TEMPLATE_PLACEHOLDER;
        }
        if (contents == null || contents.isEmpty()) {
            return "";
        }
        String raw = contents.get(random.nextInt(contents.size()));
        return useInvisibleChars ? injectInvisible(raw) : raw;
    }

    // ===================== キャンセル =====================

    public void cancelAllPending(long chatId) {
        List<ScheduledFuture<?>> futures = chatFutures.remove(chatId);
        int cancelled = 0;
        if (futures != null) {
            for (ScheduledFuture<?> f : futures) {
                if (!f.isDone() && !f.isCancelled()) {
                    f.cancel(false);
                    cancelled++;
                }
            }
        }
        int dbCancelled = db.cancelAllScheduled(chatId);
        notifier.accept(chatId, "🗑 " + Math.max(cancelled, dbCancelled) + " 件の予約をキャンセルしました");
    }

    // ===================== 実行処理 =====================

    /** 通常の1件投稿実行 */
    private void executePost(long chatId, String content, int deleteAfterMinutes, String slotKey) {
        seleniumExecutor.submit(() -> {
            try {
                notifier.accept(chatId, "予約投稿を実行中...");
                TwitterBot.TweetPostResult result = postWithReconnect(chatId, content);
                String url = result.url();
                db.saveTweet(url, result.postedText());
                notifier.accept(chatId, "✅ 投稿しました!\n" + url + postNoticeSuffix(result));

                if (deleteAfterMinutes > 0) {
                    scheduler.schedule(() -> executeDelete(chatId, url, null),
                            deleteAfterMinutes, TimeUnit.MINUTES);
                    notifier.accept(chatId, "⏳ " + deleteAfterMinutes + "分後に自動削除します");
                }
            } catch (Exception e) {
                notifier.accept(chatId, "❌ 投稿エラー: " + e.getMessage());
                System.err.println("[Scheduler] 投稿エラー: " + e.getMessage());
            }
        });
    }

    /** 一括スケジュールの投稿実行 */
    private void executeBatchPost(long chatId, String scheduledContent, int deleteAfterMinutes,
                                  String slotKey, ConversationSession.BatchContentMode contentMode) {
        executeBatchPost(chatId, scheduledContent, deleteAfterMinutes, slotKey, contentMode, -1L);
    }

    private void executeBatchPost(long chatId, String scheduledContent, int deleteAfterMinutes,
                                  String slotKey, ConversationSession.BatchContentMode contentMode,
                                  long scheduledTweetId) {
        seleniumExecutor.submit(() -> {
            try {
                notifyPreviousScheduledImpressions(chatId);

                String accountName = twitterBot.getUsername();
                String content = scheduledContent;
                TemplatePostComposer.Composed composed = null;
                if (contentMode == ConversationSession.BatchContentMode.TEMPLATE) {
                    composed = TemplatePostComposer.compose(db, accountName);
                    content = composed.content();
                    if (composed.greetingMissing()) {
                        notifier.accept(chatId, "ℹ️ 挨拶文が未登録のため、定型文のみで予約投稿します。");
                    }
                }

                TwitterBot.TweetPostResult result = postWithReconnect(chatId, content);
                String url = result.url();
                db.saveTweet(url, result.postedText());
                if (scheduledTweetId > 0) {
                    db.markScheduledPosted(scheduledTweetId, url);
                } else {
                    db.markScheduledPosted(chatId, slotKey, url);
                }
                if (composed != null) {
                    db.advancePart2Rotation(accountName, composed.part2TemplateIndex());
                    if (composed.greetingId() != null) {
                        db.setLastGreetingId(accountName, composed.greetingId());
                    }
                }
                String templateSuffix = composed != null ? "\n\n② 定型文: " + composed.part2TemplateIndex() + "番" : "";
                notifier.accept(chatId, "✅ 予約投稿: " + slotKey + "\n" + url
                        + templateSuffix + postNoticeSuffix(result));

                if (deleteAfterMinutes > 0) {
                    scheduler.schedule(() -> executeDelete(chatId, url, slotKey),
                            deleteAfterMinutes, TimeUnit.MINUTES);
                }
            } catch (Exception e) {
                notifier.accept(chatId, "❌ 予約投稿エラー（" + slotKey + "）: " + e.getMessage());
                System.err.println("[Scheduler] バッチ投稿エラー: " + e.getMessage());
            }
        });
    }

    private void notifyPreviousScheduledImpressions(long chatId) {
        Database.PreviousScheduledTweetRecord previous = db.getLastCompletedScheduledTweet(chatId);
        if (previous == null) {
            notifier.accept(chatId, "📊 前回予約投稿: なし（表示回数チェックをスキップ）");
            return;
        }

        String timing = previousTimingLabel(previous);
        if ("deleted".equals(previous.status())) {
            notifier.accept(chatId,
                    "📊 前回予約投稿" + timing + "の表示回数: 取得できませんでした\n"
                            + "理由: 前回投稿は削除済みです\n"
                            + previous.url());
            return;
        }

        try {
            TwitterBot.TweetImpressionResult impressions = twitterBot.fetchTweetImpressions(previous.url());
            long count = impressions.count();
            String prefix = count < LOW_IMPRESSION_THRESHOLD ? "⚠️ " : "📊 ";
            String warning = count < LOW_IMPRESSION_THRESHOLD
                    ? "\n⚠️ 10未満です。露出が非常に少ない可能性があります。"
                    : "";
            notifier.accept(chatId,
                    prefix + "前回予約投稿" + timing + "の表示回数: " + count
                            + warning + "\n" + previous.url());
        } catch (Exception e) {
            String message = compactExceptionMessage(e);
            System.err.println("[Scheduler] 前回予約投稿の表示回数取得エラー: " + message);
            notifier.accept(chatId,
                    "📊 前回予約投稿" + timing + "の表示回数: 取得できませんでした\n"
                            + "理由: " + message + "\n"
                            + previous.url());
        }
    }

    private String previousTimingLabel(Database.PreviousScheduledTweetRecord previous) {
        LocalDateTime postedAt = parseSqliteDateTime(previous.postedAt());
        if (postedAt != null) {
            return "(" + postedAt.format(TIME_OF_DAY_FORMAT) + " / " + formatElapsed(postedAt) + ")";
        }
        if (previous.scheduledTime() != null && !previous.scheduledTime().isBlank()) {
            return "(" + previous.scheduledTime() + ")";
        }
        return "";
    }

    private LocalDateTime parseSqliteDateTime(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return LocalDateTime.parse(value, SQLITE_DATETIME_FORMAT);
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    private String formatElapsed(LocalDateTime postedAt) {
        Duration elapsed = Duration.between(postedAt, LocalDateTime.now());
        if (elapsed.isNegative()) {
            return "0分前";
        }
        long minutes = elapsed.toMinutes();
        if (minutes < 60) {
            return minutes + "分前";
        }
        long hours = elapsed.toHours();
        if (hours < 24) {
            long restMinutes = minutes % 60;
            return restMinutes == 0 ? hours + "時間前" : hours + "時間" + restMinutes + "分前";
        }
        long days = elapsed.toDays();
        return days + "日前";
    }

    private String compactExceptionMessage(Exception e) {
        String message = e.getMessage();
        if (message == null || message.isBlank()) {
            message = e.getClass().getSimpleName();
        }
        message = message.split("\\R", 2)[0].trim();
        return message.length() > 140 ? message.substring(0, 140) + "..." : message;
    }

    /** 削除実行 */
    private void executeDelete(long chatId, String url, String slotKey) {
        seleniumExecutor.submit(() -> {
            try {
                deleteWithReconnect(chatId, url);
                db.markDeleted(url);
                if (slotKey != null) db.markScheduledDeleted(chatId, slotKey);
                notifier.accept(chatId, "🗑 自動削除しました:\n" + url);
            } catch (Exception e) {
                notifier.accept(chatId, "❌ 削除エラー: " + e.getMessage());
                System.err.println("[Scheduler] 削除エラー: " + e.getMessage());
            }
        });
    }

    private void shadowBanCheck(long chatId) {
        try {
            TwitterBot.ShadowBanResult ban = twitterBot.checkShadowBan();
            if (ban.hasBan()) notifier.accept(chatId, "⚠️ シャドウBAN検知:\n" + ban.summary());
        } catch (Exception e) {
            System.err.println("[Scheduler] シャドウBANチェックエラー: " + e.getMessage());
        }
    }

    // ===================== Chrome 再接続ラッパー =====================

    /**
     * 投稿を試みる。Chrome が死んでいたら再起動して1回リトライする。
     */
    private TwitterBot.TweetPostResult postWithReconnect(long chatId, String content) throws Exception {
        try {
            return twitterBot.postTweet(content);
        } catch (Exception e) {
            if (!twitterBot.isAlive()) {
                notifier.accept(chatId, "⚠️ Chrome が停止しました。再起動します...");
                twitterBot.reconnect();
                Thread.sleep(3000);
                notifier.accept(chatId, "🔄 再起動完了。投稿を再試行します...");
                return twitterBot.postTweet(content);
            }
            throw e;
        }
    }

    private String postNoticeSuffix(TwitterBot.TweetPostResult result) {
        StringBuilder sb = new StringBuilder();
        if (result.hasTextNotice()) {
            sb.append("\n\n⚠️ ").append(result.textNotice());
        }
        return sb.toString();
    }

    /**
     * 削除を試みる。Chrome が死んでいたら再起動して1回リトライする。
     */
    private void deleteWithReconnect(long chatId, String url) throws Exception {
        try {
            twitterBot.deleteTweet(url);
        } catch (Exception e) {
            if (!twitterBot.isAlive()) {
                notifier.accept(chatId, "⚠️ Chrome が停止しました。再起動します...");
                twitterBot.reconnect();
                Thread.sleep(3000);
                twitterBot.deleteTweet(url);
            } else {
                throw e;
            }
        }
    }

    // ===================== 不可視文字インジェクション =====================

    private String injectInvisible(String text) {
        int count = 1 + random.nextInt(3);
        StringBuilder sb = new StringBuilder(text);
        for (int i = 0; i < count; i++) {
            sb.append(INVISIBLE[random.nextInt(INVISIBLE.length)]);
        }
        return sb.toString();
    }

    // ===================== ステータス =====================

    public Database.ScheduleStatus getStatus(long chatId) {
        return db.getTodayStatus(chatId);
    }

    public List<Database.PendingItem> getPending(long chatId) {
        return db.getPendingScheduled(chatId);
    }

    public void shutdown() {
        scheduler.shutdownNow();
    }
}
