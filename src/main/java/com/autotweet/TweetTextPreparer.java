package com.autotweet;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class TweetTextPreparer {

    static final int WEIGHTED_TEXT_LIMIT = 280;
    static final int WEIGHTED_TEXT_SAFE_LIMIT = 276;
    static final int URL_WEIGHT = 24;
    private static final Pattern URL_PATTERN = Pattern.compile("https?://\\S+");

    private TweetTextPreparer() {}

    static PreparedText prepare(String text) {
        String normalized = normalizeLineEndings(text);
        int originalWeight = weightedLength(normalized);
        if (originalWeight <= WEIGHTED_TEXT_SAFE_LIMIT) {
            return new PreparedText(normalized, false, originalWeight, originalWeight);
        }

        String truncated = trimTrailingWhitespace(truncateToWeight(normalized, WEIGHTED_TEXT_SAFE_LIMIT));
        int finalWeight = weightedLength(truncated);
        if (truncated.isBlank()) {
            throw new IllegalStateException("本文が長すぎるため、投稿可能な本文を作成できませんでした");
        }
        return new PreparedText(truncated, true, originalWeight, finalWeight);
    }

    static int weightedLength(String text) {
        String normalized = normalizeLineEndings(text);
        int weight = 0;
        int index = 0;
        while (index < normalized.length()) {
            Matcher url = urlMatcherAt(normalized, index);
            if (url != null) {
                weight += URL_WEIGHT;
                index = url.end();
                continue;
            }

            int codePoint = normalized.codePointAt(index);
            weight += codePointWeight(codePoint);
            index += Character.charCount(codePoint);
        }
        return weight;
    }

    static String truncateToWeight(String text, int maxWeight) {
        String normalized = normalizeLineEndings(text);
        StringBuilder sb = new StringBuilder();
        int weight = 0;
        int index = 0;
        while (index < normalized.length()) {
            Matcher url = urlMatcherAt(normalized, index);
            if (url != null) {
                if (weight + URL_WEIGHT > maxWeight) {
                    break;
                }
                sb.append(normalized, url.start(), url.end());
                weight += URL_WEIGHT;
                index = url.end();
                continue;
            }

            int codePoint = normalized.codePointAt(index);
            int codePointWeight = codePointWeight(codePoint);
            if (weight + codePointWeight > maxWeight) {
                break;
            }
            sb.appendCodePoint(codePoint);
            weight += codePointWeight;
            index += Character.charCount(codePoint);
        }
        return sb.toString();
    }

    static String normalizeLineEndings(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("\r\n", "\n").replace('\r', '\n');
    }

    private static Matcher urlMatcherAt(String text, int index) {
        Matcher matcher = URL_PATTERN.matcher(text);
        matcher.region(index, text.length());
        return matcher.lookingAt() ? matcher : null;
    }

    private static int codePointWeight(int codePoint) {
        if (codePoint == '\n') {
            return 1;
        }
        return codePoint <= 0x7F ? 1 : 2;
    }

    private static String trimTrailingWhitespace(String value) {
        int end = value.length();
        while (end > 0) {
            int codePoint = value.codePointBefore(end);
            if (!Character.isWhitespace(codePoint)) {
                break;
            }
            end -= Character.charCount(codePoint);
        }
        return value.substring(0, end);
    }

    record PreparedText(String content, boolean truncated, int originalWeight, int finalWeight) {}
}
