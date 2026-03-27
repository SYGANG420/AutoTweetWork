package com.autotweet;

import org.openqa.selenium.WebDriver;

/** BAN検知チェック実行時のコンテキスト（driver は unit test では null 可） */
public class BanCheckContext {

    public final String username;
    public final String lastTweetUrl; // nullable
    public final WebDriver driver;    // nullable（unit testでモック使用時）

    public BanCheckContext(String username, String lastTweetUrl, WebDriver driver) {
        this.username     = username;
        this.lastTweetUrl = lastTweetUrl;
        this.driver       = driver;
    }

    /** URL からツイートID（数字部分）を抽出する */
    public String getLastTweetId() {
        if (lastTweetUrl == null) return null;
        String[] parts = lastTweetUrl.split("/");
        String last = parts[parts.length - 1];
        return last.replaceAll("[^0-9]", "");
    }
}
