package com.autotweet;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

/**
 * /post と予約投稿の自動組み立て本文を共通生成する。
 */
final class TemplatePostComposer {

    static final String SCHEDULED_TEMPLATE_PLACEHOLDER = "[自動組み立て: /post方式]";

    private TemplatePostComposer() {}

    static Composed compose(Database db, String accountName) {
        Database.Part2TemplateRecord part2 = db.getNextPart2Template(accountName);
        if (part2 == null) {
            throw new IllegalStateException("定型文テンプレートが登録されていません。templates/part2.txt を確認してください。");
        }

        List<Database.GreetingRecord> greetings = db.getGreetings();
        if (greetings.isEmpty()) {
            return new Composed(part2.content(), part2.templateIndex(), true, null);
        }

        List<Database.GreetingRecord> candidates = greetings;
        Integer lastGreetingId = db.getLastGreetingId(accountName);
        if (greetings.size() > 1 && lastGreetingId != null) {
            candidates = new ArrayList<>();
            for (Database.GreetingRecord greeting : greetings) {
                if (greeting.id() != lastGreetingId) {
                    candidates.add(greeting);
                }
            }
            if (candidates.isEmpty()) {
                candidates = greetings;
            }
        }

        Database.GreetingRecord greeting = candidates.get(ThreadLocalRandom.current().nextInt(candidates.size()));
        return new Composed(greeting.text() + "\n" + part2.content(), part2.templateIndex(), false, greeting.id());
    }

    record Composed(String content, int part2TemplateIndex, boolean greetingMissing, Integer greetingId) {}
}
