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

    /**
     * Applies authoritative state reloaded from the shared backend while preserving local unsaved playtime deltas.
     */
    public void applyRemote(PluginState remote) {
        if (remote == null) {
            return;
        }
        this.trackingStartDate = remote.getTrackingStartDate();
        this.lastProcessedDate = remote.getLastProcessedDate();
        this.lastGuildProcessedDate = remote.getLastGuildProcessedDate();
        this.onlineDates.addAll(remote.getOnlineDates());

        for (Map.Entry<UUID, PlayerRecord> entry : remote.getPlayers().entrySet()) {
            PlayerRecord local = this.players.get(entry.getKey());
            if (local == null) {
                this.players.put(entry.getKey(), entry.getValue());
            } else {
                local.applyRemoteSnapshot(entry.getValue());
            }
        }

        for (Map.Entry<Long, GuildRecord> entry : remote.getGuilds().entrySet()) {
            GuildRecord local = this.guilds.get(entry.getKey());
            if (local == null) {
                this.guilds.put(entry.getKey(), entry.getValue());
            } else {
                local.applyRemoteSnapshot(entry.getValue());
            }
        }
    }
}
