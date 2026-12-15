package com.kzdailyrewards.storage;

import com.kzdailyrewards.model.GuildRecord;
import com.kzdailyrewards.model.PlayerRecord;
import com.kzdailyrewards.model.PluginState;
import com.kzdailyrewards.model.QueuedReward;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.time.LocalDate;
import java.util.Collection;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Level;

public final class DailyRewardsStore {

    private static final String JVM_NODE_SUFFIX = UUID.randomUUID().toString().substring(0, 8);

    private final JavaPlugin plugin;
    private final File unifiedYamlFile;
    private final ReentrantLock ioLock = new ReentrantLock();
    private final AtomicBoolean saveDirty = new AtomicBoolean(false);
    private final AtomicBoolean saveRunning = new AtomicBoolean(false);

    private final PluginState state = new PluginState();
    private DailyRewardsBackend backend;
    private StorageType storageType;
    private volatile boolean loaded;
    private volatile String serverId = "node-" + JVM_NODE_SUFFIX;
    private volatile boolean syncOnJoinQuit = true;

    public DailyRewardsStore(JavaPlugin plugin) {
        this.plugin = plugin;
        this.unifiedYamlFile = new File(plugin.getDataFolder(), "kzdailyrewards-data.yml");
        reloadNetworkSettings();
    }

    public void reloadNetworkSettings() {
        String raw = plugin.getConfig().getString("network.server-id", "default");
        this.serverId = (raw == null || raw.isBlank() || raw.equalsIgnoreCase("default"))
                ? "node-" + JVM_NODE_SUFFIX
                : raw.trim();
        this.syncOnJoinQuit = plugin.getConfig().getBoolean("network.sync-on-join-quit", true);
    }

    public String getServerId() {
        return serverId;
    }

    public boolean isSyncOnJoinQuit() {
        return syncOnJoinQuit;
    }

    public boolean load() {
        ioLock.lock();
        try {
            String configuredType = plugin.getConfig().getString(
                    "database.active-db",
                    plugin.getConfig().getString(
                            "active-db",
                            plugin.getConfig().getString("database.type", "sqlite")
                    )
            );
            storageType = StorageType.fromString(configuredType);
            if (storageType == null) {
                plugin.getLogger().warning(
                        "Unknown database type '" + configuredType + "'. Falling back to sqlite."
                );
                storageType = StorageType.SQLITE;
            }

            backend = createBackend(storageType);

            PluginState loadedState;
            try {
                backend.init();
                loadedState = backend.load();
            } catch (Exception exception) {
                plugin.getLogger().log(
                        Level.SEVERE,
                        "Could not load KzDailyRewards data from " + storageType + ".",
                        exception
                );
                closeBackend();
                return false;
            }

            File activeDataFile = activeFileFor(storageType);
            try {
                LegacyDataMigrator.MigrationResult migration = LegacyDataMigrator.migrateIfNeeded(
                        plugin,
                        plugin.getDataFolder(),
                        storageType,
                        activeDataFile,
                        loadedState
                );
                if (migration.migratedAny()) {
                    backend.save(loadedState);
                    LegacyDataMigrator.writeMarker(plugin.getDataFolder(), migration);
                    plugin.getLogger().info(
                            "Migrated " + migration.playersImported() + " player(s) and "
                                    + migration.guildsImported() + " guild(s) from ["
                                    + String.join(", ", migration.sourcesUsed()) + "] into " + storageType + "."
                    );
                }
            } catch (Exception exception) {
                plugin.getLogger().log(
                        Level.SEVERE,
                        "Failed to migrate legacy data into " + storageType + ".",
                        exception
                );
                closeBackend();
                return false;
            }

            state.getPlayers().clear();
            state.getPlayers().putAll(loadedState.getPlayers());
            state.getGuilds().clear();
            state.getGuilds().putAll(loadedState.getGuilds());
            state.getOnlineDates().clear();
            state.getOnlineDates().addAll(loadedState.getOnlineDates());
            state.setTrackingStartDate(loadedState.getTrackingStartDate());
            state.setLastProcessedDate(loadedState.getLastProcessedDate());
            state.setLastGuildProcessedDate(loadedState.getLastGuildProcessedDate());
            loaded = true;

            plugin.getLogger().info(
                    "Loaded " + state.getPlayers().size() + " player(s) and "
                            + state.getGuilds().size() + " guild(s) from " + storageType + "."
            );
            return true;
        } finally {
            ioLock.unlock();
        }
    }

    private DailyRewardsBackend createBackend(StorageType type) {
        if (type == StorageType.YAML) {
            return new YamlDailyRewardsStorage(plugin, unifiedYamlFile);
        }
        if (type == StorageType.MONGODB) {
            return new MongoDailyRewardsStorage(plugin);
        }
        return new SqlDailyRewardsStorage(plugin, type);
    }

    public PluginState getState() {
        return state;
    }

    public boolean isLoaded() {
        return loaded;
    }

    public StorageType getStorageType() {
        return storageType;
    }

    public PlayerRecord getOrCreate(UUID uuid, String playerName) {
        PlayerRecord record = state.getPlayers().computeIfAbsent(
                uuid,
                key -> {
                    PlayerRecord created = new PlayerRecord(key, playerName);
                    created.markDirty();
                    return created;
                }
        );
        record.setName(playerName);
        return record;
    }

    public PlayerRecord get(UUID uuid) {
        return state.getPlayers().get(uuid);
    }

    public com.kzdailyrewards.model.GuildRecord getOrCreateGuild(long guildId, String guildName) {
        com.kzdailyrewards.model.GuildRecord record = state.getGuilds().computeIfAbsent(
                guildId,
                id -> {
                    com.kzdailyrewards.model.GuildRecord created = new com.kzdailyrewards.model.GuildRecord(id, guildName);
                    created.markDirty();
                    return created;
                }
        );
        record.setName(guildName);
        return record;
    }

    public com.kzdailyrewards.model.GuildRecord getGuild(long guildId) {
        return state.getGuilds().get(guildId);
    }

    public long getSeconds(UUID uuid, LocalDate date) {
        PlayerRecord record = state.getPlayers().get(uuid);
        return record == null ? 0L : record.getSeconds(date);
    }

    public Set<UUID> getTrackedPlayerIds() {
        return Set.copyOf(state.getPlayers().keySet());
    }

    public Collection<PlayerRecord> getAllRecords() {
        return state.getPlayers().values();
    }

    public String getLastKnownName(UUID uuid) {
        PlayerRecord record = state.getPlayers().get(uuid);
        if (record == null || record.getName().isBlank()) {
            return null;
        }
        return record.getName();
    }

    public Set<LocalDate> getTrackedDates(UUID uuid) {
        PlayerRecord record = state.getPlayers().get(uuid);
        return record == null ? Set.of() : record.getTrackedDatesSnapshot();
    }

    public void saveAsync() {
        if (!plugin.isEnabled()) {
            return;
        }
        saveDirty.set(true);
        if (!saveRunning.compareAndSet(false, true)) {
            return;
        }

        plugin.getServer().getAsyncScheduler().runNow(plugin, task -> {
            try {
                while (saveDirty.getAndSet(false) && plugin.isEnabled()) {
                    save();
                }
            } finally {
                saveRunning.set(false);
                if (saveDirty.get() && plugin.isEnabled()) {
                    saveAsync();
                }
            }
        });
    }

    public boolean save() {
        ioLock.lock();
        try {
            if (backend == null) {
                return false;
            }
            backend.save(state);
            return true;
        } catch (Exception exception) {
            plugin.getLogger().log(
                    Level.SEVERE,
                    "Could not save KzDailyRewards data to " + storageType + ".",
                    exception
            );
            return false;
        } finally {
            ioLock.unlock();
        }
    }

    public PlayerRecord reloadPlayer(UUID uuid) {
        if (uuid == null) {
            return null;
        }
        ioLock.lock();
        try {
            if (backend == null) {
                return state.getPlayers().get(uuid);
            }
            var remoteOpt = backend.loadPlayer(uuid);
            if (remoteOpt.isEmpty()) {
                return state.getPlayers().get(uuid);
            }
            return mergeLoadedPlayer(remoteOpt.get());
        } catch (Exception exception) {
            plugin.getLogger().log(Level.WARNING, "Failed reloading player " + uuid + " from " + storageType + ".", exception);
            return state.getPlayers().get(uuid);
        } finally {
            ioLock.unlock();
        }
    }

    public PlayerRecord findOrReloadPlayerByName(String name) {
        if (name == null || name.isBlank()) {
            return null;
        }
        String trimmed = name.trim();
        ioLock.lock();
        try {
            if (backend != null) {
                var remoteOpt = backend.findPlayerByName(trimmed);
                if (remoteOpt.isPresent()) {
                    return mergeLoadedPlayer(remoteOpt.get());
                }
            }
            for (PlayerRecord local : state.getPlayers().values()) {
                if (!local.getName().isBlank() && local.getName().equalsIgnoreCase(trimmed)) {
                    return local;
                }
            }
            return null;
        } catch (Exception exception) {
            plugin.getLogger().log(Level.WARNING, "Failed looking up player " + trimmed + " from " + storageType + ".", exception);
            return findLocalPlayerByName(trimmed);
        } finally {
            ioLock.unlock();
        }
    }

    private PlayerRecord findLocalPlayerByName(String trimmed) {
        for (PlayerRecord local : state.getPlayers().values()) {
            if (!local.getName().isBlank() && local.getName().equalsIgnoreCase(trimmed)) {
                return local;
            }
        }
        return null;
    }

    private PlayerRecord mergeLoadedPlayer(PlayerRecord remote) {
        PlayerRecord local = state.getPlayers().get(remote.getUuid());
        if (local == null) {
            state.getPlayers().put(remote.getUuid(), remote);
            return remote;
        }
        local.applyRemoteSnapshot(remote);
        return local;
    }

    public GuildRecord reloadGuild(long guildId) {
        if (guildId <= 0L) {
            return null;
        }
        ioLock.lock();
        try {
            if (backend == null) {
                return state.getGuilds().get(guildId);
            }
            var remoteOpt = backend.loadGuild(guildId);
            if (remoteOpt.isEmpty()) {
                return state.getGuilds().get(guildId);
            }
            GuildRecord remote = remoteOpt.get();
            GuildRecord local = state.getGuilds().get(guildId);
            if (local == null) {
                state.getGuilds().put(guildId, remote);
                return remote;
            }
            local.applyRemoteSnapshot(remote);
            return local;
        } catch (Exception exception) {
            plugin.getLogger().log(Level.WARNING, "Failed reloading guild #" + guildId + " from " + storageType + ".", exception);
            return state.getGuilds().get(guildId);
        } finally {
            ioLock.unlock();
        }
    }

    public boolean refreshStateFromBackend() {
        ioLock.lock();
        try {
            if (backend == null) {
                return false;
            }
            PluginState remote = backend.load();
            state.applyRemote(remote);
            return true;
        } catch (Exception exception) {
            plugin.getLogger().log(Level.WARNING, "Failed refreshing KzDailyRewards state from " + storageType + ".", exception);
            return false;
        } finally {
            ioLock.unlock();
        }
    }

    public void savePlayerAsync(UUID uuid) {
        if (!plugin.isEnabled() || uuid == null) {
            return;
        }
        plugin.getServer().getAsyncScheduler().runNow(plugin, task -> savePlayerNow(uuid));
    }

    public boolean savePlayerNow(UUID uuid) {
        if (uuid == null) {
            return false;
        }
        ioLock.lock();
        try {
            if (backend == null) {
                return false;
            }
            PlayerRecord record = state.getPlayers().get(uuid);
            if (record == null) {
                return true;
            }
            backend.savePlayer(record, state);
            return true;
        } catch (Exception exception) {
            plugin.getLogger().log(Level.SEVERE, "Could not save player " + uuid + " to " + storageType + ".", exception);
            return false;
        } finally {
            ioLock.unlock();
        }
    }

    public boolean saveGuildNow(long guildId) {
        ioLock.lock();
        try {
            if (backend == null) {
                return false;
            }
            GuildRecord record = state.getGuilds().get(guildId);
            if (record == null) {
                return true;
            }
            backend.saveGuild(record);
            return true;
        } catch (Exception exception) {
            plugin.getLogger().log(Level.SEVERE, "Could not save guild #" + guildId + " to " + storageType + ".", exception);
            return false;
        } finally {
            ioLock.unlock();
        }
    }

    public boolean tryClaimLock(String lockKey) {
        if (backend == null) {
            return false;
        }
        try {
            return backend.tryClaimLock(lockKey, serverId);
        } catch (Exception exception) {
            plugin.getLogger().log(Level.SEVERE, "Failed acquiring distributed claim lock " + lockKey + ".", exception);
            return false;
        }
    }

    public boolean tryAcquireLease(String leaseKey, long ttlMillis) {
        if (backend == null) {
            return false;
        }
        try {
            return backend.tryAcquireLease(leaseKey, serverId, ttlMillis);
        } catch (Exception exception) {
            plugin.getLogger().log(Level.WARNING, "Failed acquiring distributed lease " + leaseKey + ".", exception);
            return false;
        }
    }

    public void releaseLease(String leaseKey) {
        if (backend == null) {
            return;
        }
        try {
            backend.releaseLease(leaseKey, serverId);
        } catch (Exception exception) {
            plugin.getLogger().log(Level.WARNING, "Failed releasing distributed lease " + leaseKey + ".", exception);
        }
    }

    public void deleteClaimLock(String lockKey) {
        if (backend == null) {
            return;
        }
        try {
            backend.deleteClaimLock(lockKey);
        } catch (Exception exception) {
            plugin.getLogger().log(Level.WARNING, "Failed deleting distributed claim lock " + lockKey + ".", exception);
        }
    }

    public boolean tryConsumeQueuedReward(UUID uuid, String claimId) {
        ioLock.lock();
        try {
            if (backend == null) {
                return false;
            }
            boolean won = backend.tryConsumeQueuedReward(uuid, claimId);
            PlayerRecord local = state.getPlayers().get(uuid);
            if (local != null) {
                local.removeQueuedReward(claimId);
            }
            return won;
        } catch (Exception exception) {
            plugin.getLogger().log(Level.SEVERE, "Failed consuming queued reward " + claimId + ".", exception);
            return false;
        } finally {
            ioLock.unlock();
        }
    }

    public void enqueueQueuedReward(UUID uuid, String playerName, QueuedReward reward) {
        ioLock.lock();
        try {
            if (backend == null) {
                return;
            }
            backend.enqueueQueuedReward(uuid, playerName, reward);
        } catch (Exception exception) {
            plugin.getLogger().log(Level.SEVERE, "Failed queuing reward " + reward.claimId() + " for " + uuid + ".", exception);
        } finally {
            ioLock.unlock();
        }
    }

    public void close() {
        ioLock.lock();
        try {
            closeBackend();
        } finally {
            ioLock.unlock();
        }
    }

    private File activeFileFor(StorageType type) {
        if (type == StorageType.YAML) {
            return unifiedYamlFile;
        }
        if (type == StorageType.SQLITE) {
            String sqliteName = plugin.getConfig().getString("database.sqlite.file", "kzdailyrewards.db");
            return new File(plugin.getDataFolder(), sqliteName);
        }
        return null;
    }

    private void closeBackend() {
        if (backend != null) {
            try {
                backend.close();
            } catch (RuntimeException exception) {
                plugin.getLogger().log(Level.WARNING, "Error while closing storage backend.", exception);
            }
            backend = null;
        }
    }
}
