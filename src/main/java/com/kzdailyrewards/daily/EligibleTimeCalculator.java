package com.kzdailyrewards.daily;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Map;
import java.util.TreeMap;

public final class EligibleTimeCalculator {

    private EligibleTimeCalculator() {
    }

    public static Map<LocalDate, Long> splitEligibleSeconds(
            long startSecond,
            long nowSecond,
            long lastActivitySecond,
            long afkTimeoutSeconds,
            ZoneId zone
    ) {
        Map<LocalDate, Long> result = new TreeMap<>();

        long creditUntil = afkTimeoutSeconds <= 0L
                ? nowSecond
                : Math.min(nowSecond, lastActivitySecond + afkTimeoutSeconds);
        long cursor = startSecond;

        while (cursor < creditUntil) {
            LocalDate date = Instant.ofEpochSecond(cursor)
                    .atZone(zone)
                    .toLocalDate();

            long nextMidnight = date.plusDays(1)
                    .atStartOfDay(zone)
                    .toEpochSecond();

            long segmentEnd = Math.min(creditUntil, nextMidnight);
            long seconds = segmentEnd - cursor;

            if (seconds > 0) {
                result.merge(date, seconds, Long::sum);
            }

            cursor = segmentEnd;
        }

        return result;
    }
}
