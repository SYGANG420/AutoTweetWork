package com.autotweet;

import org.openqa.selenium.chrome.ChromeDriver;
import org.openqa.selenium.chrome.ChromeOptions;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Chrome プロファイル固定で WebDriver を生成する（ローカルPC実行用）
 *
 * 安定起動・ボット検知回避のための対策:
 *  1. --disable-blink-features=AutomationControlled + excludeSwitches で webdriver フラグ除去
 *  2. useAutomationExtension=false で自動化拡張を無効化
 *  3. 既存プロセスの終了 + ロックファイル削除でプロファイル競合を防止
 *  4. exit_type を Normal に書き換えてセッション復元ダイアログを抑制
 *  5. 起動失敗時は最大 3 回リトライ
 *
 * Chrome / ChromeDriver のパスは Selenium Manager（Selenium 4組み込み）が自動検出する。
 * 特殊なインストール先を使う場合のみ .env の CHROME_BINARY_PATH で上書き可能。
 */
public class BrowserManager {

    private static final int REMOTE_DEBUG_PORT = 9222;

    public static ChromeDriver createDriver(String profilePath) {
        Exception lastException = null;
        for (int attempt = 1; attempt <= 3; attempt++) {
            if (attempt > 1) System.out.println("[Browser] 起動リトライ " + attempt + " 回目...");
            killExistingChrome(profilePath);
            fixChromeExitState(profilePath);
            ChromeOptions options = buildOptions(profilePath, false);
            try {
                System.out.println("[Browser] Chrome起動 (プロファイル: " + profilePath + ")");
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

    /** 非ログイン状態確認用のインコグニトドライバー */
    public static ChromeDriver createIncognitoDriver() {
        ChromeOptions options = buildOptions(null, true);
        options.addArguments("--incognito");
        return new ChromeDriver(options);
    }

    /** インストール済みChromeの実行ファイルパスを解決する（CleanBrowserLogin などSelenium非経由の起動で使用） */
    public static String resolveChromeBinary() {
        String configured = Config.getChromeBinaryPath();
        if (!configured.isBlank()) return configured;

        if (isWindows()) {
            String[] envVars = {"ProgramFiles", "ProgramFiles(x86)", "LOCALAPPDATA"};
            for (String envVar : envVars) {
                String base = System.getenv(envVar);
                if (base == null) continue;
                Path candidate = Path.of(base, "Google", "Chrome", "Application", "chrome.exe");
                if (Files.exists(candidate)) return candidate.toString();
            }
            throw new RuntimeException(
                    "Chrome の実行ファイルが見つかりません。.env に CHROME_BINARY_PATH を設定してください。");
        }
        if (isMac()) {
            String mac = "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome";
            if (Files.exists(Path.of(mac))) return mac;
            throw new RuntimeException(
                    "Chrome の実行ファイルが見つかりません。.env に CHROME_BINARY_PATH を設定してください。");
        }
        return "/opt/google/chrome/google-chrome";
    }

    // ===================== PRIVATE =====================

    private static ChromeOptions buildOptions(String profilePath, boolean incognito) {
        ChromeOptions options = new ChromeOptions();
        try {
            options.setBinary(resolveChromeBinary());
        } catch (Exception e) {
            System.out.println("[Browser] Chromeパス自動検出スキップ（Seleniumに任せます）: " + e.getMessage());
        }

        if (profilePath != null) {
            options.addArguments("--user-data-dir=" + profilePath);
            options.addArguments("--profile-directory=Default");
            options.addArguments("--remote-debugging-port=" + REMOTE_DEBUG_PORT);
        }

        // ---- 安定起動フラグ ----
        options.addArguments("--no-first-run");
        options.addArguments("--no-default-browser-check");
        options.addArguments("--disable-extensions");
        options.addArguments("--disable-restore-session-state");
        options.addArguments("--hide-crash-restore-bubble");
        options.addArguments("--window-size=1440,900");

        // ---- ボット検知回避（最重要） ----
        options.addArguments("--disable-blink-features=AutomationControlled");
        options.setExperimentalOption("excludeSwitches", List.of("enable-automation", "enable-logging"));
        options.setExperimentalOption("useAutomationExtension", false);

        return options;
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase().contains("win");
    }

    private static boolean isMac() {
        return System.getProperty("os.name", "").toLowerCase().contains("mac");
    }

    /**
     * 既存のChromeプロセスを強制終了し、プロファイルのロックファイルを削除する
     */
    private static void killExistingChrome(String profilePath) {
        killExistingChrome();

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

    private static void killExistingChrome() {
        System.out.println("[Browser] 既存のChromeプロセスを終了します...");
        try {
            if (isWindows()) {
                new ProcessBuilder("taskkill", "/F", "/IM", "chrome.exe", "/T").start().waitFor();
                new ProcessBuilder("taskkill", "/F", "/IM", "chromedriver.exe", "/T").start().waitFor();
            } else {
                new ProcessBuilder("pkill", "-f", "chrome").start().waitFor();
                new ProcessBuilder("pkill", "-f", "chromedriver").start().waitFor();
            }
            Thread.sleep(3000);
        } catch (Exception e) {
            // プロセスが存在しない場合は無視
        }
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
