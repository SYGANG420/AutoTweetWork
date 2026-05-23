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

        // ---- 一括スケジュールウィザード ----
        BATCH_WAITING_START,     // ① 開始時間待ち
        BATCH_WAITING_END,       // ② 終了時間待ち
        BATCH_WAITING_INTERVAL,  // ③ 投稿間隔待ち
        BATCH_WAITING_DELETE,    // ④ 削除時間待ち
        BATCH_WAITING_CONTENT,   // ⑤ 投稿内容待ち（複数行）
        BATCH_CONFIRMING,        // ⑥ 確認待ち

        // ---- アカウントログインウィザード ----
        LOGIN_WAITING_PASSWORD,  // パスワード待ち（旧フロー・使用停止）
        LOGIN_WAITING_2FA,       // TOTP/メール 2FA認証コード待ち
        LOGIN_WAITING_SMS,       // SMS認証コード待ち
        LOGIN_WAITING_MANUAL,    // 手動ログイン待ち（noVNC経由）
        LOGIN_WAITING_USERNAME,  // ボタンから新規ログイン選択後、@username 入力待ち

        // ---- その他入力待ち ----
        TWEET_WAITING_CONTENT    // 即時投稿ボタン押下後、本文入力待ち
    }

    public State state = State.IDLE;

    // ---- 1件投稿用フィールド ----
    public LocalTime scheduledTime;
    public int deleteAfterMinutes;
    public String tweetContent;

    // ---- ログイン用フィールド ----
    public String loginUsername;

    // ---- 一括スケジュール用フィールド ----
    public LocalTime batchStartTime;
    public LocalTime batchEndTime;
    public int batchIntervalMinutes;
    public int pendingIntervalMinutes; // 警告フロー用 一時保存
    public int batchDeleteAfterMinutes;
    public List<String> batchContents;

    public void reset() {
        state = State.IDLE;
        scheduledTime = null;
        deleteAfterMinutes = 0;
        tweetContent = null;
        loginUsername = null;
        batchStartTime = null;
        batchEndTime = null;
        batchIntervalMinutes = 0;
        pendingIntervalMinutes = 0;
        batchDeleteAfterMinutes = 0;
        batchContents = null;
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
        if (batchStartTime == null || batchEndTime == null || batchIntervalMinutes <= 0) return 0;
        long totalMinutes = java.time.temporal.ChronoUnit.MINUTES.between(batchStartTime, batchEndTime);
        if (totalMinutes <= 0) totalMinutes += 24L * 60;
        return (int) (totalMinutes / batchIntervalMinutes) + 1;
    }

    /** 一括スケジュールの確認テキスト */
    public String batchConfirmText() {
        int count = calcBatchCount();
        int patterns = batchContents != null ? batchContents.size() : 0;
        return "以下の内容で予約します：\n\n"
                + "⏰ " + batchStartTime + "〜" + batchEndTime
                + "（" + batchIntervalMinutes + "分ごと）\n"
                + "📊 合計 " + count + " 件\n"
                + "🗑 各投稿 " + (batchDeleteAfterMinutes > 0 ? batchDeleteAfterMinutes + "分後に削除" : "削除しない") + "\n"
                + "📝 " + patterns + " パターンをランダムで使用\n\n"
                + "/confirm で確定  /cancel でキャンセル";
    }

    /**
     * セッションを文字列にシリアライズ（SQLite 保存用）
     * フォーマット: STATE|scheduledTime|deleteAfterMinutes|tweetContent(B64)|batchStartTime|batchEndTime|batchIntervalMinutes|pendingIntervalMinutes|batchDeleteAfterMinutes|batchContents(B64,B64,...)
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
        String lu = loginUsername != null
                ? Base64.getEncoder().encodeToString(loginUsername.getBytes(java.nio.charset.StandardCharsets.UTF_8))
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
                lu);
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
                s.loginUsername = new String(Base64.getDecoder().decode(parts[10]), java.nio.charset.StandardCharsets.UTF_8);
            }
        } catch (Exception e) {
            System.err.println("[Session] deserialize 失敗 (" + e.getMessage() + ") → 新規セッションで続行");
            return new ConversationSession();
        }
        return s;
    }
}
