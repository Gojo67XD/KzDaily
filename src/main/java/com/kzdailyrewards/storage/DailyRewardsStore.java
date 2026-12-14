package com.kzdailyrewards.storage;

import com.kzdailyrewards.model.PlayerRecord;
import com.kzdailyrewards.model.PluginState;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.LocalDate;
import java.util.Collection;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Level;

public final class DailyRewardsStore {

    private final JavaPlugin plugin;
    private final File unifiedYamlFile;
    private final File legacyDailyYaml;
    private final File legacyRewardsYaml;
    private final ReentrantLock ioLock = new ReentrantLock();
    private final AtomicBoolean saveDirty = new AtomicBoolean(false);
    private final AtomicBoolean saveRunning = new AtomicBoolean(false);

    private final PluginState state = new PluginState();
    private DailyRewardsBackend backend;
    private StorageType storageType;
    private volatile boolean loaded;

    public DailyRewardsStore(JavaPlugin plugin) {
        this.plugin = plugin;
        this.unifiedYamlFile = new File(plugin.getDataFolder(), "kzdailyrewards-data.yml");
        this.legacyDailyYaml = new File(plugin.getDataFolder(), "data.yml");
        this.legacyRewardsYaml = new File(plugin.getDataFolder(), "streak-data.yml");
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

            if (storageType != StorageType.YAML
                    && loadedState.getPlayers().isEmpty()
                    && loadedState.getTrackingStartDate() == null
                    && (legacyDailyYaml.exists() || legacyRewardsYaml.exists() || unifiedYamlFile.exists())) {
                try {
                    YamlDailyRewardsStorage helper = new YamlDailyRewardsStorage(plugin, unifiedYamlFile);
                    if (legacyDailyYaml.exists()) {
                        YamlConfiguration dailyYaml = new YamlConfiguration();
                        dailyYaml.loadFromString(Files.readString(legacyDailyYaml.toPath(), StandardCharsets.UTF_8));
                        helper.mergeInto(dailyYaml, loadedState);
                    }
                    if (legacyRewardsYaml.exists()) {
                        YamlConfiguration rewardsYaml = new YamlConfiguration();
                        rewardsYaml.loadFromString(Files.readString(legacyRewardsYaml.toPath(), StandardCharsets.UTF_8));
                        helper.mergeInto(rewardsYaml, loadedState);
                    }
                    if (unifiedYamlFile.exists()) {
                        YamlConfiguration unifiedYaml = new YamlConfiguration();
                        unifiedYaml.loadFromString(Files.readString(unifiedYamlFile.toPath(), StandardCharsets.UTF_8));
                        helper.mergeInto(unifiedYaml, loadedState);
                    }
                    if (!loadedState.getPlayers().isEmpty() || loadedState.getTrackingStartDate() != null) {
                        for (PlayerRecord record : loadedState.getPlayers().values()) {
                            record.markDirty();
                        }
                        backend.save(loadedState);
                        plugin.getLogger().info(
                                "Migrated " + loadedState.getPlayers().size()
                                        + " player(s) from legacy YAML into " + storageType + "."
                        );
                    }
                } catch (Exception exception) {
                    plugin.getLogger().log(
                            Level.SEVERE,
                            "Failed to migrate legacy YAML data into " + storageType + ".",
                            exception
                    );
                    closeBackend();
                    return false;
                }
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
                plugin.getLogger().log(Level.WARNING, "Error while closing storage backend.", exception);
            }
            backend = null;
        }
    }
}
