package com.autotweet;

import org.openqa.selenium.chrome.ChromeDriver;
import org.openqa.selenium.chrome.ChromeOptions;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Chrome プロファイル固定で WebDriver を生成する
 *
 * 安定起動・ボット検知回避のための対策:
 *  1. Xvfb 仮想ディスプレイ（DISPLAY=:99）で非ヘッドレス起動 — headless 検知を根本排除
 *  2. --disable-blink-features=AutomationControlled + excludeSwitches で webdriver フラグ除去
 *  3. useAutomationExtension=false で自動化拡張を無効化
 *  4. pkill + ロックファイル削除でプロファイル競合を防止
 *  5. exit_type を Normal に書き換えてセッション復元ダイアログを抑制
 *  6. 起動失敗時は最大 3 回リトライ
 */
public class BrowserManager {

    private static final int REMOTE_DEBUG_PORT = 9222;
    private static final String DISPLAY = ":99";

    // Xvfb プロセス（JVM 終了時に一緒に終了させる）
    private static Process xvfbProcess = null;

    static {
        System.setProperty("webdriver.chrome.driver", "/usr/local/bin/chromedriver");
        startXvfb();
    }

    /** Xvfb 仮想ディスプレイを起動する（未起動の場合のみ） */
    private static synchronized void startXvfb() {
        try {
            // 既に起動済みか確認
            Process check = new ProcessBuilder("pgrep", "-f", "Xvfb " + DISPLAY).start();
            check.waitFor();
            if (check.exitValue() == 0) {
                System.out.println("[Browser] Xvfb already running on " + DISPLAY);
                return;
            }
            xvfbProcess = new ProcessBuilder(
                    "/usr/bin/Xvfb", DISPLAY, "-screen", "0", "1440x900x24", "-ac", "+extension", "GLX")
                    .redirectErrorStream(true)
                    .start();
            Thread.sleep(1500);
            System.out.println("[Browser] Xvfb started on " + DISPLAY);
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                if (xvfbProcess != null) xvfbProcess.destroyForcibly();
            }));
        } catch (Exception e) {
            System.err.println("[Browser] Xvfb 起動失敗（headless にフォールバック）: " + e.getMessage());
        }
    }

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

    /** 非ログイン状態確認用のインコグニトドライバー（Xvfb使用） */
    public static ChromeDriver createIncognitoDriver() {
        ChromeOptions options = buildOptions(null, true);
        options.addArguments("--incognito");
        return new ChromeDriver(options);
    }

    // ===================== PRIVATE =====================

    private static ChromeOptions buildOptions(String profilePath, boolean incognito) {
        ChromeOptions options = new ChromeOptions();
        options.setBinary("/opt/google/chrome/google-chrome");

        if (profilePath != null) {
            options.addArguments("--user-data-dir=" + profilePath);
            options.addArguments("--profile-directory=Default");
            options.addArguments("--remote-debugging-port=" + REMOTE_DEBUG_PORT);
        }

        // ---- 表示設定（Xvfb使用で非ヘッドレス — headless 検知を排除） ----
        options.addArguments("--display=" + DISPLAY);

        // ---- 安定起動フラグ ----
        options.addArguments("--no-sandbox");
        options.addArguments("--disable-gpu");
        options.addArguments("--disable-dev-shm-usage");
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
