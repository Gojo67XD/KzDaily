
package com.kzdaily;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Set;
import java.util.UUID;

/**
 * Public integration API for other plugins that need KzDaily data.
 */
public final class KzDailyAPI {

    private final long requiredDailySeconds;

    private final KzDailyPlugin plugin;

    KzDailyAPI(KzDailyPlugin plugin) {
    this.plugin = plugin;

    long requiredMinutes = Math.max(
            1,
            plugin.getConfig().getLong(
                    "required-daily-minutes",
                    10
            )
    );

    this.requiredDailySeconds = requiredMinutes * 60L;
}

    /**
     * Returns eligible playtime for a player on a specific calendar date.
     * The returned value includes eligible time accounted up to now.
     */
    public long getEligibleSeconds(UUID playerId, LocalDate date) {
        if (playerId == null || date == null) {
            return 0L;
        }

        return plugin.getTracker().getSeconds(playerId, date);
    }

    /**
     * Checks whether a player met the daily eligible-playtime requirement.
     */
    public boolean isQualified(UUID playerId, LocalDate date) {
        return getEligibleSeconds(playerId, date)
                >= requiredDailySeconds;
    }

    /**
     * Returns the required eligible seconds per calendar day.
     */
    public long getRequiredDailySeconds() {
        return requiredDailySeconds;
    }

    /**
     * Returns KzDaily's configured timezone.
     */
    public ZoneId getTimezone() {
        return plugin.getTracker().getZoneId();
    }

    /**
     * Returns UUIDs known to KzDaily's persistent data store.
     */
    public Set<UUID> getTrackedPlayers() {
        return plugin.getDataStore().getTrackedPlayerIds();
    }

    /**
     * Returns a player's last known name, or null if unknown.
     */
    public String getLastKnownName(UUID playerId) {
        if (playerId == null) {
            return null;
        }

        return plugin.getDataStore().getLastKnownName(playerId);
    }

    /**
 * Returns dates for which KzDaily has stored eligible-playtime records.
 */
public Set<LocalDate> getTrackedDates(UUID playerId) {
    if (playerId == null) {
        return Set.of();
    }

    return plugin.getDataStore().getTrackedDates(playerId);
}
}
