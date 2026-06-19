package com.autotweet;

import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BiConsumer;

/**
 * 予約投稿・自動削除・一括スケジュールスケジューラー
 */
public class TweetScheduler {

    private static final int MAX_DAILY = 50;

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
                                int intervalMinutes, List<String> contents, int deleteAfterMinutes) {
        // 件数計算
        long totalMinutes = ChronoUnit.MINUTES.between(startTime, endTime);
        if (totalMinutes <= 0) totalMinutes += 24L * 60;
        int count = (int) (totalMinutes / intervalMinutes) + 1;

        // 上限チェック
        int todayExisting = db.getTodayTotalScheduled(chatId);
        if (todayExisting + count > MAX_DAILY) {
            return "❌ 1日" + MAX_DAILY + "件の上限を超えます\n"
                    + "現在の予約: " + todayExisting + "件 / 追加しようとした件数: " + count + "件\n"
                    + "投稿間隔を広げるか、件数を減らしてください。";
        }

        String scheduleId = UUID.randomUUID().toString();
        LocalDateTime now = LocalDateTime.now();
        List<ScheduledFuture<?>> futures = new ArrayList<>();
        int scheduled = 0;

        // count 件ぴったり予約する（break 条件のバグによる過剰スケジュールを防止）
        LocalTime current = startTime;
        for (int i = 0; i < count; i++) {
            LocalDateTime target = LocalDateTime.of(now.toLocalDate(), current);
            if (!target.isAfter(now.plusSeconds(30))) target = target.plusDays(1);

            // ランダム選択（不可視文字インジェクションは useInvisibleChars=true のときのみ）
            String raw = contents.get(random.nextInt(contents.size()));
            String content = useInvisibleChars ? injectInvisible(raw) : raw;

            long delaySec = ChronoUnit.SECONDS.between(now, target);
            final String finalContent = content;
            final String slotKey = current.toString();

            db.saveScheduledTweet(scheduleId, chatId, finalContent, slotKey);

            ScheduledFuture<?> future = scheduler.schedule(
                    () -> executeBatchPost(chatId, finalContent, deleteAfterMinutes, slotKey),
                    delaySec, TimeUnit.SECONDS);
            futures.add(future);
            scheduled++;

            current = current.plusMinutes(intervalMinutes);
        }

        // Futures を登録（既存と結合）
        chatFutures.merge(chatId, futures, (old, neo) -> { old.addAll(neo); return old; });

        notifier.accept(chatId, "✅ 一括予約完了！\n"
                + "⏰ " + startTime + "〜" + endTime + "（" + intervalMinutes + "分ごと）\n"
                + "📊 " + scheduled + "件を予約しました\n"
                + (deleteAfterMinutes > 0 ? "🗑 各投稿 " + deleteAfterMinutes + "分後に自動削除" : ""));
        return null; // success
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
                String url = postWithReconnect(chatId, content);
                db.saveTweet(url, content);
                notifier.accept(chatId, "✅ 投稿しました!\n" + url);

                scheduleShadowBanCheck(chatId);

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
    private void executeBatchPost(long chatId, String content, int deleteAfterMinutes, String slotKey) {
        seleniumExecutor.submit(() -> {
            try {
                String url = postWithReconnect(chatId, content);
                db.saveTweet(url, content);
                db.markScheduledPosted(chatId, slotKey, url);
                notifier.accept(chatId, "✅ 予約投稿: " + slotKey + "\n" + url);

                scheduleShadowBanCheck(chatId);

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

    // ===================== シャドウBANチェック（投稿後4〜5分遅延） =====================

    /**
     * 投稿後4〜5分後にシャドウBANチェックを予約する。
     * X新アルゴリズム（2025年5月〜）では投稿が検索に反映されるまで約3分かかるため、
     * 余裕を持って4〜5分後に外部サイトでチェックする。
     */
    private void scheduleShadowBanCheck(long chatId) {
        int delaySec = 240 + random.nextInt(61); // 4分〜5分のランダム
        notifier.accept(chatId, "⏳ " + (delaySec / 60) + "分後にシャドウBANチェックを実行します...");
        scheduler.schedule(() -> runShadowBanCheck(chatId), delaySec, TimeUnit.SECONDS);
    }

    private void runShadowBanCheck(long chatId) {
        seleniumExecutor.submit(() -> {
            try {
                String username = twitterBot.getUsername();
                notifier.accept(chatId, "🕵️ @" + username + " シャドウBANチェック中...");
                ExternalShadowBanChecker checker = new ExternalShadowBanChecker(twitterBot.getDriver());
                ExternalShadowBanChecker.Result result = checker.check(username);
                notifier.accept(chatId, result.formatNotification(username));
            } catch (Exception e) {
                System.err.println("[Scheduler] シャドウBANチェックエラー: " + e.getMessage());
            }
        });
    }

    // ===================== Chrome 再接続ラッパー =====================

    /**
     * 投稿を試みる。Chrome が死んでいたら再起動して1回リトライする。
     */
    private String postWithReconnect(long chatId, String content) throws Exception {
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
