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

    /** 未指定ならBrowserManagerが自動検出する（空文字を返す） */
    public static String getChromeBinaryPath() {
        return get("CHROME_BINARY_PATH", "");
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

    public static java.util.Set<Long> getTelegramAllowedChatIds() {
        String raw = get("TELEGRAM_ALLOWED_CHAT_ID", "0");
        java.util.Set<Long> ids = new java.util.HashSet<>();
        for (String part : raw.split(",")) {
            try {
                long id = Long.parseLong(part.trim());
                if (id != 0) ids.add(id);
            } catch (NumberFormatException ignored) {}
        }
        return ids;
    }

    private static String get(String key, String defaultValue) {
        String val = dotenv.get(key);
        return (val != null && !val.isBlank()) ? val : defaultValue;
    }
}
