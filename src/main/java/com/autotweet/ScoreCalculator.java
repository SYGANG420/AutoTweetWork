package com.autotweet;

import java.util.List;

/**
 * シグナル結果からスコアを計算し BanStatus を決定する
 *
 * スコア閾値:
 *   score >= 0.70  → BANNED  (3回連続で BANNED 確定)
 *   score >= 0.30  → WARNING
 *   score <  0.30  → OK
 */
public class ScoreCalculator {

    public static final double THRESHOLD_BANNED  = 0.70;
    public static final double THRESHOLD_WARNING = 0.30;

    /** TRIGGERED シグナルの weight を合計してスコアを返す */
    public double calculate(List<SignalResult> results) {
        return results.stream()
                .filter(SignalResult::isTriggered)
                .mapToDouble(SignalResult::weight)
                .sum();
    }

    /** スコアから生の BanStatus を返す（履歴補正前） */
    public BanStatus rawStatus(double score) {
        if (score >= THRESHOLD_BANNED)  return BanStatus.BANNED;
        if (score >= THRESHOLD_WARNING) return BanStatus.WARNING;
        return BanStatus.OK;
    }

    public String formatPercent(double score) {
        return String.format("%.0f%%", score * 100);
    }
}
