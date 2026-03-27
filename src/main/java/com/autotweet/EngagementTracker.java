package com.autotweet;

import org.openqa.selenium.*;
import java.util.List;

/**
 * S5: エンゲージメント異常チェック (weight=0.15)
 * 最新ツイートのページを開き、表示状態・ビュー数を確認する
 */
public class EngagementTracker implements BanSignalChecker {

    static final String ID     = "S5:エンゲージメント";
    static final double WEIGHT = 0.15;

    @Override public String signalId() { return ID; }
    @Override public double weight()   { return WEIGHT; }

    @Override
    public SignalResult check(BanCheckContext ctx) throws Exception {
        if (ctx.lastTweetUrl == null) {
            return SignalResult.ok(ID, WEIGHT, "最新ツイートURLなし（スキップ）");
        }

        WebDriver driver = ctx.driver;
        try {
            driver.get(ctx.lastTweetUrl);
            Thread.sleep(4000);

            String src = driver.getPageSource();
            String currentUrl = driver.getCurrentUrl();

            // ツイートが非表示 / 削除済み
            if (src.contains("This Tweet is unavailable")
                    || src.contains("このツイートは非表示")
                    || src.contains("Tweet unavailable")) {
                return SignalResult.triggered(ID, WEIGHT, "ツイートが非表示または削除済み");
            }

            // ビュー数要素を探す
            List<WebElement> viewEls = driver.findElements(
                    By.cssSelector("[data-testid='app-text-transition-container']"));
            if (viewEls.isEmpty()) {
                // フォールバック: aria-label に "view" を含む要素
                viewEls = driver.findElements(By.xpath("//*[contains(@aria-label,'view')]"));
            }

            if (viewEls.isEmpty()) {
                // DOM 変更の可能性 — スコアに加算せず ERROR として返す
                return SignalResult.error(ID, WEIGHT, "ビュー数要素が見つからない（DOM変更の可能性）");
            }

            // ビュー数 0 チェック
            for (WebElement el : viewEls) {
                String text = el.getText().replaceAll("[^0-9]", "");
                if (!text.isEmpty() && Long.parseLong(text) == 0) {
                    return SignalResult.triggered(ID, WEIGHT, "ビュー数が 0（インプレッション異常）");
                }
            }

            return SignalResult.ok(ID, WEIGHT, "エンゲージメント正常");

        } catch (TimeoutException e) {
            return SignalResult.timeout(ID, WEIGHT, "ツイートページタイムアウト");
        } catch (NoSuchElementException e) {
            return SignalResult.error(ID, WEIGHT, "DOM要素が見つからない: " + e.getMessage().split("\n")[0]);
        } catch (WebDriverException e) {
            String msg = e.getMessage() != null ? e.getMessage().split("\n")[0] : "unknown";
            return SignalResult.error(ID, WEIGHT, "WebDriverエラー: " + msg);
        }
    }
}
