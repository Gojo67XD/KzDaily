
package com.kzdaily;

import java.time.LocalDate;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

public final class PlayerDailyData {

    private final UUID uuid;
    private String lastKnownName;
    private final Map<LocalDate, Long> dailySeconds = new TreeMap<>();

    public PlayerDailyData(UUID uuid, String lastKnownName) {
        this.uuid = uuid;
        this.lastKnownName = lastKnownName;
    }

    public UUID getUuid() {
        return uuid;
    }

    public synchronized String getLastKnownName() {
        return lastKnownName;
    }

    public synchronized void setLastKnownName(String name) {
        if (name != null && !name.isBlank()) {
            lastKnownName = name;
        }
    }

    public synchronized void addSeconds(LocalDate date, long seconds) {
        if (date == null || seconds <= 0) {
            return;
        }

        dailySeconds.merge(date, seconds, Long::sum);
    }

    public synchronized long getSeconds(LocalDate date) {
        if (date == null) {
            return 0L;
        }

        return dailySeconds.getOrDefault(date, 0L);
    }

    public synchronized Map<LocalDate, Long> getDailySecondsSnapshot() {
        return new TreeMap<>(dailySeconds);
    }

    public synchronized void loadDailySeconds(
            LocalDate date,
            long seconds
    ) {
        if (date != null && seconds >= 0) {
            dailySeconds.put(date, seconds);
        }
    }
}
