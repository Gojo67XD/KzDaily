package com.kzdailyrewards.storage;

import com.kzdailyrewards.model.DeliveryAction;
import com.kzdailyrewards.model.DeliveryStatus;
import com.kzdailyrewards.model.DistributionStatus;
import com.kzdailyrewards.model.GuildDistribution;
import com.kzdailyrewards.model.GuildGlobalAction;
import com.kzdailyrewards.model.GuildRecipientDelivery;
import com.kzdailyrewards.model.GuildRecord;
import com.kzdailyrewards.model.PlayerRecord;
import com.kzdailyrewards.model.PluginState;
import com.kzdailyrewards.model.QueuedReward;
import com.kzdailyrewards.model.RewardDelivery;
import com.kzdailyrewards.rewards.DeliveryMetrics;
import org.bukkit.plugin.Plugin;

import java.io.File;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Level;

public final class DailyRewardsStore {

    private static final String JVM_NODE_SUFFIX = UUID.randomUUID().toString().substring(0, 8);

    private final Plugin plugin;
    private final File unifiedYamlFile;
    private final ReentrantLock ioLock = new ReentrantLock();
    private final AtomicBoolean saveDirty = new AtomicBoolean(false);
    private final AtomicBoolean saveRunning = new AtomicBoolean(false);
    private final DeliveryMetrics metrics = new DeliveryMetrics();

    private final PluginState state = new PluginState();
    private DailyRewardsBackend backend;
    private volatile LockingCapability lastLockingCapability = LockingCapability.SINGLE_PROCESS_ONLY;
    private StorageType storageType;
    private volatile boolean loaded;
    private volatile String serverId = "node-" + JVM_NODE_SUFFIX;
    private volatile boolean syncOnJoinQuit = true;
    private volatile boolean multiServerEnabled = false;

    public DailyRewardsStore(Plugin plugin) {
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
        this.multiServerEnabled = plugin.getConfig().getBoolean("network.multi-server", false);
    }

    public String getServerId() {
        return serverId;
    }

    public boolean isSyncOnJoinQuit() {
        return syncOnJoinQuit;
    }

    public boolean isMultiServerEnabled() {
        return multiServerEnabled;
    }

    public DeliveryMetrics getMetrics() {
        return metrics;
    }

    public LockingCapability getLockingCapability() {
        return backend == null ? lastLockingCapability : backend.getLockingCapability();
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
            lastLockingCapability = backend.getLockingCapability();

            PluginState loadedState;
            try {
                backend.init();
                LockingCapability capability = backend.getLockingCapability();
                if (multiServerEnabled && !capability.supportsAtomicLeases()) {
                    throw new IllegalStateException(
                            "Storage backend " + storageType + " (" + capability + ") cannot safely run with network.multi-server=true: "
                                    + capability.getDescription()
                    );
                }
                if (multiServerEnabled && capability == LockingCapability.LOCAL_HOST_SQLITE) {
                    plugin.getLogger().warning(
                            "[Storage] SQLite WAL is active with network.multi-server=true. Ensure all JVMs run on the same host local filesystem (never over NFS/SMB)."
                    );
                }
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
            loaded = true;

            plugin.getLogger().info(
                    "Loaded " + state.getPlayers().size() + " player(s) and "
                            + state.getGuilds().size() + " guild(s) from " + storageType
                            + " [locking=" + backend.getLockingCapability() + "]."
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
                key -> new PlayerRecord(key, playerName)
        );
        record.setName(playerName);
        return record;
    }

    public PlayerRecord get(UUID uuid) {
        return state.getPlayers().get(uuid);
    }

    public GuildRecord getOrCreateGuild(long guildId, String guildName) {
        GuildRecord record = state.getGuilds().computeIfAbsent(
                guildId,
                id -> {
                    GuildRecord created = new GuildRecord(id, guildName);
                    created.markDirty();
                    return created;
                }
        );
        record.setName(guildName);
        return record;
    }

    public GuildRecord getGuild(long guildId) {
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
            return findLocalPlayerByName(trimmed);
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

    public boolean saveGuildWithFencing(long guildId, LeaseResult lease) {
        ioLock.lock();
        try {
            if (backend == null) {
                return false;
            }
            GuildRecord record = state.getGuilds().get(guildId);
            if (record == null) {
                return true;
            }
            return backend.saveGuildWithFencing(record, lease);
        } catch (Exception exception) {
            plugin.getLogger().log(Level.SEVERE, "Could not save fenced guild #" + guildId + " to " + storageType + ".", exception);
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
        return tryAcquireLeaseResult(leaseKey, ttlMillis).acquired();
    }

    public LeaseResult tryAcquireLeaseResult(String leaseKey, long ttlMillis) {
        if (backend == null) {
            return LeaseResult.failed(leaseKey);
        }
        try {
            return backend.tryAcquireLeaseResult(leaseKey, serverId, ttlMillis);
        } catch (Exception exception) {
            plugin.getLogger().log(Level.WARNING, "Failed acquiring distributed lease " + leaseKey + ".", exception);
            return LeaseResult.failed(leaseKey);
        }
    }

    public boolean renewLease(LeaseResult lease, long ttlMillis) {
        if (backend == null || lease == null || !lease.acquired()) {
            return false;
        }
        try {
            return backend.renewLease(lease, ttlMillis);
        } catch (Exception exception) {
            plugin.getLogger().log(Level.WARNING, "Failed renewing lease " + lease.lockKey() + ".", exception);
            return false;
        }
    }

    public boolean validateLease(LeaseResult lease) {
        if (backend == null || lease == null || !lease.acquired()) {
            return false;
        }
        try {
            return backend.validateLease(lease);
        } catch (Exception exception) {
            plugin.getLogger().log(Level.WARNING, "Failed validating lease " + lease.lockKey() + ".", exception);
            return false;
        }
    }

    public void releaseLease(LeaseResult lease) {
        if (backend == null || lease == null || !lease.acquired()) {
            return;
        }
        try {
            backend.releaseLease(lease);
        } catch (Exception exception) {
            plugin.getLogger().log(Level.WARNING, "Failed releasing lease " + lease.lockKey() + ".", exception);
        }
    }

    public void completeLease(LeaseResult lease) {
        if (backend == null || lease == null || !lease.acquired()) {
            return;
        }
        try {
            backend.completeLease(lease);
        } catch (Exception exception) {
            plugin.getLogger().log(Level.WARNING, "Failed completing lease " + lease.lockKey() + ".", exception);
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

    public long cleanupClaimLocks(int completedRetentionDays, int expiredRetentionDays) {
        if (backend == null) {
            return 0L;
        }
        long now = System.currentTimeMillis();
        long completedCutoff = now - TimeUnit.DAYS.toMillis(Math.max(1, completedRetentionDays));
        long expiredCutoff = now - TimeUnit.DAYS.toMillis(Math.max(1, expiredRetentionDays));
        try {
            long removed = backend.cleanupClaimLocks(completedCutoff, expiredCutoff);
            metrics.recordClaimLocksCleaned(removed);
            return removed;
        } catch (Exception exception) {
            plugin.getLogger().log(Level.WARNING, "Failed cleaning up expired/completed claim locks.", exception);
            return 0L;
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

    public QueueResult enqueueQueuedReward(UUID uuid, String playerName, QueuedReward reward) {
        if (uuid == null || reward == null) {
            metrics.recordQueuePersistenceError();
            return QueueResult.storageError("", "Missing player UUID or queued reward payload.");
        }
        return enqueueDelivery(RewardDelivery.fromQueuedReward(uuid, playerName, reward));
    }

    public QueueResult enqueueDelivery(RewardDelivery delivery) {
        if (delivery == null) {
            metrics.recordQueuePersistenceError();
            return QueueResult.storageError("", "Null delivery payload.");
        }
        ioLock.lock();
        try {
            if (backend == null) {
                metrics.recordQueuePersistenceError();
                return QueueResult.storageError(delivery.deliveryId(), "Storage backend is not initialized.");
            }
            QueueResult result = backend.enqueueDelivery(delivery);
            if (result.isSuccess()) {
                metrics.recordDeliveryCreated();
                PlayerRecord local = state.getPlayers().get(delivery.playerUuid());
                if (local != null && delivery.status().isPendingForPlayer()) {
                    local.addQueuedReward(delivery.toQueuedReward());
                    // Sync pendingEnqueueIds off since enqueueDelivery already persisted it atomically.
                    local.markSaved(local.snapshot().version(), Map.of(), Set.of(delivery.deliveryId()), false);
                }
            } else if (result.isAlreadyExists()) {
                metrics.recordDuplicateEnqueueHit();
            } else {
                metrics.recordQueuePersistenceError();
            }
            return result;
        } catch (Exception exception) {
            metrics.recordQueuePersistenceError();
            plugin.getLogger().log(Level.SEVERE,
                    "Failed persisting delivery delivery_id=" + delivery.deliveryId() + " player_uuid=" + delivery.playerUuid(),
                    exception);
            return QueueResult.storageError(delivery.deliveryId(), exception.getClass().getSimpleName());
        } finally {
            ioLock.unlock();
        }
    }

    public Optional<RewardDelivery> loadDelivery(String deliveryId) {
        if (backend == null || deliveryId == null || deliveryId.isBlank()) {
            return Optional.empty();
        }
        try {
            return backend.loadDelivery(deliveryId);
        } catch (Exception exception) {
            plugin.getLogger().log(Level.WARNING, "Failed loading delivery_id=" + deliveryId, exception);
            return Optional.empty();
        }
    }

    public List<RewardDelivery> findDeliveriesForPlayer(UUID uuid, Set<DeliveryStatus> statuses) {
        if (backend == null || uuid == null) {
            return List.of();
        }
        try {
            return backend.findDeliveriesForPlayer(uuid, statuses);
        } catch (Exception exception) {
            plugin.getLogger().log(Level.WARNING, "Failed querying deliveries for player_uuid=" + uuid, exception);
            return List.of();
        }
    }

    public List<RewardDelivery> findRecoverableDeliveries(long nowMillis, int limit) {
        if (backend == null) {
            return List.of();
        }
        try {
            return backend.findRecoverableDeliveries(nowMillis, limit);
        } catch (Exception exception) {
            plugin.getLogger().log(Level.WARNING, "Failed querying recoverable deliveries.", exception);
            return List.of();
        }
    }

    public Optional<RewardDelivery> tryClaimDelivery(String deliveryId, long leaseDurationMillis) {
        if (backend == null || deliveryId == null || deliveryId.isBlank()) {
            return Optional.empty();
        }
        try {
            return backend.tryClaimDelivery(deliveryId, serverId, leaseDurationMillis);
        } catch (Exception exception) {
            plugin.getLogger().log(Level.WARNING, "Failed claiming delivery_id=" + deliveryId, exception);
            return Optional.empty();
        }
    }

    public boolean updateDeliveryAction(String deliveryId, long expectedFencingToken, DeliveryAction action) {
        if (backend == null) {
            return false;
        }
        try {
            return backend.updateDeliveryAction(deliveryId, expectedFencingToken, action);
        } catch (Exception exception) {
            plugin.getLogger().log(Level.SEVERE,
                    "Failed updating delivery action action_id=" + (action == null ? "" : action.actionId())
                            + " delivery_id=" + deliveryId,
                    exception);
            return false;
        }
    }

    public boolean updateDeliveryState(
            String deliveryId,
            long expectedFencingToken,
            DeliveryStatus expectedCurrent,
            DeliveryStatus nextStatus,
            int attemptCount,
            long nextRetryAt,
            String processingServer,
            long leaseExpiresAt,
            String lastError,
            long completedAt
    ) {
        if (backend == null) {
            return false;
        }
        try {
            boolean ok = backend.updateDeliveryState(
                    deliveryId, expectedFencingToken, expectedCurrent, nextStatus, attemptCount,
                    nextRetryAt, processingServer, leaseExpiresAt, lastError, completedAt
            );
            if (ok && nextStatus == DeliveryStatus.COMPLETED) {
                backend.loadDelivery(deliveryId).ifPresent(d -> {
                    PlayerRecord local = state.getPlayers().get(d.playerUuid());
                    if (local != null) {
                        local.removeQueuedReward(deliveryId);
                    }
                });
            }
            return ok;
        } catch (Exception exception) {
            plugin.getLogger().log(Level.SEVERE, "Failed transitioning delivery_id=" + deliveryId + " to " + nextStatus, exception);
            return false;
        }
    }

    public boolean releaseDeliveryLease(
            String deliveryId,
            long expectedFencingToken,
            DeliveryStatus nextStatus,
            int attemptCount,
            long nextRetryAt,
            String lastError
    ) {
        if (backend == null) {
            return false;
        }
        try {
            return backend.releaseDeliveryLease(deliveryId, serverId, expectedFencingToken, nextStatus, attemptCount, nextRetryAt, lastError);
        } catch (Exception exception) {
            plugin.getLogger().log(Level.SEVERE, "Failed releasing delivery lease delivery_id=" + deliveryId, exception);
            return false;
        }
    }

    public boolean adminRecoverDelivery(String deliveryId, String operator) {
        if (backend == null) {
            return false;
        }
        try {
            return backend.adminRecoverDelivery(deliveryId, operator);
        } catch (Exception exception) {
            plugin.getLogger().log(Level.SEVERE, "Failed admin recovery for delivery_id=" + deliveryId, exception);
            return false;
        }
    }

    public boolean adminCancelDelivery(String deliveryId, String operator, String reason) {
        if (backend == null) {
            return false;
        }
        try {
            return backend.adminCancelDelivery(deliveryId, operator, reason);
        } catch (Exception exception) {
            plugin.getLogger().log(Level.SEVERE, "Failed admin cancel for delivery_id=" + deliveryId, exception);
            return false;
        }
    }

    public Map<DeliveryStatus, Long> countDeliveriesByStatus() {
        if (backend == null) {
            return Map.of();
        }
        try {
            return backend.countDeliveriesByStatus();
        } catch (Exception exception) {
            plugin.getLogger().log(Level.WARNING, "Failed counting deliveries by status.", exception);
            return Map.of();
        }
    }

    public boolean hasIdempotencyKey(String key) {
        if (backend == null || key == null || key.isBlank()) {
            return false;
        }
        try {
            return backend.hasIdempotencyKey(key);
        } catch (Exception exception) {
            return false;
        }
    }

    public boolean tryRecordIdempotencyKey(String key, String category) {
        if (backend == null || key == null || key.isBlank()) {
            return false;
        }
        try {
            return backend.tryRecordIdempotencyKey(key, category);
        } catch (Exception exception) {
            return false;
        }
    }

    public QueueResult createGuildDistribution(GuildDistribution distribution) {
        if (backend == null || distribution == null) {
            return QueueResult.storageError("", "Storage unavailable");
        }
        try {
            return backend.createGuildDistribution(distribution);
        } catch (Exception exception) {
            plugin.getLogger().log(Level.SEVERE, "Failed creating guild distribution " + distribution.distributionId(), exception);
            return QueueResult.storageError(distribution.distributionId(), exception.getClass().getSimpleName());
        }
    }

    public Optional<GuildDistribution> loadGuildDistribution(String distributionId) {
        if (backend == null || distributionId == null || distributionId.isBlank()) {
            return Optional.empty();
        }
        try {
            return backend.loadGuildDistribution(distributionId);
        } catch (Exception exception) {
            plugin.getLogger().log(Level.WARNING, "Failed loading guild distribution " + distributionId, exception);
            return Optional.empty();
        }
    }

    public List<GuildDistribution> findGuildDistributions(long guildId, Set<DistributionStatus> statuses) {
        if (backend == null || guildId <= 0L) {
            return List.of();
        }
        try {
            return backend.findGuildDistributions(guildId, statuses);
        } catch (Exception exception) {
            plugin.getLogger().log(Level.WARNING, "Failed querying guild distributions for guild_id=" + guildId, exception);
            return List.of();
        }
    }

    public List<GuildDistribution> findIncompleteGuildDistributions(int limit) {
        if (backend == null) {
            return List.of();
        }
        try {
            return backend.findIncompleteGuildDistributions(limit);
        } catch (Exception exception) {
            plugin.getLogger().log(Level.WARNING, "Failed querying incomplete guild distributions.", exception);
            return List.of();
        }
    }

    public boolean updateGuildRecipient(GuildRecipientDelivery recipient) {
        if (backend == null || recipient == null) {
            return false;
        }
        try {
            return backend.updateGuildRecipient(recipient);
        } catch (Exception exception) {
            plugin.getLogger().log(Level.SEVERE, "Failed updating guild recipient " + recipient.recipientId(), exception);
            return false;
        }
    }

    public boolean updateGuildGlobalAction(GuildGlobalAction action) {
        if (backend == null || action == null) {
            return false;
        }
        try {
            return backend.updateGuildGlobalAction(action);
        } catch (Exception exception) {
            plugin.getLogger().log(Level.SEVERE, "Failed updating guild global action " + action.actionId(), exception);
            return false;
        }
    }

    public boolean finalizeGuildDistribution(GuildDistribution distribution, GuildRecord guildRecord, boolean incrementRewardsGranted) {
        if (backend == null || distribution == null) {
            return false;
        }
        ioLock.lock();
        try {
            return backend.finalizeGuildDistribution(distribution, guildRecord, incrementRewardsGranted);
        } catch (Exception exception) {
            plugin.getLogger().log(Level.SEVERE, "Failed finalizing guild distribution " + distribution.distributionId(), exception);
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
