package com.kzdaily;

import com.kzdaily.storage.DailyStorageBackend;
import com.kzdaily.storage.MongoDailyStorage;
import com.kzdaily.storage.SqlDailyStorage;
import com.kzdaily.storage.StorageType;
import com.kzdaily.storage.YamlDailyStorage;

import java.io.File;
import java.time.LocalDate;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Level;

public final class DailyDataStore {

    private final KzDailyPlugin plugin;
    private final File legacyYamlFile;
    private final ReentrantLock ioLock = new ReentrantLock();
    private final AtomicBoolean saveDirty = new AtomicBoolean(false);
    private final AtomicBoolean saveRunning = new AtomicBoolean(false);

    private final Map<UUID, PlayerDailyData> players =
            new ConcurrentHashMap<>();

    private DailyStorageBackend backend;
    private StorageType storageType;

    public DailyDataStore(KzDailyPlugin plugin) {
        this.plugin = plugin;
        this.legacyYamlFile = new File(plugin.getDataFolder(), "data.yml");
    }

    public boolean load() {
        ioLock.lock();
        try {
            return loadInternal();
        } finally {
            ioLock.unlock();
        }
    }

    private boolean loadInternal() {
        players.clear();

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

        try {
            backend.init();
            backend.loadAll(players);
        } catch (Exception exception) {
            plugin.getLogger().log(
                    Level.SEVERE,
                    "Could not initialize or load from " + storageType + " storage.",
                    exception
            );
            closeBackend();
            return false;
        }

        if (storageType != StorageType.YAML
                && players.isEmpty()
                && legacyYamlFile.exists()) {
            YamlDailyStorage yaml = new YamlDailyStorage(plugin, legacyYamlFile);
            yaml.loadAll(players);

            if (!players.isEmpty()) {
                for (PlayerDailyData player : players.values()) {
                    player.markDirty();
                }

                try {
                    backend.save(players.values());
                    plugin.getLogger().info(
                            "Migrated " + players.size() + " player(s) from data.yml to "
                                    + storageType + "."
                    );
                } catch (Exception exception) {
                    plugin.getLogger().log(
                            Level.SEVERE,
                            "Failed to migrate data.yml into " + storageType + ".",
                            exception
                    );
                    closeBackend();
                    return false;
                }
            }
        }

        if (players.isEmpty()) {
            plugin.getLogger().info(
                    "No existing player data found (" + storageType + "). Starting fresh."
            );
        } else {
            plugin.getLogger().info(
                    "Loaded data for " + players.size() + " player(s) from "
                            + storageType + "."
            );
        }

        return true;
    }

    private DailyStorageBackend createBackend(StorageType type) {
        if (type == StorageType.YAML) {
            return new YamlDailyStorage(plugin, legacyYamlFile);
        }
        if (type == StorageType.MONGODB) {
            return new MongoDailyStorage(plugin);
        }
        return new SqlDailyStorage(plugin, type);
    }

    public PlayerDailyData getOrCreate(UUID uuid, String playerName) {
        PlayerDailyData playerData = players.computeIfAbsent(
                uuid,
                key -> {
                    PlayerDailyData created = new PlayerDailyData(key, playerName);
                    created.markDirty();
                    return created;
                }
        );

        playerData.setLastKnownName(playerName);
        return playerData;
    }

    public PlayerDailyData get(UUID uuid) {
        return players.get(uuid);
    }

    public long getSeconds(UUID uuid, LocalDate date) {
        PlayerDailyData playerData = players.get(uuid);

        if (playerData == null) {
            return 0L;
        }

        return playerData.getSeconds(date);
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

    public void save() {
        ioLock.lock();
        try {
            if (backend == null) {
                return;
            }
            backend.save(players.values());
        } catch (Exception exception) {
            plugin.getLogger().log(
                    Level.SEVERE,
                    "Could not save daily player data.",
                    exception
            );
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

    private void closeBackend() {
        if (backend != null) {
            try {
                backend.close();
            } catch (RuntimeException exception) {
                plugin.getLogger().log(
                        Level.WARNING,
                        "Error while closing storage backend.",
                        exception
                );
            }
            backend = null;
        }
    }

    public Set<UUID> getTrackedPlayerIds() {
        return Set.copyOf(players.keySet());
    }

    public String getLastKnownName(UUID uuid) {
        PlayerDailyData playerData = players.get(uuid);

        if (playerData == null) {
            return null;
        }

        return playerData.getLastKnownName();
    }

    public Set<LocalDate> getTrackedDates(UUID uuid) {
        PlayerDailyData playerData = players.get(uuid);

        if (playerData == null) {
            return Set.of();
        }

        return Set.copyOf(
                playerData.getDailySecondsSnapshot().keySet()
        );
    }
}
