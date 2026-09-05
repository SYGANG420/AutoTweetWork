package com.autotweet;

import java.time.LocalTime;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.stream.Collectors;

/**
 * /start コマンドの対話フロー状態管理（チャットIDごとに保持）
 */
public class ConversationSession {

    public enum State {
        IDLE,
        CONFIRMING,              // URL削除確認待ち
        WAITING_TWEET_TEXT,      // ボタン起点の手入力投稿本文待ち
        WAITING_ADD_ACCOUNT,     // ボタン起点のアカウント名待ち
        WAITING_ADD_GREETING,    // ボタン起点の挨拶文待ち
        WAITING_ADD_GREETINGS_BULK, // ボタン起点の挨拶文一括登録待ち
        WAITING_DELETE_URL,      // ボタン起点の削除URL待ち

        // ---- 一括スケジュールウィザード ----
        BATCH_WAITING_START,     // ① 開始時間待ち
        BATCH_WAITING_END,       // ② 終了時間待ち
        BATCH_WAITING_INTERVAL,  // ③ 投稿間隔待ち
        BATCH_WAITING_DELETE,    // ④ 削除時間待ち
        BATCH_WAITING_CONTENT_MODE, // ⑤ 投稿内容モード待ち
        BATCH_WAITING_CONTENT,   // ⑤ 投稿内容待ち（複数行）
        BATCH_CONFIRMING         // ⑥ 確認待ち
    }

    public enum BatchContentMode {
        MANUAL,
        TEMPLATE
    }

    public State state = State.IDLE;

    // ---- 1件投稿用フィールド ----
    public LocalTime scheduledTime;
    public int deleteAfterMinutes;
    public String tweetContent;

    // ---- 一括スケジュール用フィールド ----
    public LocalTime batchStartTime;
    public LocalTime batchEndTime;
    public int batchIntervalMinutes;
    public int pendingIntervalMinutes; // 警告フロー用 一時保存
    public int batchDeleteAfterMinutes;
    public BatchContentMode batchContentMode = BatchContentMode.MANUAL;
    public List<String> batchContents;
    public List<LocalTime> batchScheduledTimes;

    public void reset() {
        state = State.IDLE;
        scheduledTime = null;
        deleteAfterMinutes = 0;
        tweetContent = null;
        batchStartTime = null;
        batchEndTime = null;
        batchIntervalMinutes = 0;
        pendingIntervalMinutes = 0;
        batchDeleteAfterMinutes = 0;
        batchContentMode = BatchContentMode.MANUAL;
        batchContents = null;
        batchScheduledTimes = null;
    }

    /** 1件投稿の確認テキスト */
    public String confirmText() {
        return "以下の内容で予約しますか？\n\n"
                + "⏰ 投稿時刻: " + scheduledTime + "\n"
                + "🗑 削除: " + (deleteAfterMinutes > 0 ? deleteAfterMinutes + "分後" : "しない") + "\n"
                + "📝 内容:\n" + tweetContent + "\n\n"
                + "/confirm で確定  /cancel でキャンセル";
    }

    /** 一括スケジュールの総件数 */
    public int calcBatchCount() {
        if (batchScheduledTimes != null && !batchScheduledTimes.isEmpty()) {
            return batchScheduledTimes.size();
        }
        if (batchStartTime == null || batchEndTime == null || batchIntervalMinutes <= 0) return 0;
        long totalMinutes = java.time.temporal.ChronoUnit.MINUTES.between(batchStartTime, batchEndTime);
        if (totalMinutes <= 0) totalMinutes += 24L * 60;
        return (int) (totalMinutes / batchIntervalMinutes) + 1;
    }

    /** 一括スケジュールの確認テキスト */
    public String batchConfirmText() {
        int count = calcBatchCount();
        int patterns = batchContents != null ? batchContents.size() : 0;
        String intervalText = batchIntervalMinutes == 0
                ? "5〜10分ランダム"
                : batchIntervalMinutes + "分ごと";
        String contentText = batchContentMode == BatchContentMode.TEMPLATE
                ? "/postと同じ自動組み立て"
                : patterns + " パターンをランダムで使用";
        return "以下の内容で予約します：\n\n"
                + "⏰ " + batchStartTime + "〜" + batchEndTime
                + "（" + intervalText + "）\n"
                + "📊 合計 " + count + " 件\n"
                + "🗑 各投稿 " + (batchDeleteAfterMinutes > 0 ? batchDeleteAfterMinutes + "分後に削除" : "削除しない") + "\n"
                + "📝 " + contentText + "\n\n"
                + "/confirm で確定  /cancel でキャンセル";
    }

    /**
     * セッションを文字列にシリアライズ（SQLite 保存用）
     * フォーマット: STATE|scheduledTime|deleteAfterMinutes|tweetContent(B64)|batchStartTime|batchEndTime|batchIntervalMinutes|pendingIntervalMinutes|batchDeleteAfterMinutes|batchContents(B64,B64,...)|batchContentMode|batchScheduledTimes(HH:mm,HH:mm,...)
     */
    public String serialize() {
        String tc = tweetContent != null
                ? Base64.getEncoder().encodeToString(tweetContent.getBytes(java.nio.charset.StandardCharsets.UTF_8))
                : "";
        String bc = (batchContents != null && !batchContents.isEmpty())
                ? batchContents.stream()
                    .map(s -> Base64.getEncoder().encodeToString(s.getBytes(java.nio.charset.StandardCharsets.UTF_8)))
                    .collect(Collectors.joining(","))
                : "";
        String bst = (batchScheduledTimes != null && !batchScheduledTimes.isEmpty())
                ? batchScheduledTimes.stream()
                    .map(LocalTime::toString)
                    .collect(Collectors.joining(","))
                : "";
        return String.join("|",
                state.name(),
                scheduledTime != null ? scheduledTime.toString() : "",
                String.valueOf(deleteAfterMinutes),
                tc,
                batchStartTime != null ? batchStartTime.toString() : "",
                batchEndTime != null ? batchEndTime.toString() : "",
                String.valueOf(batchIntervalMinutes),
                String.valueOf(pendingIntervalMinutes),
                String.valueOf(batchDeleteAfterMinutes),
                bc,
                batchContentMode.name(),
                bst);
    }

    /**
     * 文字列からセッションを復元（SQLite 読み込み用）
     * デシリアライズ失敗時は IDLE の新規セッションを返す
     */
    public static ConversationSession deserialize(String data) {
        ConversationSession s = new ConversationSession();
        if (data == null || data.isBlank()) return s;
        String[] parts = data.split("\\|", -1);
        if (parts.length < 10) return s;
        try {
            s.state                = State.valueOf(parts[0]);
            s.scheduledTime        = parts[1].isEmpty() ? null : LocalTime.parse(parts[1]);
            s.deleteAfterMinutes   = Integer.parseInt(parts[2]);
            s.tweetContent         = parts[3].isEmpty() ? null
                    : new String(Base64.getDecoder().decode(parts[3]), java.nio.charset.StandardCharsets.UTF_8);
            s.batchStartTime       = parts[4].isEmpty() ? null : LocalTime.parse(parts[4]);
            s.batchEndTime         = parts[5].isEmpty() ? null : LocalTime.parse(parts[5]);
            s.batchIntervalMinutes = Integer.parseInt(parts[6]);
            s.pendingIntervalMinutes = Integer.parseInt(parts[7]);
            s.batchDeleteAfterMinutes = Integer.parseInt(parts[8]);
            if (!parts[9].isEmpty()) {
                s.batchContents = Arrays.stream(parts[9].split(","))
                        .map(encoded -> new String(Base64.getDecoder().decode(encoded), java.nio.charset.StandardCharsets.UTF_8))
                        .collect(Collectors.toList());
            }
            if (parts.length > 10 && !parts[10].isEmpty()) {
                s.batchContentMode = BatchContentMode.valueOf(parts[10]);
            }
            if (parts.length > 11 && !parts[11].isEmpty()) {
                s.batchScheduledTimes = Arrays.stream(parts[11].split(","))
                        .map(LocalTime::parse)
                        .collect(Collectors.toList());
            }
        } catch (Exception e) {
            System.err.println("[Session] deserialize 失敗 (" + e.getMessage() + ") → 新規セッションで続行");
            return new ConversationSession();
        }
        return s;
    }
}
