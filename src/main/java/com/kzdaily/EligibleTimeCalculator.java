
package com.kzdaily;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Map;
import java.util.TreeMap;

final class EligibleTimeCalculator {

    private EligibleTimeCalculator() {
    }

    static Map<LocalDate, Long> splitEligibleSeconds(
            long startSecond,
            long nowSecond,
            long lastActivitySecond,
            long afkTimeoutSeconds,
            ZoneId zone
    ) {
        Map<LocalDate, Long> result = new TreeMap<>();

        long afkDeadline = lastActivitySecond + afkTimeoutSeconds;
        long creditUntil = Math.min(nowSecond, afkDeadline);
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
