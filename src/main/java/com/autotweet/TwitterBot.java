package com.autotweet;

import org.openqa.selenium.*;
import org.openqa.selenium.chrome.ChromeDriver;
import org.openqa.selenium.interactions.Actions;
import org.openqa.selenium.support.ui.ExpectedConditions;
import org.openqa.selenium.support.ui.WebDriverWait;
import org.openqa.selenium.JavascriptExecutor;

import java.awt.Toolkit;
import java.awt.datatransfer.StringSelection;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.Set;

/**
 * X.com のツイート投稿・削除を自動化する
 */
public class TwitterBot {

    private static final String X_HOME = "https://x.com/home";

    private WebDriver driver;           // reconnect で差し替えるため非final
    private WebDriverWait wait;
    private WebDriverWait waitShort;    // 5秒の短いタイムアウト
    private final String username;
    private final String profilePath;   // Chrome 再起動用
    private final Random random = new Random();

    public TwitterBot(ChromeDriver driver, String username, String profilePath) {
        this.driver      = driver;
        this.username    = username;
        this.profilePath = profilePath;
        this.wait      = new WebDriverWait(driver, Duration.ofSeconds(20));
        this.waitShort = new WebDriverWait(driver, Duration.ofSeconds(5));
    }

    // ===================== Chrome 生存確認・再起動 =====================

    /** WebDriver が応答するか確認する */
    public synchronized boolean isAlive() {
        try {
            driver.getTitle();
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Chrome が死んでいれば再起動する。postTweet / deleteTweet の先頭で必ず呼ぶ。
     * これにより Bot のアイドル中に Chrome が死んでも自動復旧できる。
     */
    public synchronized void ensureAlive() throws Exception {
        if (!isAlive()) {
            log("Chrome 停止を検知 — 操作前に自動再起動します...");
            reconnect();
            Thread.sleep(3000);
        }
    }

    /**
     * Chrome プロセスを再起動して WebDriver を差し替える
     * seleniumExecutor スレッドから呼ぶこと
     */
    public synchronized void reconnect() throws Exception {
        log("Chrome 停止を検知 — 再起動します...");
        try { driver.quit(); } catch (Exception ignored) {}
        Thread.sleep(2000);
        ChromeDriver newDriver = BrowserManager.createDriver(profilePath);
        this.driver    = newDriver;
        this.wait      = new WebDriverWait(newDriver, Duration.ofSeconds(20));
        this.waitShort = new WebDriverWait(newDriver, Duration.ofSeconds(5));
        log("Chrome 再起動完了");
    }

    // ===================== PUBLIC API =====================

    /**
     * ツイートを投稿し、投稿されたツイートのURLを返す
     */
    public String postTweet(String text) throws Exception {
        ensureAlive();
        log("ホームに移動...");
        driver.get(X_HOME);
        log("ページタイトル: " + driver.getTitle());
        log("現在URL: " + driver.getCurrentUrl());

        // 未ログインチェック
        String currentUrl = driver.getCurrentUrl();
        if (currentUrl.contains("/login") || currentUrl.contains("/i/flow")) {
            throw new IllegalStateException(
                "X.com にログインされていません。\nURL: " + currentUrl);
        }

        // ツイート作成ボタン（サイドバー）
        WebElement composeBtn = waitClickable("[data-testid='SideNav_NewTweet_Button']");
        humanDelay();
        composeBtn.click();
        log("ツイート作成ボタンをクリック");
        screenshot("01_after_compose_click");

        // テキストエリアが出るまで待機
        WebElement textarea = wait.until(ExpectedConditions.elementToBeClickable(
                By.cssSelector("[data-testid='tweetTextarea_0']")));
        humanDelay();
        screenshot("02_textarea_visible");

        // テキスト入力: 改行を保持するため1行ずつ貼り付け、改行部分は Shift+Enter で挿入
        // JS クリックでオーバーレイによる click intercepted を回避
        ((JavascriptExecutor) driver).executeScript("arguments[0].scrollIntoView(true);", textarea);
        Thread.sleep(300);
        ((JavascriptExecutor) driver).executeScript("arguments[0].click();", textarea);
        humanDelay();
        String[] lines = text.split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (!line.isEmpty()) {
                setClipboard(line);
                new Actions(driver).keyDown(Keys.CONTROL).sendKeys("v").keyUp(Keys.CONTROL).perform();
                Thread.sleep(200);
            }
            if (i < lines.length - 1) {
                // X.com の改行: Shift+Enter
                new Actions(driver).keyDown(Keys.SHIFT).sendKeys(Keys.ENTER).keyUp(Keys.SHIFT).perform();
                Thread.sleep(200);
            }
        }
        log("テキスト入力（" + lines.length + "行）: "
                + text.substring(0, Math.min(text.length(), 60)).replace("\n", "↵"));
        humanDelay();
        screenshot("03_after_text_input");

        // 送信ボタンを探す（tweetButton → tweetButtonInline の順）
        WebElement submitBtn = findSubmitButton();
        log("送信ボタン発見: " + submitBtn.getAttribute("data-testid"));
        submitBtn.click();
        log("ツイート送信完了");
        humanDelay();
        screenshot("04_after_submit");

        // プロファイルページでURL取得。Chrome が死んでいたら再起動して再試行
        try {
            return fetchLatestTweetUrl();
        } catch (Exception e) {
            if (!isAlive()) {
                log("Chrome がURL取得中に停止 — 再起動して再試行します...");
                reconnect();
                Thread.sleep(3000);
                return fetchLatestTweetUrl();
            }
            throw e;
        }
    }

    /**
     * 指定URLのツイートを削除する
     */
    public void deleteTweet(String tweetUrl) throws Exception {
        ensureAlive();
        log("ツイートページへ移動: " + tweetUrl);
        driver.get(tweetUrl);

        WebElement caret = wait.until(ExpectedConditions.elementToBeClickable(
                By.xpath("(//article[@data-testid='tweet'])[1]//*[@data-testid='caret']")));
        humanDelay();
        caret.click();
        log("オプションメニューを開く");

        WebElement deleteItem = wait.until(ExpectedConditions.elementToBeClickable(
                By.xpath("//*[@role='menuitem'][.//*[contains(text(),'Delete') or contains(text(),'削除')]]")));
        humanDelay();
        deleteItem.click();
        log("削除を選択");

        WebElement confirmBtn = waitClickable("[data-testid='confirmationSheetConfirm']");
        humanDelay();
        confirmBtn.click();
        log("削除を確認");

        humanDelay();
        log("削除完了");
    }

    /**
     * シャドウBAN検知
     * ① アカウント凍結確認（account suspended ヘッダー）
     * ② 検索結果に自アカウントのツイートが出るか確認（リトライあり）
     */
    public ShadowBanResult checkShadowBan() throws InterruptedException {
        log("シャドウBAN チェック開始...");

        // ① 凍結チェック — プロファイルページの h2 テキストで判定
        driver.get("https://x.com/" + username);
        Thread.sleep(3000);
        String profileSrc = driver.getPageSource();
        // "Account suspended" はページ上部の h2 に出る
        boolean suspended = profileSrc.contains("Account suspended")
                || profileSrc.contains("アカウントは凍結されています");
        log("[BANチェック①] suspended=" + suspended
                + "  (URL=" + driver.getCurrentUrl() + ")");
        if (suspended) {
            log("シャドウBAN: アカウント凍結検知");
            return new ShadowBanResult(true, false);
        }

        // ② 検索結果チェック（最大2回リトライ、インデックス遅延を考慮）
        String searchUrl = "https://x.com/search?q=from%3A" + username + "&src=typed_query&f=live";
        boolean searchVisible = false;
        for (int attempt = 1; attempt <= 2; attempt++) {
            driver.get(searchUrl);
            Thread.sleep(5000);
            int tweetCount = driver.findElements(
                    By.cssSelector("article[data-testid='tweet']")).size();
            searchVisible = tweetCount > 0;
            log("[BANチェック②] attempt=" + attempt
                    + " tweetCount=" + tweetCount
                    + " searchVisible=" + searchVisible
                    + " (URL=" + driver.getCurrentUrl() + ")");
            if (searchVisible) break;
            if (attempt < 2) {
                log("[BANチェック②] ツイートが見つからず — 5秒後リトライ");
                Thread.sleep(5000);
            }
        }

        // ③ プロファイルページにツイートが1件以上あるか確認（検索不可の場合のフォールバック）
        if (!searchVisible) {
            driver.get("https://x.com/" + username);
            Thread.sleep(3000);
            int profileTweets = driver.findElements(
                    By.cssSelector("article[data-testid='tweet']")).size();
            log("[BANチェック③] profileTweets=" + profileTweets);
            // プロファイルには表示されているなら検索インデックス遅延の可能性が高い
            if (profileTweets > 0) {
                log("[BANチェック③] プロファイルには表示あり → 検索インデックス遅延の可能性、BANとは判定しない");
                searchVisible = true; // 誤検知回避
            }
        }

        log("シャドウBAN チェック完了 — suspended=" + suspended + " searchVisible=" + searchVisible);
        return new ShadowBanResult(false, searchVisible);
    }

    // ===================== Cookie 管理 =====================

    public enum LoginResult { SUCCESS, NEEDS_2FA, FAILED }

    /**
     * 現在のブラウザセッションのCookieをJSON文字列として取得する
     */
    public String getCookiesJson() {
        driver.get("https://x.com");
        Set<Cookie> cookies = driver.manage().getCookies();
        StringBuilder sb = new StringBuilder("[");
        boolean first = true;
        for (Cookie c : cookies) {
            if (!first) sb.append(",");
            first = false;
            sb.append("{\"name\":\"").append(escapeJson(c.getName())).append("\"")
              .append(",\"value\":\"").append(escapeJson(c.getValue())).append("\"")
              .append(",\"domain\":\"").append(escapeJson(c.getDomain() != null ? c.getDomain() : ".x.com")).append("\"")
              .append(",\"path\":\"").append(escapeJson(c.getPath() != null ? c.getPath() : "/")).append("\"")
              .append(",\"secure\":").append(c.isSecure())
              .append(",\"httpOnly\":").append(c.isHttpOnly())
              .append("}");
        }
        sb.append("]");
        log("Cookie取得: " + cookies.size() + " 件");
        return sb.toString();
    }

    /**
     * JSON文字列からCookieを復元し、ブラウザに適用する
     * 切り替え後にhttps://x.com/homeへ遷移してセッションを確立する
     */
    public void applyCookies(String cookiesJson) throws Exception {
        log("Cookie適用開始...");
        driver.get("https://x.com");
        Thread.sleep(2000);
        driver.manage().deleteAllCookies();
        List<Cookie> cookies = parseCookiesJson(cookiesJson);
        for (Cookie c : cookies) {
            try {
                driver.manage().addCookie(c);
            } catch (Exception e) {
                log("Cookie追加スキップ: " + c.getName() + " - " + e.getMessage());
            }
        }
        driver.navigate().refresh();
        Thread.sleep(2000);
        log("Cookie適用完了: " + cookies.size() + " 件");
    }

    /**
     * X.comへのログインを自動実行する
     * @return ログイン結果（SUCCESS / NEEDS_2FA / FAILED）
     */
    public LoginResult loginAccount(String twitterUsername, String password) throws Exception {
        ensureAlive();
        log("ログイン開始: @" + twitterUsername);
        driver.get("https://x.com/i/flow/login");
        Thread.sleep(3000);

        // ユーザー名入力
        WebElement usernameInput = wait.until(ExpectedConditions.elementToBeClickable(
                By.cssSelector("input[autocomplete='username']")));
        usernameInput.clear();
        usernameInput.sendKeys(twitterUsername);
        humanDelay();

        // 「次へ」ボタン
        WebElement nextBtn = wait.until(ExpectedConditions.elementToBeClickable(
                By.xpath("//*[@role='button'][.//span[text()='次へ' or text()='Next']]")));
        nextBtn.click();
        Thread.sleep(2500);

        // パスワード入力
        WebElement passwordInput = wait.until(ExpectedConditions.elementToBeClickable(
                By.cssSelector("input[type='password']")));
        passwordInput.sendKeys(password);
        humanDelay();

        // 「ログイン」ボタン
        WebElement loginBtn = wait.until(ExpectedConditions.elementToBeClickable(
                By.xpath("//*[@role='button'][.//span[text()='ログイン' or text()='Log in']]")));
        loginBtn.click();
        Thread.sleep(4000);

        String url = driver.getCurrentUrl();
        log("ログイン後URL: " + url);

        if (url.contains("/home")) return LoginResult.SUCCESS;

        String src = driver.getPageSource();
        if (src.contains("verification code") || src.contains("認証コード")
                || src.contains("challenge") || url.contains("challenge")) {
            return LoginResult.NEEDS_2FA;
        }
        return LoginResult.FAILED;
    }

    /**
     * 2FA（認証コード）を入力してログインを完了する
     */
    public LoginResult submit2FA(String code) throws Exception {
        WebElement codeInput = wait.until(ExpectedConditions.elementToBeClickable(
                By.cssSelector("input[data-testid='ocfEnterTextTextInput']")));
        codeInput.clear();
        codeInput.sendKeys(code);
        humanDelay();

        WebElement nextBtn = wait.until(ExpectedConditions.elementToBeClickable(
                By.cssSelector("[data-testid='ocfEnterTextNextButton']")));
        nextBtn.click();
        Thread.sleep(3000);

        String url = driver.getCurrentUrl();
        log("2FA後URL: " + url);
        return url.contains("/home") ? LoginResult.SUCCESS : LoginResult.FAILED;
    }

    // ===================== Cookie JSON パーサ =====================

    private List<Cookie> parseCookiesJson(String json) {
        List<Cookie> result = new ArrayList<>();
        int pos = 0;
        while (true) {
            int objStart = json.indexOf('{', pos);
            if (objStart < 0) break;
            int objEnd = json.indexOf('}', objStart);
            if (objEnd < 0) break;
            String obj = json.substring(objStart + 1, objEnd);

            String name     = extractJsonString(obj, "name");
            String value    = extractJsonString(obj, "value");
            String domain   = extractJsonString(obj, "domain");
            String path     = extractJsonString(obj, "path");

            if (name != null && value != null) {
                Cookie.Builder builder = new Cookie.Builder(name, value);
                if (domain != null && !domain.isEmpty()) builder.domain(domain);
                if (path   != null && !path.isEmpty())   builder.path(path);
                result.add(builder.build());
            }
            pos = objEnd + 1;
        }
        return result;
    }

    private String extractJsonString(String obj, String key) {
        String search = "\"" + key + "\":\"";
        int start = obj.indexOf(search);
        if (start < 0) return null;
        start += search.length();
        int end = obj.indexOf('"', start);
        if (end < 0) return null;
        return obj.substring(start, end).replace("\\\"", "\"").replace("\\\\", "\\");
    }

    private String escapeJson(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t");
    }

    public void close() {
        if (driver != null) {
            driver.quit();
        }
    }

    public WebDriver getDriver()  { return driver; }
    public String    getUsername() { return username; }

    // ===================== 内部レコード =====================

    public record ShadowBanResult(boolean suspended, boolean searchVisible) {
        public boolean hasBan() {
            return suspended || !searchVisible;
        }
        public String summary() {
            if (suspended) return "アカウントが凍結されています！";
            if (!searchVisible) return "シャドウBANの可能性あり（検索結果に未表示）";
            return "正常（シャドウBANなし）";
        }
    }

    // ===================== PRIVATE =====================

    /**
     * 送信ボタンを探す（tweetButton と tweetButtonInline の両方に対応）
     */
    private WebElement findSubmitButton() {
        // まず data-testid に "tweetButton" を含むボタンをすべて探す
        try {
            return wait.until(ExpectedConditions.elementToBeClickable(
                    By.xpath("//*[contains(@data-testid,'tweetButton') and not(@disabled)]")));
        } catch (TimeoutException e) {
            log("警告: 送信ボタンが無効 or 未発見。ボタンの状態を確認します...");
            // disabled でも見つけてクリック（テキスト未入力の場合のデバッグ用）
            return wait.until(ExpectedConditions.presenceOfElementLocated(
                    By.xpath("//*[contains(@data-testid,'tweetButton')]")));
        }
    }

    /**
     * プロファイルページを開いて最初のツイートのパーマリンクURLを返す
     */
    private String fetchLatestTweetUrl() throws InterruptedException {
        log("プロファイルページへ移動 (@" + username + ")");
        driver.get("https://x.com/" + username);

        WebElement timeLink = wait.until(ExpectedConditions.presenceOfElementLocated(
                By.xpath("(//article[@data-testid='tweet'])[1]//time/parent::a")));

        String href = timeLink.getAttribute("href");
        if (href != null && !href.startsWith("http")) {
            href = "https://x.com" + href;
        }
        return href;
    }

    /** CSS セレクターでクリック可能になるまで待機 */
    private WebElement waitClickable(String css) {
        return wait.until(ExpectedConditions.elementToBeClickable(By.cssSelector(css)));
    }

    /** テキストをクリップボードにセット */
    private void setClipboard(String text) {
        try {
            Toolkit.getDefaultToolkit()
                    .getSystemClipboard()
                    .setContents(new StringSelection(text), null);
        } catch (Exception e) {
            log("クリップボード設定エラー: " + e.getMessage());
        }
    }

    /** スクリーンショットを target/screenshots/ に保存 */
    private void screenshot(String name) {
        try {
            File src = ((TakesScreenshot) driver).getScreenshotAs(OutputType.FILE);
            File dest = new File("target/screenshots/" + name + ".png");
            dest.getParentFile().mkdirs();
            Files.copy(src.toPath(), dest.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            log("スクリーンショット保存: " + dest.getPath());
        } catch (IOException e) {
            log("スクリーンショット失敗: " + e.getMessage());
        }
    }

    /** 人間らしい操作間隔（0.8〜2.3秒）*/
    private void humanDelay() throws InterruptedException {
        long ms = 800 + (long) (random.nextDouble() * 1500);
        Thread.sleep(ms);
    }

    private void log(String msg) {
        System.out.println("[TwitterBot] " + msg);
    }
}
