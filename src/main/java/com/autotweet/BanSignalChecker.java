package com.autotweet;

/** 個別シグナルチェッカーのインターフェース */
public interface BanSignalChecker {
    String signalId();
    double weight();
    SignalResult check(BanCheckContext ctx) throws Exception;
}
