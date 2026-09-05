package com.autotweet;

import org.openqa.selenium.chrome.ChromeDriver;

/**
 * 不可視文字インジェクション確認テスト
 * 実行: mvn exec:java -Dexec.mainClass=com.autotweet.InvisibleCharTest
 */
public class InvisibleCharTest {

    // TweetScheduler と同じ不可視文字セット
    private static final char[] INVISIBLE = {'\u200B', '\u200C', '\u200D', '\uFEFF'};

    public static void main(String[] args) throws Exception {
        String profilePath = Config.getChromeProfilePath();
        String username    = Config.getTwitterUsername();

        ChromeDriver driver = BrowserManager.createDriver(profilePath);
        TwitterBot bot = new TwitterBot(driver, username, profilePath);
        Database db = new Database();

        String baseText = "不可視文字テスト [" + System.currentTimeMillis() + "]";

        // 不可視文字を手動で注入（TweetScheduler の injectInvisible と同じロジック）
        StringBuilder sb = new StringBuilder(baseText);
        sb.append(INVISIBLE[0]); // \u200B (ZERO WIDTH SPACE)
        sb.append(INVISIBLE[1]); // \u200C (ZERO WIDTH NON-JOINER)
        String tweetText = sb.toString();

        System.out.println("======================================");
        System.out.println("元テキスト    : [" + baseText + "]");
        System.out.println("投稿テキスト  : [" + tweetText + "]");
        System.out.println("文字数(元)    : " + baseText.length());
        System.out.println("文字数(注入後): " + tweetText.length());
        System.out.println("差分          : " + (tweetText.length() - baseText.length()) + " 文字（不可視文字）");
        System.out.println();

        // 末尾のコードポイントを表示
        System.out.println("末尾3文字のUnicode:");
        for (int i = tweetText.length() - 3; i < tweetText.length(); i++) {
            char c = tweetText.charAt(i);
            System.out.printf("  [%d] U+%04X  表示: [%c]  名称: %s%n",
                    i, (int) c, c, charName(c));
        }
        System.out.println();

        String url = null;
        try {
            System.out.println("投稿中...");
            TwitterBot.TweetPostResult result = bot.postTweet(tweetText);
            url = result.url();
            db.saveTweet(url, result.postedText());
            System.out.println("投稿URL: " + url);
            System.out.println();
            System.out.println("✅ 投稿成功！");
            System.out.println("   → ブラウザや Twitter API でソースを見ると不可視文字が確認できます");
            System.out.println("   → 見た目は通常のテキストと区別がつきません");

            Thread.sleep(3000);

            System.out.println("\n削除中...");
            bot.deleteTweet(url);
            db.markDeleted(url);
            System.out.println("🗑 削除完了");

        } catch (Exception e) {
            System.err.println("❌ エラー: " + e.getMessage());
            if (url != null) {
                System.out.println("手動削除が必要: " + url);
            }
        } finally {
            bot.close();
        }

        System.out.println("======================================");
    }

    private static String charName(char c) {
        return switch (c) {
            case '\u200B' -> "ZERO WIDTH SPACE（幅ゼロのスペース）";
            case '\u200C' -> "ZERO WIDTH NON-JOINER";
            case '\u200D' -> "ZERO WIDTH JOINER";
            case '\uFEFF' -> "ZERO WIDTH NO-BREAK SPACE (BOM)";
            default       -> "通常文字";
        };
    }
}
