package com.autotweet;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PostSubmitVerifierTest {

    @Test
    void disabledButtonIsNotEnabled() {
        PostSubmitVerifier.SubmitButtonState state =
                new PostSubmitVerifier.SubmitButtonState(true, true, "true", null);

        assertFalse(PostSubmitVerifier.isSubmitButtonEnabled(state));
    }

    @Test
    void ariaDisabledButtonIsNotEnabled() {
        PostSubmitVerifier.SubmitButtonState state =
                new PostSubmitVerifier.SubmitButtonState(true, true, null, "true");

        assertFalse(PostSubmitVerifier.isSubmitButtonEnabled(state));
    }

    @Test
    void enabledButtonIsAccepted() {
        PostSubmitVerifier.SubmitButtonState state =
                new PostSubmitVerifier.SubmitButtonState(true, true, null, null);

        assertTrue(PostSubmitVerifier.isSubmitButtonEnabled(state));
    }

    @Test
    void submittedComposeClosedEvenWhenHomeTextareaExists() {
        PostSubmitVerifier.ComposeCloseState state =
                new PostSubmitVerifier.ComposeCloseState(false, true);

        assertTrue(PostSubmitVerifier.isSubmittedComposeClosed(state));
    }

    @Test
    void submittedComposeStillDisplayedIsNotClosed() {
        PostSubmitVerifier.ComposeCloseState state =
                new PostSubmitVerifier.ComposeCloseState(true, false);

        assertFalse(PostSubmitVerifier.isSubmittedComposeClosed(state));
    }

    @Test
    void unchangedUrlIsRejectedAsPostFailure() {
        String previousUrl = "https://x.com/user/status/100?s=20";
        String latestUrl = "https://twitter.com/user/status/100";

        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> PostSubmitVerifier.verifyNewTweet(previousUrl, latestUrl, "hello", "hello"));

        assertTrue(error.getMessage().contains("同じ"));
    }

    @Test
    void changedUrlAndMatchingTextAreAccepted() {
        String previousUrl = "https://x.com/user/status/100";
        String latestUrl = "https://x.com/user/status/101";
        String expectedText = "大会は興味ありますか？\n手押し相撲開催！";
        String latestText = "大会は興味ありますか？ 手押し相撲開催！ 1分";

        assertDoesNotThrow(() -> PostSubmitVerifier.verifyNewTweet(previousUrl, latestUrl, latestText, expectedText));
        assertTrue(PostSubmitVerifier.isNewTweetUrl(previousUrl, latestUrl));
        assertTrue(PostSubmitVerifier.latestTweetTextMatches(latestText, expectedText));
    }
}
