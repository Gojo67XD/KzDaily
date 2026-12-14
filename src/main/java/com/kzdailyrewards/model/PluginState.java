package com.kzdailyrewards.model;

import java.time.LocalDate;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public final class PluginState {

    private final Map<UUID, PlayerRecord> players = new ConcurrentHashMap<>();
    private final Map<Long, GuildRecord> guilds = new ConcurrentHashMap<>();
    private final Set<LocalDate> onlineDates = ConcurrentHashMap.newKeySet();

    private volatile LocalDate trackingStartDate;
    private volatile LocalDate lastProcessedDate;
    private volatile LocalDate lastGuildProcessedDate;

    public Map<UUID, PlayerRecord> getPlayers() {
        return players;
    }

    public Map<Long, GuildRecord> getGuilds() {
        return guilds;
    }

    public Set<LocalDate> getOnlineDates() {
        return onlineDates;
    }

    public LocalDate getTrackingStartDate() {
        return trackingStartDate;
    }

    public void setTrackingStartDate(LocalDate trackingStartDate) {
        this.trackingStartDate = trackingStartDate;
    }

    public LocalDate getLastProcessedDate() {
        return lastProcessedDate;
    }

    public void setLastProcessedDate(LocalDate lastProcessedDate) {
        this.lastProcessedDate = lastProcessedDate;
    }

    public LocalDate getLastGuildProcessedDate() {
        return lastGuildProcessedDate;
    }

    public void setLastGuildProcessedDate(LocalDate lastGuildProcessedDate) {
        this.lastGuildProcessedDate = lastGuildProcessedDate;
    }
}
