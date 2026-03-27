package com.autotweet;

import java.time.LocalDateTime;
import java.util.List;

/** BAN検知の最終結果 */
public record BanCheckResult(
        String username,
        double score,
        BanStatus status,
        List<SignalResult> signals,
        boolean confirmed,          // 3回連続 BANNED が確定したか
        LocalDateTime checkedAt
) {
    /** Telegram送信用サマリー（1行） */
    public String summary() {
        int pct = (int) (score * 100);
        return switch (status) {
            case OK      -> "✅ 正常（シャドウBANなし） BAN確率: " + pct + "%";
            case WARNING -> "⚠️ 異常を検知 BAN確率: " + pct + "%";
            case BANNED  -> "🚫 シャドウBANの可能性が高い BAN確率: " + pct + "%"
                    + (confirmed ? "（3回連続確認済み）" : "");
            case ERROR   -> "❌ チェックエラー";
        };
    }

    /** シグナル詳細（複数行） */
    public String signalDetail() {
        StringBuilder sb = new StringBuilder();
        for (SignalResult s : signals) {
            sb.append(s.icon()).append(" ")
              .append(s.signalId()).append(": ").append(s.message()).append("\n");
        }
        return sb.toString().trim();
    }
}
