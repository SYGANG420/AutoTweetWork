package com.autotweet;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class TweetSchedulerTargetTest {

    @Test
    void firstSlotTooCloseDoesNotMoveWholeBatchToTomorrow() {
        LocalDate today = LocalDate.of(2026, 8, 29);
        LocalDateTime now = LocalDateTime.of(today, LocalTime.of(18, 10, 49));
        List<LocalTime> slots = List.of(
                LocalTime.of(18, 11),
                LocalTime.of(18, 26),
                LocalTime.of(18, 37));

        List<TweetScheduler.BatchTarget> targets = TweetScheduler.resolveBatchTargets(slots, now);

        assertEquals(2, targets.size());
        assertEquals(LocalDateTime.of(today, LocalTime.of(18, 26)), targets.get(0).targetAt());
        assertEquals(LocalDateTime.of(today, LocalTime.of(18, 37)), targets.get(1).targetAt());
    }

    @Test
    void firstSlotWithEnoughLeadTimeStaysToday() {
        LocalDate today = LocalDate.of(2026, 8, 29);
        LocalDateTime now = LocalDateTime.of(today, LocalTime.of(18, 10, 0));
        List<LocalTime> slots = List.of(
                LocalTime.of(18, 11),
                LocalTime.of(18, 26));

        List<TweetScheduler.BatchTarget> targets = TweetScheduler.resolveBatchTargets(slots, now);

        assertEquals(2, targets.size());
        assertEquals(LocalDateTime.of(today, LocalTime.of(18, 11)), targets.get(0).targetAt());
        assertEquals(LocalDateTime.of(today, LocalTime.of(18, 26)), targets.get(1).targetAt());
    }

    @Test
    void allPastSlotsMoveToTomorrow() {
        LocalDate today = LocalDate.of(2026, 8, 29);
        LocalDateTime now = LocalDateTime.of(today, LocalTime.of(18, 46));
        List<LocalTime> slots = List.of(
                LocalTime.of(9, 0),
                LocalTime.of(10, 0),
                LocalTime.of(11, 0));

        List<TweetScheduler.BatchTarget> targets = TweetScheduler.resolveBatchTargets(slots, now);

        assertEquals(3, targets.size());
        assertEquals(LocalDateTime.of(today.plusDays(1), LocalTime.of(9, 0)), targets.get(0).targetAt());
        assertEquals(LocalDateTime.of(today.plusDays(1), LocalTime.of(10, 0)), targets.get(1).targetAt());
        assertEquals(LocalDateTime.of(today.plusDays(1), LocalTime.of(11, 0)), targets.get(2).targetAt());
    }

    @Test
    void crossingMidnightKeepsDateBoundary() {
        LocalDate today = LocalDate.of(2026, 8, 29);
        LocalDateTime now = LocalDateTime.of(today, LocalTime.of(23, 40));
        List<LocalTime> slots = List.of(
                LocalTime.of(23, 50),
                LocalTime.of(0, 5),
                LocalTime.of(0, 20));

        List<TweetScheduler.BatchTarget> targets = TweetScheduler.resolveBatchTargets(slots, now);

        assertEquals(3, targets.size());
        assertEquals(LocalDateTime.of(today, LocalTime.of(23, 50)), targets.get(0).targetAt());
        assertEquals(LocalDateTime.of(today.plusDays(1), LocalTime.of(0, 5)), targets.get(1).targetAt());
        assertEquals(LocalDateTime.of(today.plusDays(1), LocalTime.of(0, 20)), targets.get(2).targetAt());
    }

    @Test
    void pastSlotBeforeMidnightIsSkippedButAfterMidnightSlotRemains() {
        LocalDate today = LocalDate.of(2026, 8, 29);
        LocalDateTime now = LocalDateTime.of(today, LocalTime.of(23, 55));
        List<LocalTime> slots = List.of(
                LocalTime.of(23, 50),
                LocalTime.of(0, 5));

        List<TweetScheduler.BatchTarget> targets = TweetScheduler.resolveBatchTargets(slots, now);

        assertEquals(1, targets.size());
        assertEquals(LocalDateTime.of(today.plusDays(1), LocalTime.of(0, 5)), targets.get(0).targetAt());
    }
}
