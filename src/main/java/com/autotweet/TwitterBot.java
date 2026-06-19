package com.autotweet;

import org.openqa.selenium.*;
import org.openqa.selenium.chrome.ChromeDriver;
import org.openqa.selenium.interactions.Actions;
import org.openqa.selenium.support.ui.ExpectedConditions;
import org.openqa.selenium.support.ui.WebDriverWait;
import org.openqa.selenium.JavascriptExecutor;
import org.openqa.selenium.OutputType;
import org.openqa.selenium.TakesScreenshot;

import java.awt.Toolkit;
import java.awt.datatransfer.StringSelection;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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
    private volatile String username;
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

        // ツイート作成ボタン（JS クリックで overlay による click intercepted を回避）
        WebElement composeBtn = waitClickable("[data-testid='SideNav_NewTweet_Button']");
        humanDelay();
        ((JavascriptExecutor) driver).executeScript("arguments[0].click();", composeBtn);
        log("ツイート作成ボタンをクリック（JSクリック）");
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

    public enum LoginResult { SUCCESS, NEEDS_2FA, NEEDS_SMS, FAILED }

    /** x.com のログインページを開く（手動ログイン用） */
    public void openLoginPage() throws Exception {
        ensureAlive();
        injectAntiDetection();
        driver.get("https://x.com/i/flow/login");
        Thread.sleep(2000);
        dismissCookieConsent();
    }

    /** ホーム画面にいるかどうか（手動ログイン完了検知用） */
    public boolean isLoggedIn() {
        try {
            String url = driver.getCurrentUrl();
            return url != null && url.contains("/home");
        } catch (Exception e) {
            return false;
        }
    }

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
     * auth_token と ct0 クッキーを直接注入してログインする。
     * Seleniumによるフォームログインを使わずセッションを確立する。
     * @return SUCCESS / FAILED
     */
    public LoginResult loginWithToken(String username, String authToken, String ct0) throws Exception {
        ensureAlive();
        log("トークンログイン開始: @" + username);
        injectAntiDetection();
        driver.get("https://x.com");
        Thread.sleep(1500);
        driver.manage().deleteAllCookies();

        driver.manage().addCookie(new Cookie.Builder("auth_token", authToken)
                .domain(".x.com").path("/").isSecure(true).isHttpOnly(true).build());
        driver.manage().addCookie(new Cookie.Builder("ct0", ct0)
                .domain(".x.com").path("/").isSecure(true).build());

        driver.navigate().to("https://x.com/home");
        Thread.sleep(3000);

        String url = driver.getCurrentUrl();
        if (url != null && url.contains("/home")) {
            log("トークンログイン成功: @" + username);
            return LoginResult.SUCCESS;
        }
        log("トークンログイン失敗 — URL: " + url);
        return LoginResult.FAILED;
    }

    /**
     * x.com/home へナビゲートしてセッションが有効かどうかを確認する。
     * ハートビートから seleniumExecutor 上で呼ばれる。
     */
    public boolean checkSessionValid() throws Exception {
        driver.get("https://x.com/home");
        Thread.sleep(2000);
        String url = driver.getCurrentUrl();
        return url != null && url.contains("/home");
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
     * X.comへのログインを自動実行する（ボット検知回避 + SMS/2FA対応）
     * @return SUCCESS / NEEDS_2FA / NEEDS_SMS / FAILED
     */
    public LoginResult loginAccount(String twitterUsername, String password) throws Exception {
        ensureAlive();
        log("ログイン開始: @" + twitterUsername);

        // CDP で navigator.webdriver を隠蔽（ページ遷移前に設定）
        injectAntiDetection();

        driver.get("https://x.com/i/flow/login");
        Thread.sleep(3000);

        // Cookie同意ダイアログを閉じる
        dismissCookieConsent();

        // ユーザー名入力フィールドを複数セレクタでフォールバック検索
        WebElement usernameInput = findUsernameInput();
        if (usernameInput == null) {
            log("ユーザー名フィールド未検出 (URL=" + driver.getCurrentUrl() + ")");
            return LoginResult.FAILED;
        }
        usernameInput.clear();
        usernameInput.sendKeys(twitterUsername);
        humanDelay();

        // 「次へ」ボタン
        try {
            WebElement nextBtn = wait.until(ExpectedConditions.elementToBeClickable(
                    By.xpath("//*[@role='button'][.//span[text()='次へ' or text()='Next']]")));
            nextBtn.click();
        } catch (Exception e) {
            log("「次へ」ボタンが見つかりません: " + e.getMessage());
            return LoginResult.FAILED;
        }
        Thread.sleep(2500);

        // 途中で「通常とは異なるログイン」チャレンジが入る場合がある（メール/電話番号確認）
        LoginResult challenge = checkForChallenge(twitterUsername);
        if (challenge != null) return challenge;

        // パスワード入力
        WebElement passwordInput = null;
        try {
            passwordInput = wait.until(ExpectedConditions.elementToBeClickable(
                    By.cssSelector("input[type='password']")));
        } catch (Exception e) {
            String curUrl = driver.getCurrentUrl();
            String src = driver.getPageSource();
            log("パスワードフィールドが見つかりません。URL=" + curUrl);
            log("ページ内容(先頭500文字): " + src.replaceAll("<[^>]+>", " ").replaceAll("\\s+", " ").substring(0, Math.min(500, src.length())));
            LoginResult ch = checkForChallenge(twitterUsername);
            return ch != null ? ch : LoginResult.FAILED;
        }
        passwordInput.sendKeys(password);
        humanDelay();

        // 「ログイン」ボタン
        try {
            WebElement loginBtn = wait.until(ExpectedConditions.elementToBeClickable(
                    By.xpath("//*[@role='button'][.//span[text()='ログイン' or text()='Log in']]")));
            loginBtn.click();
        } catch (Exception e) {
            log("ログインボタンが見つかりません: " + e.getMessage());
            return LoginResult.FAILED;
        }
        Thread.sleep(4000);

        return checkLoginOutcome();
    }

    /** ログイン後の URL とページ内容から結果を判定する */
    private LoginResult checkLoginOutcome() throws InterruptedException {
        String url = driver.getCurrentUrl();
        log("現在URL: " + url);

        if (url.contains("/home")) return LoginResult.SUCCESS;

        String src = driver.getPageSource();

        // SMS認証（電話番号確認）
        if (src.contains("phone") && (src.contains("confirmation_code") || src.contains("verify"))
                || url.contains("phone_verification") || url.contains("challenge_type=VerificationCode")) {
            log("SMS認証が要求されました");
            return LoginResult.NEEDS_SMS;
        }

        // TOTP / メール 2FA
        if (src.contains("verification code") || src.contains("認証コード")
                || src.contains("challenge") || url.contains("challenge")) {
            return LoginResult.NEEDS_2FA;
        }

        return LoginResult.FAILED;
    }

    /**
     * 「通常とは異なるログイン」チャレンジ（メール/電話番号入力を求める画面）を検知する。
     * 検知した場合は NEEDS_SMS / NEEDS_2FA を返し、それ以外は null を返す。
     */
    private LoginResult checkForChallenge(String twitterUsername) {
        try {
            String src = driver.getPageSource();
            String url = driver.getCurrentUrl();

            // SMS / 電話番号確認
            boolean isSms = url.contains("phone_verification")
                    || url.contains("challenge_type=VerificationCode")
                    || src.contains("ocfEnterTextTextInput")
                    || src.contains("phone_number")
                    || src.contains("confirmation_code")
                    || (src.contains("phone") && src.contains("verify"))
                    || src.contains("電話番号を入力")
                    || src.contains("Enter your phone");
            if (isSms) {
                log("SMS/電話チャレンジ検知: " + url);
                return LoginResult.NEEDS_SMS;
            }

            // 通常とは異なるログイン / メール確認 / その他チャレンジ
            boolean isChallenge = url.contains("challenge")
                    || url.contains("/account/access")
                    || url.contains("ocf=true")
                    || src.contains("unusual login")
                    || src.contains("通常とは異なるログイン")
                    || src.contains("Confirm your identity")
                    || src.contains("本人確認")
                    || src.contains("Enter your email")
                    || src.contains("メールアドレスを入力")
                    || src.contains("verification code")
                    || src.contains("認証コード");
            if (isChallenge) {
                log("ログインチャレンジ検知(2FA/メール): " + url);
                return LoginResult.NEEDS_2FA;
            }
        } catch (Exception ignored) {}
        return null;
    }

    /**
     * CDP経由でボット検知を回避するスクリプトをページ読み込み前に注入する。
     * navigator.webdriver を undefined にし、Chromium 特有の自動化フラグを隠蔽する。
     */
    private void injectAntiDetection() {
        try {
            String script =
                "Object.defineProperty(navigator, 'webdriver', {get: () => undefined});\n" +
                "window.chrome = { runtime: {} };\n" +
                "Object.defineProperty(navigator, 'plugins', {get: () => [1,2,3,4,5]});\n" +
                "Object.defineProperty(navigator, 'languages', {get: () => ['en-US', 'en']});";
            ((ChromeDriver) driver).executeCdpCommand(
                "Page.addScriptToEvaluateOnNewDocument",
                Map.of("source", script));
            log("Anti-detection スクリプトを注入しました");
        } catch (Exception e) {
            log("Anti-detection 注入失敗（無視）: " + e.getMessage());
        }
    }

    /** 現在のブラウザ画面のスクリーンショットを PNG バイト列で返す */
    public byte[] takeScreenshot() {
        try {
            return ((TakesScreenshot) driver).getScreenshotAs(OutputType.BYTES);
        } catch (Exception e) {
            log("スクリーンショット取得失敗: " + e.getMessage());
            return null;
        }
    }

    /** Cookie同意ダイアログが出ていれば閉じる（出ていなければ何もしない） */
    private void dismissCookieConsent() {
        try {
            WebDriverWait shortWait = new WebDriverWait(driver, Duration.ofSeconds(5));
            // X.com の "Refuse non-essential cookies" / "同意しない" ボタン
            WebElement refuseBtn = shortWait.until(ExpectedConditions.elementToBeClickable(
                    By.xpath("//*[@role='button'][.//span[contains(text(),'Refuse') or contains(text(),'同意しない') or contains(text(),'Decline')]]")));
            refuseBtn.click();
            log("Cookie同意ダイアログを閉じました");
            Thread.sleep(1500);
        } catch (Exception ignored) {
            // ダイアログなし — 正常
        }
    }

    /** ユーザー名入力フィールドを複数セレクタでフォールバック検索する */
    private WebElement findUsernameInput() {
        String[] selectors = {
            "input[autocomplete='username']",
            "input[name='text']",
            "input[type='text']",
        };
        for (String sel : selectors) {
            try {
                WebDriverWait w = new WebDriverWait(driver, Duration.ofSeconds(15));
                WebElement el = w.until(ExpectedConditions.elementToBeClickable(By.cssSelector(sel)));
                log("ユーザー名フィールド検出: " + sel);
                return el;
            } catch (Exception ignored) {}
        }
        return null;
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

    /**
     * SMS認証コードを入力してログインを完了する。
     * submit2FA と同じフォームを使うが、SMS検証フォームにも対応するため
     * 複数セレクタでフォールバックする。
     */
    public LoginResult submitSmsCode(String code) throws Exception {
        String[] inputSelectors = {
            "input[data-testid='ocfEnterTextTextInput']",
            "input[name='verfication_code']",
            "input[name='challenge_response']",
            "input[type='text']",
        };
        WebElement codeInput = null;
        for (String sel : inputSelectors) {
            try {
                codeInput = new WebDriverWait(driver, Duration.ofSeconds(8))
                        .until(ExpectedConditions.elementToBeClickable(By.cssSelector(sel)));
                log("SMS入力フィールド検出: " + sel);
                break;
            } catch (Exception ignored) {}
        }
        if (codeInput == null) {
            log("SMS入力フィールドが見つかりません");
            return LoginResult.FAILED;
        }
        codeInput.clear();
        codeInput.sendKeys(code);
        humanDelay();

        // 送信ボタン（複数パターン）
        String[] btnSelectors = {
            "[data-testid='ocfEnterTextNextButton']",
            "[data-testid='LoginForm_Login_Button']",
        };
        boolean clicked = false;
        for (String sel : btnSelectors) {
            try {
                new WebDriverWait(driver, Duration.ofSeconds(5))
                        .until(ExpectedConditions.elementToBeClickable(By.cssSelector(sel))).click();
                clicked = true;
                break;
            } catch (Exception ignored) {}
        }
        if (!clicked) {
            // XPath fallback
            try {
                wait.until(ExpectedConditions.elementToBeClickable(
                        By.xpath("//*[@role='button'][.//span[text()='次へ' or text()='Next' or text()='Verify']]"))).click();
            } catch (Exception e) {
                log("送信ボタンが見つかりません: " + e.getMessage());
                return LoginResult.FAILED;
            }
        }
        Thread.sleep(4000);
        String url = driver.getCurrentUrl();
        log("SMS認証後URL: " + url);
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

    public WebDriver getDriver()   { return driver; }
    public String    getUsername() { return username; }
    public void      setUsername(String u) { this.username = u; }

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
