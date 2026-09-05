package com.autotweet;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class TweetTextPreparerTest {

    @Test
    void textWithinSafeLimitIsNotTruncated() {
        String text = "a".repeat(276);

        TweetTextPreparer.PreparedText prepared = TweetTextPreparer.prepare(text);

        assertEquals(text, prepared.content());
        assertFalse(prepared.truncated());
        assertEquals(276, prepared.originalWeight());
        assertEquals(276, prepared.finalWeight());
    }

    @Test
    void textOverSafeLimitIsTruncatedToSafeLimit() {
        String text = "a".repeat(300);

        TweetTextPreparer.PreparedText prepared = TweetTextPreparer.prepare(text);

        assertTrue(prepared.truncated());
        assertEquals(300, prepared.originalWeight());
        assertEquals(276, prepared.finalWeight());
        assertEquals(276, prepared.content().length());
        assertEquals(276, TweetTextPreparer.weightedLength(prepared.content()));
    }

    @Test
    void japaneseTextCountsAsDoubleWidthAndTruncates() {
        String text = "あ".repeat(200);

        TweetTextPreparer.PreparedText prepared = TweetTextPreparer.prepare(text);

        assertTrue(prepared.truncated());
        assertEquals(400, prepared.originalWeight());
        assertEquals(276, prepared.finalWeight());
        assertEquals(138, prepared.content().codePointCount(0, prepared.content().length()));
        assertTrue(prepared.content().codePoints().allMatch(cp -> cp == 'あ'));
    }

    @Test
    void surrogatePairsAreNotBrokenByTruncation() {
        int emoji = 0x1F600;
        String text = new String(Character.toChars(emoji)).repeat(200);

        TweetTextPreparer.PreparedText prepared = TweetTextPreparer.prepare(text);

        assertTrue(prepared.truncated());
        assertEquals(276, prepared.finalWeight());
        assertEquals(138, prepared.content().codePointCount(0, prepared.content().length()));
        assertTrue(prepared.content().codePoints().allMatch(cp -> cp == emoji));
        assertNoUnpairedSurrogates(prepared.content());
    }

    @Test
    void urlAndNewlineUseExpectedWeights() {
        String text = "hello\nhttps://example.com/very/long/path\nあ";

        assertEquals(33, TweetTextPreparer.weightedLength(text));

        TweetTextPreparer.PreparedText prepared = TweetTextPreparer.prepare(text);
        assertFalse(prepared.truncated());
        assertEquals(33, prepared.finalWeight());
    }

    @Test
    void truncationFlagReflectsWhetherContentChanged() {
        assertFalse(TweetTextPreparer.prepare("short text").truncated());
        assertTrue(TweetTextPreparer.prepare("長".repeat(200)).truncated());
    }

    private static void assertNoUnpairedSurrogates(String value) {
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (Character.isHighSurrogate(ch)) {
                assertTrue(i + 1 < value.length(), "high surrogate at end");
                assertTrue(Character.isLowSurrogate(value.charAt(i + 1)), "high surrogate not followed by low surrogate");
                i++;
            } else if (Character.isLowSurrogate(ch)) {
                fail("low surrogate without preceding high surrogate");
            }
        }
    }
}
