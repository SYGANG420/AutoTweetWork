package com.autotweet;

/** 個別シグナルの状態 */
public enum SignalStatus {
    OK,        // 問題なし（スコア加算なし）
    TRIGGERED, // BAN兆候あり（スコア加算）
    ERROR,     // DOM変更等でチェック不可（スコア加算なし）
    TIMEOUT    // ネットワーク障害（スコア加算なし）
}
