package com.autotweet;

import org.openqa.selenium.chrome.ChromeDriver;

/**
 * AutoTweetWork — エントリポイント
 *
 * Phase 1 モード（引数なし、Telegram未設定）: 1回ツイートして削除してデモ
 * Phase 2 モード（Telegram設定済み）        : Telegram Botとして常駐起動
 */
public class Main {

    public static void main(String[] args) throws Exception {
        String profilePath    = Config.getChromeProfilePath();
        String twitterUser    = Config.getTwitterUsername();
        String botToken                        = Config.getTelegramBotToken();
        String botUsername                     = Config.getTelegramBotUsername();
        java.util.Set<Long> allowedChatIds     = Config.getTelegramAllowedChatIds();

        System.out.println("=== AutoTweetWork ===");
        System.out.println("Chrome profile : " + profilePath);
        System.out.println("Twitter user   : @" + twitterUser);

        if (twitterUser.isBlank()) {
            System.err.println("[ERROR] .env の TWITTER_USERNAME を設定してください");
            System.exit(1);
        }

        // Chrome & TwitterBot を起動（常駐）
        ChromeDriver driver = BrowserManager.createDriver(profilePath);
        TwitterBot twitterBot = new TwitterBot(driver, twitterUser, profilePath);
        Database db = new Database();

        // Telegram Bot トークンが設定されていればBot常駐モード
        if (!botToken.isBlank() && !botToken.equals("your_bot_token_here")) {
            System.out.println("Telegram bot   : @" + botUsername);
            System.out.println("Allowed chats  : " + (allowedChatIds.isEmpty() ? "全員" : allowedChatIds));
            System.out.println();
            System.out.println(">>> Telegram Bot 起動中... (Ctrl+C で停止)");

            BotHandler botHandler = new BotHandler(botToken, botUsername, allowedChatIds, twitterBot, db);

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
                String tweetUrl = twitterBot.postTweet(tweetText);
                db.saveTweet(tweetUrl, tweetText);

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
}
