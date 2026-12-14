
package com.kzdaily;

import java.time.LocalDate;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.HashSet;
import java.util.Set;

public final class PlayerDailyData {

    private final UUID uuid;
    private String lastKnownName;
    private final Map<LocalDate, Long> dailySeconds = new TreeMap<>();
    private final Set<LocalDate> qualificationNotificationsSent =
            new HashSet<>();
    private long changeVersion;
    private long savedVersion;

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
        if (name != null && !name.isBlank() && !name.equals(lastKnownName)) {
            lastKnownName = name;
            changeVersion++;
        }
    }

    public synchronized void addSeconds(LocalDate date, long seconds) {
        if (date == null || seconds <= 0) {
            return;
        }

        dailySeconds.merge(date, seconds, Long::sum);
        changeVersion++;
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

    public synchronized boolean hasQualificationNotificationSent(
            LocalDate date
    ) {
        return qualificationNotificationsSent.contains(date);
    }

    public synchronized boolean markQualificationNotificationSent(
            LocalDate date
    ) {
        if (date == null) {
            return false;
        }

        boolean added = qualificationNotificationsSent.add(date);
        if (added) {
            changeVersion++;
        }
        return added;
    }

    public synchronized Set<LocalDate>
    getQualificationNotificationsSnapshot() {
        return Set.copyOf(qualificationNotificationsSent);
    }

    public synchronized void loadQualificationNotification(
            LocalDate date
    ) {
        if (date != null) {
            qualificationNotificationsSent.add(date);
        }
    }

    public synchronized boolean isDirty() {
        return changeVersion != savedVersion;
    }

    public synchronized void markDirty() {
        changeVersion++;
    }

    public synchronized void markSaved(long version) {
        savedVersion = version;
    }

    public synchronized Snapshot snapshot() {
        return new Snapshot(
                uuid,
                lastKnownName,
                new TreeMap<>(dailySeconds),
                Set.copyOf(qualificationNotificationsSent),
                changeVersion
        );
    }

    public record Snapshot(
            UUID uuid,
            String lastKnownName,
            Map<LocalDate, Long> dailySeconds,
            Set<LocalDate> qualificationNotifications,
            long version
    ) {
    }
}
