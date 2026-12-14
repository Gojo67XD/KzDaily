package com.kzdailyrewards;

import com.kzdailyrewards.daily.EligibleTimeCalculator;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class EligibleTimeCalculatorTest {

    private static final ZoneId UTC = ZoneId.of("UTC");

    @Test
    void splitsTimeAcrossMidnight() {
        long start = Instant.parse("2026-10-22T23:59:50Z").getEpochSecond();
        long now = Instant.parse("2026-10-23T00:00:20Z").getEpochSecond();

        Map<LocalDate, Long> result = EligibleTimeCalculator.splitEligibleSeconds(
                start, now, start, 300, UTC
        );

        assertEquals(10L, result.get(LocalDate.of(2026, 10, 22)));
        assertEquals(20L, result.get(LocalDate.of(2026, 10, 23)));
        assertEquals(30L, result.values().stream().mapToLong(Long::longValue).sum());
    }

    @Test
    void doesNotCreditTimeAfterAfkDeadline() {
        long start = Instant.parse("2026-10-22T23:58:00Z").getEpochSecond();
        long now = start + 420;

        Map<LocalDate, Long> result = EligibleTimeCalculator.splitEligibleSeconds(
                start, now, start, 300, UTC
        );

        assertEquals(120L, result.get(LocalDate.of(2026, 10, 22)));
        assertEquals(180L, result.get(LocalDate.of(2026, 10, 23)));
        assertEquals(300L, result.values().stream().mapToLong(Long::longValue).sum());
    }

    @Test
    void splitsAtMidnightInConfiguredTimezone() {
        ZoneId karachi = ZoneId.of("Asia/Karachi");
        long start = Instant.parse("2026-10-22T18:59:50Z").getEpochSecond();
        long now = Instant.parse("2026-10-22T19:00:20Z").getEpochSecond();

        Map<LocalDate, Long> result = EligibleTimeCalculator.splitEligibleSeconds(
                start, now, start, 300, karachi
        );

        assertEquals(10L, result.get(LocalDate.of(2026, 10, 22)));
        assertEquals(20L, result.get(LocalDate.of(2026, 10, 23)));
        assertEquals(30L, result.values().stream().mapToLong(Long::longValue).sum());
    }

    @Test
    void disablesAfkPauseWhenTimeoutIsZero() {
        long start = Instant.parse("2026-10-22T12:00:00Z").getEpochSecond();
        long now = start + 600L;

        Map<LocalDate, Long> result = EligibleTimeCalculator.splitEligibleSeconds(
                start, now, start, 0L, UTC
        );

        assertEquals(600L, result.get(LocalDate.of(2026, 10, 22)));
    }

    @Test
    void supportsSubThirtySecondAfkTimeouts() {
        long start = Instant.parse("2026-10-22T12:00:00Z").getEpochSecond();
        long now = start + 45L;

        Map<LocalDate, Long> result = EligibleTimeCalculator.splitEligibleSeconds(
                start, now, start, 10L, UTC
        );

        assertEquals(10L, result.get(LocalDate.of(2026, 10, 22)));
    }
}
