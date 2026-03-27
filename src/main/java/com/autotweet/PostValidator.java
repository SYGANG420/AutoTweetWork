package com.autotweet;

/**
 * S3: 投稿成功確認 (weight=0.15)
 * lastTweetUrl から数値IDが取得できるか確認する（Selenium 不要）
 */
public class PostValidator implements BanSignalChecker {

    static final String ID     = "S3:投稿成功確認";
    static final double WEIGHT = 0.15;

    @Override public String signalId() { return ID; }
    @Override public double weight()   { return WEIGHT; }

    @Override
    public SignalResult check(BanCheckContext ctx) throws Exception {
        String tweetId = ctx.getLastTweetId();

        if (tweetId == null || tweetId.isEmpty()) {
            return SignalResult.triggered(ID, WEIGHT, "tweetId が取得できていない（URL未設定）");
        }
        // 正常な tweetId は15桁以上の数字
        if (tweetId.length() < 15) {
            return SignalResult.triggered(ID, WEIGHT, "tweetId が不正: \"" + tweetId + "\"");
        }
        return SignalResult.ok(ID, WEIGHT, "tweetId 正常: " + tweetId);
    }
}
