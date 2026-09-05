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
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * X.com のツイート投稿・削除を自動化する
 */
public class TwitterBot {

    private static final String X_HOME = "https://x.com/home";
    private static final String DIALOG_XPATH = "//*[@role='dialog']";
    private static final String LESS_RELEVANT_ADS_BUTTON_XPATH =
            "//*[@role='dialog']//button[normalize-space(.)='Keep less relevant ads' "
                    + "or .//*[normalize-space()='Keep less relevant ads']]";
    private static final String DIALOG_CLOSE_BUTTON_XPATH =
            "//*[@role='dialog']//*[self::button or @role='button']"
                    + "[@aria-label='Close' or @aria-label='閉じる' "
                    + "or contains(@data-testid,'close')]";
    private static final String INPUT_VALIDATION_ABORT_MESSAGE =
            "入力内容の検証に失敗したため投稿を中止しました";
    private static final int IMPRESSION_WAIT_SECONDS = 10;
    private static final Pattern IMPRESSION_NUMBER_PATTERN =
            Pattern.compile("([0-9][0-9,]*(?:\\.[0-9]+)?)\\s*([KkMmBb万億]?)");
    private static final int POST_SUCCESS_WAIT_SECONDS = 25;
    private static final int POST_URL_VERIFY_ATTEMPTS = 5;
    private static final int POST_URL_VERIFY_DELAY_MS = 2000;

    // Natural typing tuning values. Adjust these to change typing behavior.
    private static final int TYPE_DELAY_MIN_MS = 55;
    private static final int TYPE_DELAY_MAX_MS = 150;
    private static final int LINE_BREAK_PAUSE_MIN_MS = 650;
    private static final int LINE_BREAK_PAUSE_MAX_MS = 1100;
    private static final double THINKING_PAUSE_BOUNDARY_PROBABILITY = 0.55;
    private static final int THINKING_PAUSE_FORCE_MIN_CODEPOINTS = 20;
    private static final int THINKING_PAUSE_MAX_PER_POST = 3;
    private static final int THINKING_PAUSE_MIN_MS = 700;
    private static final int THINKING_PAUSE_MAX_MS = 1800;
    private static final String THINKING_PAUSE_BOUNDARY_CHARS = "、。,.!?！？;；:：・";
    private static final double TYPO_FIRST_PROBABILITY = 0.68;
    private static final double TYPO_SECOND_PROBABILITY = 0.30;
    private static final int TYPO_INSERT_MIN_CHARS = 1;
    private static final int TYPO_INSERT_MAX_CHARS = 2;
    private static final int TYPO_BEFORE_BACKSPACE_MIN_MS = 90;
    private static final int TYPO_BEFORE_BACKSPACE_MAX_MS = 220;
    private static final int TYPO_BACKSPACE_DELAY_MIN_MS = 45;
    private static final int TYPO_BACKSPACE_DELAY_MAX_MS = 110;
    private static final String JAPANESE_TYPO_CHARS =
            "あいうえおかきくけこさしすせそたちつてとなにぬねのはひふへほまみむめもやゆよらりるれろわをん";
    private static final String ASCII_FALLBACK_TYPO_CHARS = "asdfghjklqwertyuiopzxcvbnm";
    private static final String DIGIT_TYPO_CHARS = "1234567890";
    private static final String SYMBOL_TYPO_CHARS = "、。！？・ー";
    private static final String[] KEYBOARD_ROWS = {"qwertyuiop", "asdfghjkl", "zxcvbnm"};

    private WebDriver driver;           // reconnect で差し替えるため非final
    private WebDriverWait wait;
    private WebDriverWait waitShort;    // 5秒の短いタイムアウト
    private String username;
    private String profilePath;   // Chrome 再起動用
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

    /**
     * 投稿先アカウントを切り替える。既存 Chrome を閉じ、新しいプロファイルで再起動する。
     * BotHandler の seleniumExecutor 上から呼ばれる想定。
     */
    public synchronized void switchAccount(String newUsername, String newProfilePath) throws Exception {
        String normalizedUsername = newUsername.replaceFirst("^@", "");
        log("[Account] 既存Chromeを終了し、@" + normalizedUsername + " のプロファイルで再起動します");
        try { driver.quit(); } catch (Exception ignored) {}
        Thread.sleep(2000);

        ChromeDriver newDriver = BrowserManager.createDriver(newProfilePath);
        this.driver = newDriver;
        this.username = normalizedUsername;
        this.profilePath = newProfilePath;
        this.wait = new WebDriverWait(newDriver, Duration.ofSeconds(20));
        this.waitShort = new WebDriverWait(newDriver, Duration.ofSeconds(5));
        log("[Account] @" + normalizedUsername + " への切り替え完了");
    }

    // ===================== PUBLIC API =====================

    /**
     * ツイートを投稿し、投稿されたツイートのURLを返す
     */
    public TweetPostResult postTweet(String text) throws Exception {
        TweetTextPreparer.PreparedText preparedText = TweetTextPreparer.prepare(text);
        if (preparedText.truncated()) {
            log("[TextLimit] 本文が長いため末尾を切り詰めます: weight="
                    + preparedText.originalWeight() + " -> " + preparedText.finalWeight()
                    + " limit=" + TweetTextPreparer.WEIGHTED_TEXT_LIMIT
                    + " safeLimit=" + TweetTextPreparer.WEIGHTED_TEXT_SAFE_LIMIT);
            log("[TextLimit] 切り詰め後プレビュー: " + previewForLog(preparedText.content()));
        }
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

        dismissInterruptionPopups("home_loaded");

        String previousLatestTweetUrl = fetchLatestTweetUrlQuietly();
        if (previousLatestTweetUrl != null) {
            log("[PostCheck] 投稿前の最新URL: " + previousLatestTweetUrl);
        } else {
            log("[PostCheck] 投稿前の最新URLは取得できませんでした。本文照合で投稿成否を確認します");
        }
        driver.get(X_HOME);

        ComposeTarget composeTarget = openTweetComposer();
        WebElement textarea = composeTarget.textarea();
        humanDelay();
        screenshot("02_textarea_visible");

        textarea = wait.until(ExpectedConditions.elementToBeClickable(
                By.cssSelector("[data-testid='tweetTextarea_0']")));

        // テキスト入力: 本文全体を1文字ずつ自然入力し、送信前に内容を検証する
        // JS クリックでオーバーレイによる click intercepted を回避
        ((JavascriptExecutor) driver).executeScript("arguments[0].scrollIntoView(true);", textarea);
        Thread.sleep(300);
        ((JavascriptExecutor) driver).executeScript("arguments[0].click();", textarea);
        humanDelay();
        String normalizedText = preparedText.content();
        try {
            typeTextNaturally(normalizedText);
            verifyTweetTextareaText(textarea, normalizedText);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log("[Typing] 入力処理が中断されました: " + e.getMessage());
            throw e;
        } catch (Exception e) {
            log("[Typing] 入力処理エラー: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            throw e;
        }
        log("テキスト自然入力完了: "
                + normalizedText.substring(0, Math.min(normalizedText.length(), 60)).replace("\n", "↵"));
        humanDelay();
        screenshot("03_after_text_input");

        // 送信ボタンを探す（tweetButton → tweetButtonInline の順）
        WebElement submitBtn = findSubmitButton();
        log("送信ボタン発見: " + submitBtn.getAttribute("data-testid"));
        verifySubmitButtonEnabled(submitBtn);
        submitBtn.click();
        log("ツイート送信完了");
        if (composeTarget.waitForClose()) {
            waitForComposeToClose(textarea);
        } else {
            log("[PostCheck] ホーム上部投稿欄のため、compose閉鎖確認をスキップします");
        }
        screenshot("04_after_submit");

        // プロファイルページでURL取得。Chrome が死んでいたら再起動して再試行
        try {
            LatestTweet latest = waitForNewLatestTweet(previousLatestTweetUrl, normalizedText);
            return new TweetPostResult(latest.url(), preparedText.truncated(), normalizedText,
                    preparedText.originalWeight(), preparedText.finalWeight());
        } catch (Exception e) {
            if (!isAlive()) {
                log("Chrome がURL取得中に停止 — 再起動して再試行します...");
                reconnect();
                Thread.sleep(3000);
                LatestTweet latest = waitForNewLatestTweet(previousLatestTweetUrl, normalizedText);
                return new TweetPostResult(latest.url(), preparedText.truncated(), normalizedText,
                        preparedText.originalWeight(), preparedText.finalWeight());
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
     * 投稿詳細ページを開き、表示回数（Views/表示）を取得する。
     * 投稿処理はこの後 X_HOME から始めるため、ここでのページ遷移は投稿本体へ持ち越さない。
     */
    public TweetImpressionResult fetchTweetImpressions(String tweetUrl) throws Exception {
        ensureAlive();
        log("[Impression] 投稿詳細ページへ移動: " + tweetUrl);
        driver.get(tweetUrl);

        WebDriverWait impressionWait = new WebDriverWait(driver, Duration.ofSeconds(IMPRESSION_WAIT_SECONDS));
        WebElement article = impressionWait.until(ExpectedConditions.presenceOfElementLocated(
                By.xpath("(//article[@data-testid='tweet'])[1]")));

        Thread.sleep(1500);
        TweetImpressionResult result = findImpressionInAnalyticsLinks(article);
        if (result != null) {
            log("[Impression] 表示回数取得: " + result.count() + " (" + result.rawText() + ")");
            return result;
        }

        result = findImpressionInAriaLabels(article);
        if (result != null) {
            log("[Impression] 表示回数取得: " + result.count() + " (" + result.rawText() + ")");
            return result;
        }

        String source = driver.getPageSource();
        if (source.contains("This Tweet is unavailable")
                || source.contains("Tweet unavailable")
                || source.contains("このポストは表示できません")
                || source.contains("このツイートは非表示")) {
            throw new IllegalStateException("投稿が非表示または削除済みの可能性があります");
        }
        throw new NoSuchElementException("表示回数要素が見つかりません");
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

    public void close() {
        if (driver != null) {
            driver.quit();
        }
    }

    public synchronized WebDriver getDriver()  { return driver; }
    public synchronized String    getUsername() { return username; }
    public synchronized String    getProfilePath() { return profilePath; }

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

    public record TweetPostResult(String url, boolean textTruncated, String postedText,
                                  int originalTextWeight, int postedTextWeight) {
        public boolean hasTextNotice() {
            return textTruncated;
        }

        public String textNotice() {
            if (textTruncated) {
                return "本文が長かったため末尾を切り詰めて投稿しました"
                        + "（" + originalTextWeight + "→" + postedTextWeight + "）";
            }
            return "";
        }
    }

    public record TweetImpressionResult(long count, String rawText, String source) {}

    private record LatestTweet(String url, String text) {}
    private record ComposeTarget(WebElement textarea, boolean waitForClose) {}

    // ===================== PRIVATE =====================

    private TweetImpressionResult findImpressionInAnalyticsLinks(WebElement article) {
        List<WebElement> links = article.findElements(By.cssSelector("a[href$='/analytics']"));
        for (WebElement link : links) {
            String raw = firstNonBlank(link.getText(), link.getAttribute("aria-label"));
            Long count = parseImpressionCount(raw);
            if (count != null) {
                return new TweetImpressionResult(count, normalizeImpressionRawText(raw), "analytics_link");
            }
        }
        return null;
    }

    private TweetImpressionResult findImpressionInAriaLabels(WebElement article) {
        List<WebElement> ariaEls = article.findElements(By.xpath(
                ".//*[@aria-label and (contains(@aria-label,'views') "
                        + "or contains(@aria-label,'Views') "
                        + "or contains(@aria-label,'表示'))]"));
        for (WebElement el : ariaEls) {
            String raw = el.getAttribute("aria-label");
            Long count = parseImpressionCount(raw);
            if (count != null) {
                return new TweetImpressionResult(count, normalizeImpressionRawText(raw), "aria_label");
            }
        }
        return null;
    }

    private Long parseImpressionCount(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }

        String text = normalizeImpressionRawText(raw);
        Matcher matcher = IMPRESSION_NUMBER_PATTERN.matcher(text);
        while (matcher.find()) {
            try {
                String numericText = matcher.group(1).replace(",", "");
                double value = Double.parseDouble(numericText);
                String suffix = matcher.group(2);
                if (suffix != null && !suffix.isBlank()) {
                    value *= switch (suffix) {
                        case "K", "k" -> 1_000D;
                        case "M", "m" -> 1_000_000D;
                        case "B", "b" -> 1_000_000_000D;
                        case "万" -> 10_000D;
                        case "億" -> 100_000_000D;
                        default -> 1D;
                    };
                }
                return Math.max(0L, Math.round(value));
            } catch (NumberFormatException ignored) {
                // 次の候補を試す
            }
        }
        return null;
    }

    private String normalizeImpressionRawText(String raw) {
        return raw == null ? "" : raw.replace('\u00A0', ' ').replaceAll("\\s+", " ").trim();
    }

    private String firstNonBlank(String first, String second) {
        if (first != null && !first.isBlank()) return first;
        if (second != null && !second.isBlank()) return second;
        return "";
    }

    private boolean hasDisplayedElement(By by) {
        List<WebElement> elements = driver.findElements(by);
        for (WebElement element : elements) {
            try {
                if (element.isDisplayed()) {
                    return true;
                }
            } catch (StaleElementReferenceException ignored) {
                // DOM更新中の stale は次の要素を見る
            }
        }
        return false;
    }

    private void typeTextNaturally(String text) throws InterruptedException {
        int[] codePoints = text.codePoints().toArray();
        Set<Integer> typoPositions = chooseTypoPositions(codePoints);
        Set<Integer> thinkingPausePositions = chooseThinkingPausePositions(codePoints);
        log("[Typing] 自然入力開始: length=" + codePoints.length
                + ", typos=" + typoPositions.size()
                + ", thinkingPauses=" + thinkingPausePositions.size());

        for (int i = 0; i < codePoints.length; i++) {
            int codePoint = codePoints[i];
            if (typoPositions.contains(i)) {
                performTypoCorrection(codePoint);
            }

            typeCodePoint(codePoint);
            pauseAfterCodePoint(codePoint, thinkingPausePositions.contains(i));
        }

        log("[Typing] 自然入力終了: typos=" + typoPositions.size()
                + ", thinkingPauses=" + thinkingPausePositions.size());
    }

    private Set<Integer> chooseThinkingPausePositions(int[] codePoints) {
        List<Integer> candidatePositions = new ArrayList<>();
        for (int i = 0; i < codePoints.length - 1; i++) {
            if (isThinkingPauseBoundary(codePoints[i])) {
                candidatePositions.add(i);
            }
        }

        Set<Integer> positions = new HashSet<>();
        for (Integer position : candidatePositions) {
            if (positions.size() >= THINKING_PAUSE_MAX_PER_POST) {
                break;
            }
            if (random.nextDouble() < THINKING_PAUSE_BOUNDARY_PROBABILITY) {
                positions.add(position);
            }
        }

        if (positions.isEmpty()
                && codePoints.length >= THINKING_PAUSE_FORCE_MIN_CODEPOINTS
                && !candidatePositions.isEmpty()) {
            positions.add(candidatePositions.get(random.nextInt(candidatePositions.size())));
        }

        return positions;
    }

    private boolean isThinkingPauseBoundary(int codePoint) {
        return codePoint == '\n'
                || codePoint == ' '
                || codePoint == '　'
                || THINKING_PAUSE_BOUNDARY_CHARS.indexOf(codePoint) >= 0;
    }

    private Set<Integer> chooseTypoPositions(int[] codePoints) {
        List<Integer> eligiblePositions = new ArrayList<>();
        for (int i = 0; i < codePoints.length; i++) {
            if (isTypoEligible(codePoints[i])) {
                eligiblePositions.add(i);
            }
        }

        Set<Integer> positions = new HashSet<>();
        if (eligiblePositions.isEmpty()) {
            return positions;
        }

        int typoCount = 0;
        if (random.nextDouble() < TYPO_FIRST_PROBABILITY) {
            typoCount = 1;
            if (random.nextDouble() < TYPO_SECOND_PROBABILITY) {
                typoCount = 2;
            }
        }
        typoCount = Math.min(typoCount, eligiblePositions.size());

        while (positions.size() < typoCount) {
            positions.add(eligiblePositions.get(random.nextInt(eligiblePositions.size())));
        }
        return positions;
    }

    private boolean isTypoEligible(int codePoint) {
        return !Character.isWhitespace(codePoint) && !Character.isISOControl(codePoint);
    }

    private void performTypoCorrection(int correctCodePoint) throws InterruptedException {
        String typoText = buildTypoText(correctCodePoint);
        int typoLength = typoText.codePointCount(0, typoText.length());

        new Actions(driver).sendKeys(typoText).perform();
        sleepRandom(TYPO_BEFORE_BACKSPACE_MIN_MS, TYPO_BEFORE_BACKSPACE_MAX_MS);

        for (int i = 0; i < typoLength; i++) {
            new Actions(driver).sendKeys(Keys.BACK_SPACE).perform();
            sleepRandom(TYPO_BACKSPACE_DELAY_MIN_MS, TYPO_BACKSPACE_DELAY_MAX_MS);
        }

        log("[Typing] タイプミスを修正: wrongChars=" + typoLength);
    }

    private String buildTypoText(int correctCodePoint) {
        String pool = typoPoolFor(correctCodePoint);
        String correct = new String(Character.toChars(correctCodePoint));

        for (int attempt = 0; attempt < 5; attempt++) {
            int length = TYPO_INSERT_MIN_CHARS
                    + random.nextInt(TYPO_INSERT_MAX_CHARS - TYPO_INSERT_MIN_CHARS + 1);
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < length; i++) {
                sb.append(pool.charAt(random.nextInt(pool.length())));
            }
            String typo = sb.toString();
            if (!typo.equals(correct)) {
                return typo;
            }
        }

        return pool.length() > 1 ? String.valueOf(pool.charAt(1)) : pool;
    }

    private String typoPoolFor(int codePoint) {
        Character.UnicodeScript script = Character.UnicodeScript.of(codePoint);
        if (script == Character.UnicodeScript.HIRAGANA
                || script == Character.UnicodeScript.KATAKANA
                || script == Character.UnicodeScript.HAN) {
            return JAPANESE_TYPO_CHARS;
        }
        if (codePoint >= '0' && codePoint <= '9') {
            return DIGIT_TYPO_CHARS;
        }
        if ((codePoint >= 'a' && codePoint <= 'z') || (codePoint >= 'A' && codePoint <= 'Z')) {
            return keyboardNeighborPool((char) codePoint);
        }
        return SYMBOL_TYPO_CHARS;
    }

    private String keyboardNeighborPool(char value) {
        char lower = Character.toLowerCase(value);
        for (String row : KEYBOARD_ROWS) {
            int index = row.indexOf(lower);
            if (index >= 0) {
                StringBuilder pool = new StringBuilder();
                if (index > 0) {
                    pool.append(row.charAt(index - 1));
                }
                if (index < row.length() - 1) {
                    pool.append(row.charAt(index + 1));
                }
                return pool.length() > 0 ? pool.toString() : ASCII_FALLBACK_TYPO_CHARS;
            }
        }
        return ASCII_FALLBACK_TYPO_CHARS;
    }

    private void typeCodePoint(int codePoint) {
        if (codePoint == '\n') {
            new Actions(driver).keyDown(Keys.SHIFT).sendKeys(Keys.ENTER).keyUp(Keys.SHIFT).perform();
            return;
        }
        new Actions(driver).sendKeys(new String(Character.toChars(codePoint))).perform();
    }

    private void pauseAfterCodePoint(int codePoint, boolean thinkingPause) throws InterruptedException {
        if (codePoint == '\n') {
            sleepRandom(LINE_BREAK_PAUSE_MIN_MS, LINE_BREAK_PAUSE_MAX_MS);
        } else {
            sleepRandom(TYPE_DELAY_MIN_MS, TYPE_DELAY_MAX_MS);
        }

        if (thinkingPause) {
            log("[Typing] 考える間: after=" + describeBoundary(codePoint));
            sleepRandom(THINKING_PAUSE_MIN_MS, THINKING_PAUSE_MAX_MS);
        }
    }

    private String describeBoundary(int codePoint) {
        if (codePoint == '\n') {
            return "line_break";
        }
        if (codePoint == ' ' || codePoint == '　') {
            return "space";
        }
        return new String(Character.toChars(codePoint));
    }

    private void verifyTweetTextareaText(WebElement textarea, String expected) {
        String actual = readTweetTextareaText(textarea);
        String normalizedExpected = normalizeLineEndings(expected);
        String normalizedActual = normalizeLineEndings(actual);
        if (!normalizedExpected.equals(normalizedActual)) {
            log("[Typing] 入力内容検証失敗: expectedLength="
                    + normalizedExpected.codePointCount(0, normalizedExpected.length())
                    + ", actualLength=" + normalizedActual.codePointCount(0, normalizedActual.length()));
            log("[Typing] 期待値プレビュー: " + previewForLog(normalizedExpected));
            log("[Typing] 実値プレビュー: " + previewForLog(normalizedActual));
            throw new IllegalStateException(INPUT_VALIDATION_ABORT_MESSAGE);
        }
        log("[Typing] 送信前入力検証OK: length="
                + normalizedExpected.codePointCount(0, normalizedExpected.length()));
    }

    private String readTweetTextareaText(WebElement textarea) {
        Object value = ((JavascriptExecutor) driver).executeScript(
                "const el = arguments[0];"
                        + "return el.innerText !== undefined ? el.innerText : (el.textContent || '');",
                textarea);
        return value == null ? "" : value.toString();
    }

    private String normalizeLineEndings(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("\r\n", "\n").replace('\r', '\n');
    }

    private String previewForLog(String value) {
        String preview = normalizeLineEndings(value).replace("\n", "\\n");
        if (preview.length() > 120) {
            return preview.substring(0, 120) + "...";
        }
        return preview;
    }

    private void sleepRandom(int minMs, int maxMs) throws InterruptedException {
        int range = maxMs - minMs + 1;
        Thread.sleep(minMs + random.nextInt(range));
    }

    private ComposeTarget openTweetComposer() throws InterruptedException {
        List<By> composeButtonSelectors = List.of(
                By.cssSelector("[data-testid='SideNav_NewTweet_Button']"),
                By.cssSelector("a[href='/compose/post']")
        );

        for (By selector : composeButtonSelectors) {
            try {
                WebElement composeButton = waitShort.until(ExpectedConditions.elementToBeClickable(selector));
                humanDelay();
                clickPopupElement(composeButton);
                log("[PostStart] 投稿作成ボタンをクリック: " + selector);
                screenshot("01_after_compose_click");
                WebElement textarea = wait.until(ExpectedConditions.elementToBeClickable(
                        By.cssSelector("[data-testid='tweetTextarea_0']")));
                return new ComposeTarget(textarea, true);
            } catch (TimeoutException e) {
                log("[PostStart] 投稿作成ボタンなし: " + selector);
            }
        }

        WebElement inlineTextarea = findVisibleTweetTextarea();
        if (inlineTextarea != null) {
            log("[PostStart] ホーム上部の投稿欄を使用します");
            screenshot("01_inline_composer");
            return new ComposeTarget(inlineTextarea, false);
        }

        screenshot("00_compose_unavailable");
        throw new IllegalStateException("投稿作成UIが見つかりません。@"
                + username
                + " のChromeプロファイルでXにログイン済みか、アカウント制限/ロック画面が出ていないか確認してください。URL: "
                + driver.getCurrentUrl());
    }

    private WebElement findVisibleTweetTextarea() {
        List<WebElement> textareas = driver.findElements(By.cssSelector("[data-testid='tweetTextarea_0']"));
        for (WebElement textarea : textareas) {
            try {
                if (textarea.isDisplayed() && textarea.isEnabled()) {
                    return textarea;
                }
            } catch (StaleElementReferenceException ignored) {
                // DOM更新中の stale は次を見る
            }
        }
        return null;
    }

    /**
     * 送信ボタンを探す（tweetButton と tweetButtonInline の両方に対応）
     */
    private WebElement findSubmitButton() {
        try {
            return wait.until(d -> {
                List<WebElement> buttons = d.findElements(By.xpath("//*[contains(@data-testid,'tweetButton')]"));
                for (WebElement button : buttons) {
                    if (isSubmitButtonEnabled(button)) {
                        return button;
                    }
                }
                return null;
            });
        } catch (TimeoutException e) {
            logSubmitButtonStates();
            throw new IllegalStateException("投稿ボタンが無効です。本文が長すぎる可能性があります");
        }
    }

    private void verifySubmitButtonEnabled(WebElement submitBtn) {
        if (!isSubmitButtonEnabled(submitBtn)) {
            logSubmitButtonStates();
            throw new IllegalStateException("投稿ボタンが無効です。投稿を中止しました");
        }
    }

    private boolean isSubmitButtonEnabled(WebElement button) {
        try {
            return PostSubmitVerifier.isSubmitButtonEnabled(new PostSubmitVerifier.SubmitButtonState(
                    button.isDisplayed(),
                    button.isEnabled(),
                    button.getAttribute("disabled"),
                    button.getAttribute("aria-disabled")));
        } catch (StaleElementReferenceException e) {
            return false;
        }
    }

    private void logSubmitButtonStates() {
        List<WebElement> buttons = driver.findElements(By.xpath("//*[contains(@data-testid,'tweetButton')]"));
        if (buttons.isEmpty()) {
            log("[PostCheck] tweetButton が見つかりません");
            return;
        }
        for (int i = 0; i < buttons.size(); i++) {
            WebElement button = buttons.get(i);
            try {
                log("[PostCheck] tweetButton[" + i + "] data-testid=" + button.getAttribute("data-testid")
                        + " displayed=" + button.isDisplayed()
                        + " enabled=" + button.isEnabled()
                        + " disabled=" + button.getAttribute("disabled")
                        + " aria-disabled=" + button.getAttribute("aria-disabled")
                        + " text=" + button.getText());
            } catch (StaleElementReferenceException e) {
                log("[PostCheck] tweetButton[" + i + "] stale");
            }
        }
    }

    /**
     * X が不定期に出す割り込みポップアップを閉じる。
     * 投稿本体の操作前後に軽く確認し、未表示ならそのまま進む。
     */
    private void dismissInterruptionPopups(String phase) throws InterruptedException {
        try {
            log("[Popup] 割り込みポップアップ確認: " + phase);

            WebElement lessRelevantAdsButton = findVisibleElement(LESS_RELEVANT_ADS_BUTTON_XPATH, 2);
            if (lessRelevantAdsButton != null) {
                log("[Popup] 広告設定ダイアログを検出: Keep less relevant ads を選択します");
                clickPopupElement(lessRelevantAdsButton);
                Thread.sleep(500);
                log("[Popup] 広告設定ダイアログを閉じました");
                return;
            }

            if (!hasVisibleDialog()) {
                log("[Popup] 割り込みポップアップなし: " + phase);
                return;
            }

            log("[Popup] 未知の割り込みポップアップを検出: Escで閉じます");
            new Actions(driver).sendKeys(Keys.ESCAPE).perform();
            Thread.sleep(500);
            if (!hasVisibleDialog()) {
                log("[Popup] 未知の割り込みポップアップをEscで閉じました");
                return;
            }

            WebElement closeButton = findVisibleElement(DIALOG_CLOSE_BUTTON_XPATH, 1);
            if (closeButton != null) {
                log("[Popup] 閉じるボタンを検出、クリックします");
                clickPopupElement(closeButton);
                Thread.sleep(500);
                if (!hasVisibleDialog()) {
                    log("[Popup] 閉じるボタンで割り込みポップアップを閉じました");
                } else {
                    log("[Popup] 閉じるボタンを押しましたが、ダイアログが残っています");
                }
                return;
            }

            log("[Popup] 未知の割り込みポップアップを閉じる手段が見つかりませんでした");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log("[Popup] 処理中断: " + e.getMessage());
            throw e;
        } catch (Exception e) {
            log("[Popup] 処理エラー: " + e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    private WebElement findVisibleElement(String xpath, int timeoutSeconds) {
        try {
            WebDriverWait popupWait = new WebDriverWait(driver, Duration.ofSeconds(timeoutSeconds));
            return popupWait.until(d -> {
                List<WebElement> elements = d.findElements(By.xpath(xpath));
                for (WebElement element : elements) {
                    try {
                        if (element.isDisplayed() && element.isEnabled()) {
                            return element;
                        }
                    } catch (StaleElementReferenceException ignored) {
                        // DOM更新中の一時的な stale は次の要素を見る
                    }
                }
                return null;
            });
        } catch (TimeoutException e) {
            return null;
        }
    }

    private boolean hasVisibleDialog() {
        List<WebElement> dialogs = driver.findElements(By.xpath(DIALOG_XPATH));
        for (WebElement dialog : dialogs) {
            try {
                if (dialog.isDisplayed()) {
                    return true;
                }
            } catch (StaleElementReferenceException ignored) {
                // DOM更新中の一時的な stale は無視して確認を続ける
            }
        }
        return false;
    }

    private void clickPopupElement(WebElement element) throws InterruptedException {
        try {
            ((JavascriptExecutor) driver).executeScript(
                    "arguments[0].scrollIntoView({block:'center', inline:'center'});", element);
            Thread.sleep(200);
            element.click();
        } catch (WebDriverException e) {
            log("[Popup] 通常クリック失敗、JavaScriptクリックを試行: "
                    + e.getClass().getSimpleName() + ": " + e.getMessage());
            ((JavascriptExecutor) driver).executeScript("arguments[0].click();", element);
        }
    }

    /**
     * プロファイルページを開いて最初のツイートのパーマリンクURLを返す
     */
    private String fetchLatestTweetUrl() throws InterruptedException {
        return fetchLatestTweet().url();
    }

    private LatestTweet fetchLatestTweet() throws InterruptedException {
        log("プロファイルページへ移動 (@" + username + ")");
        driver.get("https://x.com/" + username);

        WebElement article = wait.until(ExpectedConditions.presenceOfElementLocated(
                By.xpath("(//article[@data-testid='tweet'])[1]")));
        WebElement timeLink = article.findElement(By.xpath(".//time/parent::a"));

        String href = timeLink.getAttribute("href");
        if (href != null && !href.startsWith("http")) {
            href = "https://x.com" + href;
        }
        return new LatestTweet(href, article.getText());
    }

    private String fetchLatestTweetUrlQuietly() throws InterruptedException {
        try {
            return fetchLatestTweetUrl();
        } catch (Exception e) {
            log("[PostCheck] 投稿前URL取得をスキップ: " + e.getClass().getSimpleName() + ": " + compactMessage(e));
            return null;
        }
    }

    private void waitForComposeToClose(WebElement submittedTextarea) {
        try {
            WebDriverWait submitWait = new WebDriverWait(driver, Duration.ofSeconds(POST_SUCCESS_WAIT_SECONDS));
            submitWait.until(d -> PostSubmitVerifier.isSubmittedComposeClosed(
                    new PostSubmitVerifier.ComposeCloseState(
                            isElementDisplayed(submittedTextarea),
                            hasDisplayedElement(By.cssSelector("[data-testid='tweetTextarea_0']")))));
            log("[PostCheck] 投稿作成画面が閉じたことを確認しました");
        } catch (TimeoutException e) {
            screenshot("04_submit_still_open");
            throw new IllegalStateException("送信後も投稿作成画面が閉じませんでした。投稿に失敗した可能性があります");
        }
    }

    private boolean isElementDisplayed(WebElement element) {
        if (element == null) {
            return false;
        }
        try {
            return element.isDisplayed();
        } catch (NoSuchElementException | StaleElementReferenceException e) {
            return false;
        }
    }

    private LatestTweet waitForNewLatestTweet(String previousUrl, String expectedText) throws InterruptedException {
        Exception lastFailure = null;
        for (int attempt = 1; attempt <= POST_URL_VERIFY_ATTEMPTS; attempt++) {
            try {
                LatestTweet latest = fetchLatestTweet();
                log("[PostCheck] 投稿後最新URL確認: attempt=" + attempt + " url=" + latest.url());
                PostSubmitVerifier.verifyNewTweet(previousUrl, latest.url(), latest.text(), expectedText);
                return latest;
            } catch (Exception e) {
                lastFailure = e;
                log("[PostCheck] 新規投稿確認リトライ: attempt=" + attempt + " "
                        + e.getClass().getSimpleName() + ": " + compactMessage(e));
                if (attempt < POST_URL_VERIFY_ATTEMPTS) {
                    Thread.sleep(POST_URL_VERIFY_DELAY_MS);
                }
            }
        }
        throw new IllegalStateException("投稿後の新規ツイート確認に失敗しました: " + compactMessage(lastFailure), lastFailure);
    }

    private String compactMessage(Exception e) {
        if (e == null) {
            return "unknown";
        }
        String message = e.getMessage();
        if (message == null || message.isBlank()) {
            message = e.getClass().getSimpleName();
        }
        message = message.split("\\R", 2)[0].trim();
        return message.length() > 160 ? message.substring(0, 160) + "..." : message;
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
