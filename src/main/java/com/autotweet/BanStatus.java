package com.autotweet;

/** シャドウBAN検知の最終判定結果 */
public enum BanStatus {
    OK,       // score < 0.30  正常
    WARNING,  // 0.30 <= score < 0.70  異常の兆候
    BANNED,   // score >= 0.70 かつ 3回連続確認済み
    ERROR     // チェック自体が失敗
}
