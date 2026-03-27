package com.autotweet;

import org.openqa.selenium.*;
import java.util.List;

/**
 * S1: 検索露出チェック (weight=0.35)
 * ログイン済みドライバーで from:{username} の検索結果を確認する
 */
public class SearchChecker implements BanSignalChecker {

    static final String ID     = "S1:検索露出";
    static final double WEIGHT = 0.35;

    @Override public String signalId() { return ID; }
    @Override public double weight()   { return WEIGHT; }

    @Override
    public SignalResult check(BanCheckContext ctx) throws Exception {
        WebDriver driver = ctx.driver;
        String url = "https://x.com/search?q=from%3A" + ctx.username
                + "&src=typed_query&f=live";
        try {
            driver.get(url);
            Thread.sleep(4000);

            String src = driver.getPageSource();

            // ページ自体がエラー状態
            if (src.contains("Something went wrong") || src.contains("Try again")) {
                return SignalResult.error(ID, WEIGHT, "検索ページがエラー状態");
            }

            List<WebElement> tweets = driver.findElements(
                    By.cssSelector("article[data-testid='tweet']"));

            if (tweets.isEmpty()) {
                return SignalResult.triggered(ID, WEIGHT, "検索結果にツイートが表示されない");
            }
            return SignalResult.ok(ID, WEIGHT, "検索結果に " + tweets.size() + " 件表示");

        } catch (TimeoutException e) {
            return SignalResult.timeout(ID, WEIGHT, "検索ページタイムアウト");
        } catch (WebDriverException e) {
            String msg = e.getMessage() != null ? e.getMessage().split("\n")[0] : "unknown";
            return SignalResult.error(ID, WEIGHT, "WebDriverエラー: " + msg);
        }
    }
}
