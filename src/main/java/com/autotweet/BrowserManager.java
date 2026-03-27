package com.autotweet;

import org.openqa.selenium.chrome.ChromeDriver;
import org.openqa.selenium.chrome.ChromeOptions;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Chrome プロファイル固定で WebDriver を生成する
 * Selenium 4.6+ の Selenium Manager が ChromeDriver を自動管理する
 *
 * 安定起動のための対策:
 *  1. pkill で chrome / chromedriver を強制終了後 3 秒待機でロック解放
 *  2. Local State の exit_type を "Normal" に書き換えてセッション復元ダイアログを抑制
 *  3. --remote-debugging-port=9222 で固定ポートを使用
 *  4. --headless=new で Linux VPS（ディスプレイなし）対応
 *  5. --disable-extensions 等の安定化フラグを追加
 *  6. 起動失敗時は最大 3 回リトライ
 */
public class BrowserManager {

    /** Selenium が ChromeDriver と通信するポート（固定） */
    private static final int REMOTE_DEBUG_PORT = 9222;

    static {
        // Snap版ChromeDriverは Google Chrome と非互換のため、専用バイナリを直接指定
        System.setProperty("webdriver.chrome.driver", "/usr/local/bin/chromedriver");
    }

    public static ChromeDriver createDriver(String profilePath) {
        Exception lastException = null;
        for (int attempt = 1; attempt <= 3; attempt++) {
            if (attempt > 1) {
                System.out.println("[Browser] 起動リトライ " + attempt + " 回目...");
            }
            killExistingChrome(profilePath);
            fixChromeExitState(profilePath);

            ChromeOptions options = buildOptions(profilePath);
            try {
                System.out.println("[Browser] Chromeを起動します (プロファイル: " + profilePath
                        + ", port: " + REMOTE_DEBUG_PORT + ")");
                ChromeDriver driver = new ChromeDriver(options);
                System.out.println("[Browser] Chrome 起動成功");
                return driver;
            } catch (Exception e) {
                lastException = e;
                System.err.println("[Browser] 起動失敗 (試行 " + attempt + "/3): " + e.getMessage());
                try { Thread.sleep(3000); } catch (InterruptedException ignored) {}
            }
        }
        throw new RuntimeException("[Browser] Chrome 起動に 3 回失敗しました", lastException);
    }

    /**
     * 非ログイン状態確認用のヘッドレス Incognito ドライバーを生成する
     * 既存の Chrome プロセスを終了させない
     */
    public static ChromeDriver createIncognitoDriver() {
        ChromeOptions options = new ChromeOptions();
        options.setBinary("/opt/google/chrome/google-chrome");
        options.addArguments("--incognito");
        options.addArguments("--headless=new");
        options.addArguments("--no-sandbox");
        options.addArguments("--disable-gpu");
        options.addArguments("--disable-dev-shm-usage");
        options.addArguments("--no-first-run");
        options.addArguments("--no-default-browser-check");
        options.addArguments("--disable-blink-features=AutomationControlled");
        options.addArguments("--disable-extensions");
        // user-data-dir 未指定 = ログインなし
        return new ChromeDriver(options);
    }

    // ===================== PRIVATE =====================

    private static ChromeOptions buildOptions(String profilePath) {
        ChromeOptions options = new ChromeOptions();

        // ---- プロファイル（ログイン済み Cookie を維持） ----
        options.addArguments("--user-data-dir=" + profilePath);
        options.addArguments("--profile-directory=Default");

        // ---- 固定ポート（ランダムポートによる不安定を排除） ----
        options.addArguments("--remote-debugging-port=" + REMOTE_DEBUG_PORT);

        // ---- Chromeバイナリパス（シンボリックリンク非対応のChromeDriverのため直接指定） ----
        options.setBinary("/opt/google/chrome/google-chrome");

        // ---- ヘッドレスモード（Linux VPS用） ----
        options.addArguments("--headless=new");

        // ---- 安定起動フラグ ----
        options.addArguments("--no-sandbox");
        options.addArguments("--disable-gpu");
        options.addArguments("--disable-dev-shm-usage");
        options.addArguments("--no-first-run");
        options.addArguments("--no-default-browser-check");
        options.addArguments("--disable-extensions");            // 拡張機能によるクラッシュ防止
        options.addArguments("--disable-restore-session-state"); // セッション自動復元を無効化
        options.addArguments("--hide-crash-restore-bubble");    // クラッシュ復元バブルを非表示
        options.addArguments("--window-size=1440,900");          // 明示的なウィンドウサイズ（モーダルが正常描画されるサイズ）

        // ---- 自動化検出を回避 ----
        options.addArguments("--disable-blink-features=AutomationControlled");
        options.setExperimentalOption("excludeSwitches", List.of("enable-automation"));

        return options;
    }

    /**
     * 既存のChromeプロセスを強制終了し、プロファイルのロックファイルを削除する
     */
    private static void killExistingChrome(String profilePath) {
        System.out.println("[Browser] 既存のChromeプロセスを終了します...");
        try {
            new ProcessBuilder("pkill", "-f", "chrome")
                    .start().waitFor();
            new ProcessBuilder("pkill", "-f", "chromedriver")
                    .start().waitFor();
            Thread.sleep(3000);
        } catch (Exception e) {
            // プロセスが存在しない場合は無視
        }

        // ロックファイルを削除（SingletonLock 系 + Default/LOCK 系）
        String[] lockFiles = {
            "Default/LOCK", "Default/LOCK.tmp",
            "SingletonLock", "SingletonCookie", "SingletonSocket"
        };
        for (String lockFile : lockFiles) {
            try {
                boolean deleted = Files.deleteIfExists(Path.of(profilePath, lockFile));
                if (deleted) System.out.println("[Browser] ロック削除: " + lockFile);
            } catch (IOException e) {
                // 無視
            }
        }
        System.out.println("[Browser] Chrome終了・ロック解除完了");
    }

    /**
     * Chrome が force-kill された後に表示される「セッション復元しますか？」ダイアログを抑制する。
     * プロファイルの Local State ファイル内の exit_type を "Normal" に書き換える。
     */
    private static void fixChromeExitState(String profilePath) {
        Path localStatePath = Path.of(profilePath, "Local State");
        if (!Files.exists(localStatePath)) return;
        try {
            String content = Files.readString(localStatePath);
            String fixed = content.replaceAll(
                    "\"exit_type\"\\s*:\\s*\"[^\"]*\"",
                    "\"exit_type\":\"Normal\""
            );
            if (!fixed.equals(content)) {
                Files.writeString(localStatePath, fixed);
                System.out.println("[Browser] exit_type を Normal にリセット（復元ダイアログ抑制）");
            }
        } catch (IOException e) {
            System.out.println("[Browser] Local State 修正スキップ: " + e.getMessage());
        }
    }
}
