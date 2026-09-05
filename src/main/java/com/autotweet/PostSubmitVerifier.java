package com.autotweet;

final class PostSubmitVerifier {

    static final int TEXT_VERIFY_PREFIX_CODEPOINTS = 40;

    private PostSubmitVerifier() {}

    static boolean isSubmitButtonEnabled(SubmitButtonState state) {
        return state.displayed()
                && state.enabled()
                && isDisabledAttributeAbsent(state.disabled())
                && !"true".equalsIgnoreCase(state.ariaDisabled());
    }

    static boolean isSubmittedComposeClosed(ComposeCloseState state) {
        return !state.submittedTextareaDisplayed();
    }

    static void verifyNewTweet(String previousUrl, String latestUrl, String latestText, String expectedText) {
        if (latestUrl == null || latestUrl.isBlank()) {
            throw new IllegalStateException("プロフィール先頭ツイートのURLが空です");
        }
        if (!isNewTweetUrl(previousUrl, latestUrl)) {
            throw new IllegalStateException("投稿後の最新URLが投稿前と同じです: " + latestUrl);
        }
        if (!latestTweetTextMatches(latestText, expectedText)) {
            throw new IllegalStateException("投稿後の最新ツイート本文が入力本文と一致しません");
        }
    }

    static boolean isNewTweetUrl(String previousUrl, String latestUrl) {
        if (latestUrl == null || latestUrl.isBlank()) {
            return false;
        }
        return previousUrl == null || !normalizeTweetUrl(previousUrl).equals(normalizeTweetUrl(latestUrl));
    }

    static boolean latestTweetTextMatches(String latestText, String expectedText) {
        String expected = compactForCompare(expectedText);
        String actual = compactForCompare(latestText);
        if (expected.isBlank()) {
            return true;
        }
        String prefix = firstCodePoints(expected, Math.min(
                TEXT_VERIFY_PREFIX_CODEPOINTS,
                expected.codePointCount(0, expected.length())));
        return actual.contains(prefix);
    }

    static String normalizeTweetUrl(String url) {
        if (url == null) {
            return "";
        }
        return url.split("\\?", 2)[0].replace("https://twitter.com/", "https://x.com/");
    }

    private static boolean isDisabledAttributeAbsent(String disabled) {
        return disabled == null || "false".equalsIgnoreCase(disabled);
    }

    private static String compactForCompare(String value) {
        return TweetTextPreparer.normalizeLineEndings(value)
                .replaceAll("\\s+", " ")
                .trim();
    }

    private static String firstCodePoints(String value, int count) {
        int codePointCount = value.codePointCount(0, value.length());
        int safeCount = Math.max(0, Math.min(count, codePointCount));
        int end = value.offsetByCodePoints(0, safeCount);
        return value.substring(0, end);
    }

    record SubmitButtonState(boolean displayed, boolean enabled, String disabled, String ariaDisabled) {}

    record ComposeCloseState(boolean submittedTextareaDisplayed, boolean otherTextareaDisplayed) {}
}
