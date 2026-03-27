package com.autotweet;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * アカウントごとの直近3回スコアを管理する
 *
 * 誤検知防止ルール:
 *   raw status == BANNED かつ 3回連続 score >= 0.70 でない場合 → WARNING に下げる
 *   3回連続 score >= 0.70 → BANNED 確定 (confirmed=true)
 */
public class BanCheckHistory {

    private static final int    WINDOW    = 3;
    private static final double BAN_SCORE = ScoreCalculator.THRESHOLD_BANNED;

    private final Deque<Double> scores = new ArrayDeque<>(WINDOW);

    public synchronized void record(double score) {
        if (scores.size() >= WINDOW) scores.poll();
        scores.addLast(score);
    }

    /** 直近 WINDOW 回がすべて BAN_SCORE 以上か */
    public synchronized boolean isConfirmedBanned() {
        if (scores.size() < WINDOW) return false;
        return scores.stream().allMatch(s -> s >= BAN_SCORE);
    }

    /**
     * 誤検知防止: raw status が BANNED でも確定していなければ WARNING に下げる
     * raw status が WARNING/OK の場合はそのまま返す
     */
    public synchronized BanStatus applyHistory(BanStatus rawStatus) {
        if (rawStatus == BanStatus.BANNED && !isConfirmedBanned()) {
            return BanStatus.WARNING; // まだ確定ではない
        }
        return rawStatus;
    }

    public synchronized int size() { return scores.size(); }

    /** テスト用: 履歴クリア */
    public synchronized void clear() { scores.clear(); }
}
