package com.autotweet;

import org.openqa.selenium.*;
import org.openqa.selenium.support.ui.ExpectedConditions;
import org.openqa.selenium.support.ui.WebDriverWait;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * https://x-shadowban-checker.fia-s.com/ を Selenium で操作してシャドウBAN検知
 *
 * フロー:
 *  1. 既存ウィンドウハンドルを記録 → 新しいタブを開く → 差分で新タブを特定
 *  2. ユーザー名を入力してチェックボタンを押す
 *  3. 結果テキストを読み取る
 *  4. タブを閉じて元のウィンドウへ戻る
 */
public class ExternalShadowBanChecker {

    private static final String CHECKER_URL = "https://x-shadowban-checker.fia-s.com/";
    private static final int LOAD_TIMEOUT_SEC  = 30;
    private static final int RESULT_TIMEOUT_SEC = 60;

    private final WebDriver driver;

    public ExternalShadowBanChecker(WebDriver driver) {
        this.driver = driver;
    }

    // ---- 結果 ----

    public record Result(boolean banned, boolean suggestionBan, String detail, boolean error) {
        public static Result ok(String detail) {
            return new Result(false, false, detail, false);
        }
        public static Result banned(boolean suggestionOnly, String detail) {
            return new Result(!suggestionOnly, suggestionOnly, detail, false);
        }
        public static Result error(String msg) {
            return new Result(false, false, msg, true);
        }

        public String formatNotification(String username) {
            if (error) return "❌ シャドウBANチェックエラー: " + detail;
            if (banned) return "🚫 @" + username + " シャドウBAN検知（検索除外）\n" + detail
                    + "\n\n[🔄 切替] /switch\n[🔑 再ログイン] /relogin\n[⏸ 停止] /cancel_all";
            if (suggestionBan) return "⚠️ @" + username + " サジェストBANの可能性あり\n" + detail;
            return "✅ @" + username + " シャドウBANなし\n" + detail;
        }
    }

    // ---- チェック ----

    /**
     * @param username @ なしのユーザー名
     */
    public Result check(String username) {
        String originalWindow = driver.getWindowHandle();
        Set<String> existingHandles = driver.getWindowHandles();
        String newWindow = null;

        try {
            // 既存ハンドル全件を記録してから新タブを開く
            ((JavascriptExecutor) driver).executeScript("window.open('about:blank', '_blank');");

            // 新しく追加されたハンドルだけを取得（最大5秒待機）
            newWindow = waitForNewWindow(existingHandles, 5);
            if (newWindow == null) {
                return Result.error("新しいタブを開けませんでした");
            }

            driver.switchTo().window(newWindow);
            driver.get(CHECKER_URL);

            WebDriverWait wait = new WebDriverWait(driver, Duration.ofSeconds(LOAD_TIMEOUT_SEC));

            // React がレンダリングするまで input が現れるのを待つ
            // type属性なしのinputも考慮してフォールバック
            WebElement input = findInput(wait);
            if (input == null) {
                return Result.error("入力欄が見つかりません（サイト構成変更の可能性）");
            }

            input.clear();
            input.sendKeys(username);

            // チェックボタンをクリック
            WebElement checkBtn = findCheckButton(wait);
            if (checkBtn == null) {
                return Result.error("チェックボタンが見つかりません");
            }
            checkBtn.click();

            // ローディング完了を待つ
            waitForLoading(wait);

            // 結果を取得
            return parseResult();

        } catch (Exception e) {
            String msg = e.getMessage() != null ? e.getMessage().split("\n")[0] : "不明なエラー";
            return Result.error(msg);
        } finally {
            // 必ずタブを閉じて元のウィンドウへ戻る
            try {
                if (newWindow != null && driver.getWindowHandles().contains(newWindow)) {
                    driver.close();
                }
            } catch (Exception ignored) {}
            try {
                driver.switchTo().window(originalWindow);
            } catch (Exception ignored) {}
        }
    }

    // ---- 内部ヘルパー ----

    /** 既存ハンドルセットに存在しない新しいウィンドウが現れるまで最大 timeoutSec 秒待つ */
    private String waitForNewWindow(Set<String> before, int timeoutSec) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutSec * 1000L;
        while (System.currentTimeMillis() < deadline) {
            for (String handle : driver.getWindowHandles()) {
                if (!before.contains(handle)) return handle;
            }
            Thread.sleep(300);
        }
        return null;
    }

    /** input 要素を複数セレクターで探す */
    private WebElement findInput(WebDriverWait wait) {
        // 優先順: type=text → type省略の input → placeholder属性あり
        String[] selectors = {
            "input[type='text']",
            "input:not([type='hidden']):not([type='submit']):not([type='button'])",
            "input"
        };
        for (String sel : selectors) {
            try {
                return wait.until(ExpectedConditions.presenceOfElementLocated(By.cssSelector(sel)));
            } catch (Exception ignored) {}
        }
        return null;
    }

    /** チェックボタンを複数戦略で探す */
    private WebElement findCheckButton(WebDriverWait wait) {
        String[] xpaths = {
            "//button[contains(., 'Check')]",
            "//button[contains(., 'チェック')]",
            "//button[@type='submit']",
            "//button"
        };
        for (String xp : xpaths) {
            try {
                return wait.until(ExpectedConditions.elementToBeClickable(By.xpath(xp)));
            } catch (Exception ignored) {}
        }
        return null;
    }

    /** 「チェック中」スピナーが消えるまで待つ */
    private void waitForLoading(WebDriverWait wait) throws InterruptedException {
        try {
            // ローディング表示が現れるのを短時間待つ
            new WebDriverWait(driver, Duration.ofSeconds(5)).until(
                    ExpectedConditions.presenceOfElementLocated(
                            By.xpath("//*[contains(text(), 'チェック中')]")));
        } catch (Exception ignored) {}

        try {
            wait.until(ExpectedConditions.invisibilityOfElementLocated(
                    By.xpath("//*[contains(text(), 'チェック中')]")));
        } catch (Exception ignored) {}

        try {
            wait.until(ExpectedConditions.invisibilityOfElementLocated(
                    By.cssSelector(".animate-spin")));
        } catch (Exception ignored) {}

        Thread.sleep(1500);
    }

    /** ページテキストを解析して結果を返す */
    private Result parseResult() {
        try {
            String pageText = driver.findElement(By.tagName("body")).getText();
            System.out.println("[ShadowBanChecker] ページテキスト(先頭500): " + pageText.substring(0, Math.min(500, pageText.length())));

            List<String> details = new ArrayList<>();
            boolean banned = false;
            boolean suggestionBan = false;

            // 検索除外（シャドウBAN本体）
            if ((pageText.contains("検索除外") || pageText.contains("Search Ban"))
                    && !pageText.contains("検索除外はありませんでした")) {
                banned = true;
                details.add("検索除外あり");
            }

            // サジェストBAN
            if (pageText.contains("Search Suggestion Ban") || pageText.contains("search-suggestion")) {
                suggestionBan = true;
                details.add("サジェストBAN");
            }

            // 正常
            if (pageText.contains("検索OK") || pageText.contains("検索除外はありませんでした")) {
                details.add("検索OK");
            }

            if (pageText.contains("エラー") && details.isEmpty()) {
                return Result.error("チェックサイトでエラーが発生しました");
            }

            if (details.isEmpty()) {
                details.add("結果解析中（再チェック推奨）");
            }

            String detail = String.join(" / ", details);
            if (banned)        return Result.banned(false, detail);
            if (suggestionBan) return Result.banned(true,  detail);
            return Result.ok(detail);

        } catch (Exception e) {
            return Result.error("結果解析エラー: " + e.getMessage());
        }
    }
}
