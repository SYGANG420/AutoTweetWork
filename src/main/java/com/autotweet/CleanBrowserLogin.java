package com.autotweet;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Comparator;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Selenium を一切使わない素の Chrome でログインページを開き、
 * CDP 経由で auth_token / ct0 を取得する。
 *
 * Twitter の Selenium 検知（$cdc_ 変数 / navigator.webdriver）を完全に回避できる。
 */
public class CleanBrowserLogin {

    private static final int DEBUG_PORT = 9223;   // Selenium の 9222 と被らないポート

    private Process chromeProcess;
    private final Path profilePath;

    public CleanBrowserLogin(String username) {
        String dirName = "clean-login-" + username.replaceAll("[^a-zA-Z0-9_-]", "_");
        this.profilePath = Path.of(System.getProperty("java.io.tmpdir"), dirName);
    }

    /** 素の Chrome をログインページで起動する */
    public void start() throws Exception {
        // 同ポートの残留プロセスを片付ける
        killByDebugPort();
        deleteDirectoryRecursive(profilePath);
        Thread.sleep(1000);

        ProcessBuilder pb = new ProcessBuilder(
                BrowserManager.resolveChromeBinary(),
                "--user-data-dir=" + profilePath,
                "--remote-debugging-port=" + DEBUG_PORT,
                "--window-size=1280,900",
                "--window-position=0,0",
                "--no-first-run",
                "--no-default-browser-check",
                "--disable-extensions",
                "--start-maximized",
                "https://x.com/i/flow/login"
        );
        pb.redirectErrorStream(true);
        chromeProcess = pb.start();
        Thread.sleep(4000); // Chrome の起動を待つ
    }

    /**
     * ログイン成功（URL が /home になる）を検知したら auth_token と ct0 を返す。
     * まだログインしていなければ null を返す。
     */
    public String[] tryExtractCookies() {
        try {
            HttpClient client = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(5))
                    .version(java.net.http.HttpClient.Version.HTTP_1_1)
                    .build();

            // /json/list でタブ一覧を取得し、/home に到達しているか確認
            String listJson = httpGet(client, "http://localhost:" + DEBUG_PORT + "/json/list");
            if (listJson == null) return null;

            // /home または x.com/home が URL に含まれるタブを探す
            if (!listJson.contains("/home")) return null;

            // WebSocket debugger URL を探す（/home のタブのものを優先）
            String wsUrl = findWsUrlForHome(listJson);
            if (wsUrl == null) return null;

            // CDP Network.getAllCookies でクッキーを取得
            return fetchCookiesViaWs(client, wsUrl);

        } catch (Exception e) {
            return null; // CDP未接続 or まだログイン前
        }
    }

    /** クリーン Chrome を停止してプロファイルを削除する */
    public void stop() {
        if (chromeProcess != null && chromeProcess.isAlive()) {
            chromeProcess.destroyForcibly();
        }
        killByDebugPort();
        deleteDirectoryRecursive(profilePath);
    }

    // ===================== private helpers =====================

    /** リモートデバッグポートを使っている残留Chromeプロセスを終了する */
    private void killByDebugPort() {
        try {
            if (isWindows()) {
                new ProcessBuilder("powershell", "-NoProfile", "-Command",
                        "Get-CimInstance Win32_Process -Filter \"CommandLine like '%remote-debugging-port="
                                + DEBUG_PORT + "%'\" | ForEach-Object { Stop-Process -Id $_.ProcessId -Force }")
                        .start().waitFor(5, TimeUnit.SECONDS);
            } else {
                new ProcessBuilder("pkill", "-f", "remote-debugging-port=" + DEBUG_PORT)
                        .start().waitFor(2, TimeUnit.SECONDS);
            }
        } catch (Exception ignored) {}
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase().contains("win");
    }

    private static void deleteDirectoryRecursive(Path dir) {
        if (!Files.exists(dir)) return;
        try (var paths = Files.walk(dir)) {
            paths.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (IOException ignored) {}
            });
        } catch (IOException ignored) {}
    }

    private String httpGet(HttpClient client, String url) {
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(5))
                    .build();
            return client.send(req, HttpResponse.BodyHandlers.ofString()).body();
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * /json/list の JSON から /home を含むタブの webSocketDebuggerUrl を返す。
     * タブが複数ある場合は /home の URL を持つエントリを優先する。
     */
    private String findWsUrlForHome(String listJson) {
        // タブごとに分割して探す（シンプルな文字列解析）
        int pos = 0;
        while (true) {
            int urlIdx = listJson.indexOf("\"url\"", pos);
            if (urlIdx < 0) break;
            int q1 = listJson.indexOf('"', urlIdx + 6);
            int q2 = listJson.indexOf('"', q1 + 1);
            if (q1 < 0 || q2 < 0) break;
            String tabUrl = listJson.substring(q1 + 1, q2);

            if (tabUrl.contains("/home")) {
                // この付近の webSocketDebuggerUrl を探す（タブエントリの範囲内）
                int entryEnd = listJson.indexOf("},{", urlIdx);
                if (entryEnd < 0) entryEnd = listJson.length();
                // 前のエントリ境界
                int entryStart = Math.max(0, listJson.lastIndexOf("},{", urlIdx));

                int wsIdx = listJson.indexOf("webSocketDebuggerUrl", entryStart);
                if (wsIdx > 0 && wsIdx < entryEnd) {
                    int w1 = listJson.indexOf('"', wsIdx + "webSocketDebuggerUrl".length() + 2);
                    int w2 = listJson.indexOf('"', w1 + 1);
                    if (w1 > 0 && w2 > w1) return listJson.substring(w1 + 1, w2);
                }
            }
            pos = urlIdx + 1;
        }
        // /home タブが見つからなければ最初の webSocketDebuggerUrl にフォールバック
        int wsIdx = listJson.indexOf("webSocketDebuggerUrl");
        if (wsIdx < 0) return null;
        int w1 = listJson.indexOf('"', wsIdx + "webSocketDebuggerUrl".length() + 2);
        int w2 = listJson.indexOf('"', w1 + 1);
        if (w1 < 0 || w2 < 0) return null;
        return listJson.substring(w1 + 1, w2);
    }

    /** WebSocket CDP で Network.getAllCookies を呼び、auth_token と ct0 を返す */
    private String[] fetchCookiesViaWs(HttpClient client, String wsUrl) throws Exception {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<String> responseRef = new AtomicReference<>();

        WebSocket ws = client.newWebSocketBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .buildAsync(URI.create(wsUrl), new WebSocket.Listener() {
                    @Override
                    public void onOpen(WebSocket webSocket) {
                        webSocket.sendText(
                                "{\"id\":1,\"method\":\"Network.getAllCookies\",\"params\":{}}",
                                true);
                        webSocket.request(1);
                    }
                    @Override
                    public java.util.concurrent.CompletionStage<?> onText(
                            WebSocket webSocket, CharSequence data, boolean last) {
                        responseRef.set(data.toString());
                        latch.countDown();
                        return null;
                    }
                    @Override
                    public void onError(WebSocket webSocket, Throwable error) {
                        latch.countDown();
                    }
                }).get(10, TimeUnit.SECONDS);

        boolean received = latch.await(10, TimeUnit.SECONDS);
        try { ws.abort(); } catch (Exception ignored) {}

        if (!received || responseRef.get() == null) return null;

        String json = responseRef.get();
        String authToken = extractCookieValue(json, "auth_token");
        String ct0       = extractCookieValue(json, "ct0");

        if (authToken != null && !authToken.isBlank() && ct0 != null && !ct0.isBlank()) {
            return new String[]{authToken, ct0};
        }
        return null;
    }

    /**
     * CDP cookies JSON から指定名のクッキー値を取り出す。
     * 形式: {"name":"auth_token","value":"xxx",...}
     */
    private String extractCookieValue(String json, String cookieName) {
        String search = "\"name\":\"" + cookieName + "\"";
        int idx = json.indexOf(search);
        if (idx < 0) return null;
        int valIdx = json.indexOf("\"value\"", idx);
        if (valIdx < 0) return null;
        int q1 = json.indexOf('"', valIdx + 8);
        int q2 = json.indexOf('"', q1 + 1);
        if (q1 < 0 || q2 < 0) return null;
        return json.substring(q1 + 1, q2);
    }
}
