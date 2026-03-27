package com.autotweet;

/** 各シグナルチェッカーの結果 */
public record SignalResult(String signalId, SignalStatus status, double weight, String message) {

    public boolean isTriggered() { return status == SignalStatus.TRIGGERED; }
    public boolean hasError()    { return status == SignalStatus.ERROR || status == SignalStatus.TIMEOUT; }

    // ---- ファクトリメソッド ----

    public static SignalResult ok(String id, double weight, String msg) {
        return new SignalResult(id, SignalStatus.OK, weight, msg);
    }
    public static SignalResult triggered(String id, double weight, String msg) {
        return new SignalResult(id, SignalStatus.TRIGGERED, weight, msg);
    }
    public static SignalResult error(String id, double weight, String msg) {
        return new SignalResult(id, SignalStatus.ERROR, weight, msg);
    }
    public static SignalResult timeout(String id, double weight, String msg) {
        return new SignalResult(id, SignalStatus.TIMEOUT, weight, msg);
    }

    public String icon() {
        return switch (status) {
            case OK        -> "✅";
            case TRIGGERED -> "🚨";
            case ERROR     -> "❓";
            case TIMEOUT   -> "⏰";
        };
    }
}
