package com.autotweet;

import org.openqa.selenium.*;
import org.openqa.selenium.chrome.ChromeDriver;
import java.util.List;

/**
 * S2: 非ログイン可視性チェック (weight=0.25)
 * Incognito ドライバー（ヘッドレス）でプロフィールページを確認する
 */
public class PublicVisibilityChecker implements BanSignalChecker {

    static final String ID     = "S2:非ログイン可視性";
    static final double WEIGHT = 0.25;

    @Override public String signalId() { return ID; }
    @Override public double weight()   { return WEIGHT; }

    @Override
    public SignalResult check(BanCheckContext ctx) throws Exception {
        ChromeDriver incognito = null;
        try {
            incognito = BrowserManager.createIncognitoDriver();
            incognito.get("https://x.com/" + ctx.username);
            Thread.sleep(4000);

            String src = incognito.getPageSource();

            // 凍結判定
            if (src.contains("Account suspended") || src.contains("アカウントは凍結")) {
                return SignalResult.triggered(ID, WEIGHT, "アカウント凍結を非ログインで確認");
            }
            // 非公開アカウント（正常）
            if (src.contains("These Tweets are protected") || src.contains("非公開")) {
                return SignalResult.ok(ID, WEIGHT, "非公開アカウント（正常）");
            }

            List<WebElement> tweets = incognito.findElements(
                    By.cssSelector("article[data-testid='tweet']"));

            if (tweets.isEmpty()) {
                return SignalResult.triggered(ID, WEIGHT, "非ログイン状態ではツイートが非表示");
            }
            return SignalResult.ok(ID, WEIGHT, "非ログインで " + tweets.size() + " 件表示");

        } catch (TimeoutException e) {
            return SignalResult.timeout(ID, WEIGHT, "タイムアウト（非ログイン確認）");
        } catch (WebDriverException e) {
            String msg = e.getMessage() != null ? e.getMessage().split("\n")[0] : "unknown";
            return SignalResult.error(ID, WEIGHT, "Incognitoドライバーエラー: " + msg);
        } finally {
            if (incognito != null) {
                try { incognito.quit(); } catch (Exception ignored) {}
            }
        }
    }
}
