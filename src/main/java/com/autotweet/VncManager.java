package com.autotweet;

import java.io.IOException;
import java.security.SecureRandom;
import java.util.concurrent.TimeUnit;

/**
 * x11vnc + noVNC を使って Xvfb 画面をブラウザ公開する。
 * /login 手動フロー専用。
 */
public class VncManager {

    private static final String DISPLAY   = ":99";
    private static final int    VNC_PORT  = 5910;
    private static final int    NOVNC_PORT = 6080;
    private static final String PUBLIC_IP = "194.163.144.77";

    private Process x11vncProcess;
    private Process noVncProcess;
    private String  vncPassword;

    /** x11vnc + noVNC を起動し、ブラウザ用 URL を返す */
    public String start() throws IOException, InterruptedException {
        stop(); // 既存プロセスがあれば停止

        vncPassword = randomPassword(8);

        // x11vnc: パスワード付きで VNC サーバー起動
        ProcessBuilder x11vncPb = new ProcessBuilder(
                "x11vnc",
                "-display", DISPLAY,
                "-rfbport", String.valueOf(VNC_PORT),
                "-passwd", vncPassword,
                "-forever",
                "-noxdamage",
                "-shared",
                "-bg"   // バックグラウンド起動
        );
        x11vncPb.redirectErrorStream(true);
        x11vncProcess = x11vncPb.start();
        Thread.sleep(1500);

        // noVNC (websockify): HTTP → VNC プロキシ
        ProcessBuilder noVncPb = new ProcessBuilder(
                "websockify",
                "--web", "/usr/share/novnc/",
                String.valueOf(NOVNC_PORT),
                "localhost:" + VNC_PORT
        );
        noVncPb.redirectErrorStream(true);
        noVncProcess = noVncPb.start();
        Thread.sleep(1000);

        return "http://" + PUBLIC_IP + ":" + NOVNC_PORT
                + "/vnc.html?autoconnect=1&password=" + vncPassword
                + "&resize=scale";
    }

    /** x11vnc と noVNC を停止する */
    public void stop() {
        killProcess(noVncProcess);
        killProcess(x11vncProcess);
        noVncProcess  = null;
        x11vncProcess = null;
        // 残留プロセスも整理
        try {
            new ProcessBuilder("pkill", "-f", "x11vnc.*" + VNC_PORT).start().waitFor(2, TimeUnit.SECONDS);
            new ProcessBuilder("pkill", "-f", "websockify.*" + NOVNC_PORT).start().waitFor(2, TimeUnit.SECONDS);
        } catch (Exception ignored) {}
    }

    public boolean isRunning() {
        return noVncProcess != null && noVncProcess.isAlive();
    }

    private void killProcess(Process p) {
        if (p != null && p.isAlive()) {
            p.destroy();
            try { p.waitFor(3, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
            if (p.isAlive()) p.destroyForcibly();
        }
    }

    private static String randomPassword(int len) {
        String chars = "abcdefghjkmnpqrstuvwxyz23456789";
        SecureRandom rnd = new SecureRandom();
        StringBuilder sb = new StringBuilder(len);
        for (int i = 0; i < len; i++) sb.append(chars.charAt(rnd.nextInt(chars.length())));
        return sb.toString();
    }
}
