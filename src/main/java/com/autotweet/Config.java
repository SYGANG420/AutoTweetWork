package com.autotweet;

import io.github.cdimascio.dotenv.Dotenv;

/**
 * .env から設定値を読み込む
 */
public class Config {

    private static final Dotenv dotenv = Dotenv.configure()
            .ignoreIfMissing()
            .load();

    public static String getChromeProfilePath() {
        return get("CHROME_PROFILE_PATH", "C:/chrome-x-profile");
    }

    public static String getTwitterUsername() {
        return get("TWITTER_USERNAME", "").replaceFirst("^@", "");
    }

    public static String getTelegramBotToken() {
        return get("TELEGRAM_BOT_TOKEN", "");
    }

    public static String getTelegramBotUsername() {
        return get("TELEGRAM_BOT_USERNAME", "");
    }

    public static long getTelegramAllowedChatId() {
        try {
            return Long.parseLong(get("TELEGRAM_ALLOWED_CHAT_ID", "0"));
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    private static String get(String key, String defaultValue) {
        String val = dotenv.get(key);
        return (val != null && !val.isBlank()) ? val : defaultValue;
    }
}
