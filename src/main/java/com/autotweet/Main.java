package com.autotweet;

import org.openqa.selenium.chrome.ChromeDriver;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * AutoTweetWork — エントリポイント
 *
 * Phase 1 モード（引数なし、Telegram未設定）: 1回ツイートして削除してデモ
 * Phase 2 モード（Telegram設定済み）        : Telegram Botとして常駐起動
 */
public class Main {

    public static void main(String[] args) throws Exception {
        try (SingleInstanceLock instanceLock = SingleInstanceLock.acquireGlobal()) {
            System.out.println("[Startup] Single instance lock acquired: " + instanceLock.path());
            run(args);
        } catch (SingleInstanceLock.AlreadyRunningException e) {
            System.err.println(e.getMessage());
            System.exit(2);
        }
    }

    private static void run(String[] args) throws Exception {
        String envProfilePath = Config.getChromeProfilePath();
        String envTwitterUser = Config.getTwitterUsername();
        String botToken       = Config.getTelegramBotToken();
        String botUsername    = Config.getTelegramBotUsername();
        long   allowedChatId  = Config.getTelegramAllowedChatId();

        System.out.println("=== AutoTweetWork ===");
        System.out.println("Chrome profile : " + envProfilePath);
        System.out.println("Twitter user   : @" + envTwitterUser);

        if (envTwitterUser.isBlank()) {
            System.err.println("[ERROR] .env の TWITTER_USERNAME を設定してください");
            System.exit(1);
        }

        Database db = new Database();
        db.ensureInitialAccount(envTwitterUser, envProfilePath);
        syncPart2Templates(db);
        Database.AccountRecord currentAccount = db.getCurrentAccount();
        if (currentAccount == null) {
            System.err.println("[ERROR] 使用中アカウントをDBから取得できません");
            System.exit(1);
        }

        // Chrome & TwitterBot を起動（常駐）
        ChromeDriver driver = BrowserManager.createDriver(currentAccount.profilePath());
        TwitterBot twitterBot = new TwitterBot(driver, currentAccount.name(), currentAccount.profilePath());

        // Telegram Bot トークンが設定されていればBot常駐モード
        if (!botToken.isBlank() && !botToken.equals("your_bot_token_here")) {
            System.out.println("Telegram bot   : @" + botUsername);
            System.out.println("Allowed chat   : " + (allowedChatId == 0 ? "全員" : allowedChatId));
            System.out.println();
            System.out.println(">>> Telegram Bot 起動中... (Ctrl+C で停止)");

            BotHandler botHandler = new BotHandler(botToken, botUsername, allowedChatId, twitterBot, db);

            // JVMシャットダウン時にChromeとBotを停止
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                System.out.println("\n>>> シャットダウン中...");
                botHandler.stop();
                twitterBot.close();
            }));

            System.out.println(">>> Bot 起動完了。Telegram からコマンドを送ってください。");
            botHandler.start(); // ブロッキング（Ctrl+C で停止）

        } else {
            // Telegram未設定 → Phase 1 デモ（1回投稿して削除）
            System.out.println("(Telegram未設定のためPhase 1デモモードで実行)");
            System.out.println();

            try {
                String tweetText = "AutoTweetWork テスト投稿 [" + System.currentTimeMillis() + "]";
                TwitterBot.TweetPostResult postResult = twitterBot.postTweet(tweetText);
                String tweetUrl = postResult.url();
                db.saveTweet(tweetUrl, postResult.postedText());

                System.out.println();
                System.out.println("==========================================");
                System.out.println(" ツイートURL: " + tweetUrl);
                System.out.println("==========================================");
                System.out.println();

                Thread.sleep(3000);

                twitterBot.deleteTweet(tweetUrl);
                db.markDeleted(tweetUrl);
                System.out.println(">>> 完了: 投稿 & 削除 OK");

            } catch (Exception e) {
                System.err.println("[ERROR] " + e.getMessage());
                e.printStackTrace();
            } finally {
                twitterBot.close();
            }
        }
    }

    private static void syncPart2Templates(Database db) {
        Path templatePath = Path.of("templates", "part2.txt");
        if (!Files.exists(templatePath)) {
            System.out.println("[Template] part2.txt が見つかりません: " + templatePath.toAbsolutePath());
            return;
        }

        try {
            List<String> lines = Files.readAllLines(templatePath, StandardCharsets.UTF_8).stream()
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .toList();
            Database.TemplateSyncResult result = db.syncPart2Templates(lines);
            System.out.println("[Template] part2 同期完了: active=" + result.activeTotal()
                    + " inserted=" + result.inserted()
                    + " updated=" + result.updated()
                    + " deactivated=" + result.deactivated());
        } catch (Exception e) {
            System.err.println("[Template] part2 同期エラー: " + e.getMessage());
        }
    }
}
