package com.autotweet;

import org.openqa.selenium.*;
import java.util.List;

/**
 * S4: エラーメッセージ検知 (weight=0.10)
 * 現在表示中のページに BAN 関連キーワードが含まれるか確認する
 */
public class ErrorDetector implements BanSignalChecker {

    static final String ID     = "S4:エラーメッセージ";
    static final double WEIGHT = 0.10;

    private static final List<String> ERROR_KEYWORDS = List.of(
            "Try again later",
            "rate limit",
            "rate_limit_exceeded",
            "Account suspended",
            "Please wait a few minutes before you try again",
            "You are sending too many requests"
    );

    @Override public String signalId() { return ID; }
    @Override public double weight()   { return WEIGHT; }

    @Override
    public SignalResult check(BanCheckContext ctx) throws Exception {
        WebDriver driver = ctx.driver;
        try {
            // ホームページを確認
            String currentUrl = driver.getCurrentUrl();
            if (currentUrl == null || (!currentUrl.contains("x.com") && !currentUrl.contains("twitter.com"))) {
                driver.get("https://x.com/home");
                Thread.sleep(2000);
            }

            String src = driver.getPageSource();
            for (String kw : ERROR_KEYWORDS) {
                if (src.contains(kw)) {
                    return SignalResult.triggered(ID, WEIGHT, "エラーキーワード検知: \"" + kw + "\"");
                }
            }
            return SignalResult.ok(ID, WEIGHT, "エラーメッセージなし");

        } catch (TimeoutException e) {
            return SignalResult.timeout(ID, WEIGHT, "ページタイムアウト");
        } catch (WebDriverException e) {
            String msg = e.getMessage() != null ? e.getMessage().split("\n")[0] : "unknown";
            return SignalResult.error(ID, WEIGHT, "ページ取得エラー: " + msg);
        }
    }
}
