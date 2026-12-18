package com.kzdailyrewards.rewards;

import com.kzdailyrewards.config.GuildRewardConfig;
import com.kzdailyrewards.config.RewardConfig;
import com.kzdailyrewards.daily.PlayerSessionTracker;
import com.kzdailyrewards.integration.BMCGuildsHook;
import com.kzdailyrewards.integration.DiscordWebhookClient;
import com.kzdailyrewards.integration.EconomyHook;
import com.kzdailyrewards.model.GuildRecord;
import com.kzdailyrewards.model.PlayerRecord;
import com.kzdailyrewards.model.PluginState;
import com.kzdailyrewards.model.RewardDefinition;
import com.kzdailyrewards.storage.DailyRewardsStore;
import com.kzdailyrewards.storage.LeaseResult;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Level;

public final class RewardsManager {

    private final JavaPlugin plugin;
    private final DailyRewardsStore store;
    private final PlayerSessionTracker tracker;
    private final PluginState state;
    private final BMCGuildsHook guildsHook;
    private final RewardService rewardService;
    private final StreakProcessor streakProcessor;
    private final GuildRewardProcessor guildProcessor;
    private final DiscordWebhookClient discordWebhook;
    private final ReentrantLock processingLock = new ReentrantLock();

    private volatile RewardConfig rewardConfig;
    private volatile GuildRewardConfig guildRewardConfig;
    private volatile ScheduledTask processingTask;
    private volatile ScheduledTask guildSizeTask;
    private volatile ScheduledTask recoveryTask;
    private volatile ScheduledTask lockCleanupTask;
    private volatile boolean enabled;

    public RewardsManager(
            JavaPlugin plugin,
            DailyRewardsStore store,
            PlayerSessionTracker tracker,
            BMCGuildsHook guildsHook,
            EconomyHook economyHook
    ) {
        this.plugin = plugin;
        this.store = store;
        this.tracker = tracker;
        this.state = store.getState();
        this.guildsHook = guildsHook;
        this.discordWebhook = new DiscordWebhookClient(plugin, store.getMetrics());
        this.rewardConfig = RewardConfig.load(plugin);
        this.guildRewardConfig = GuildRewardConfig.load(plugin);
        this.rewardService = new RewardService(
                plugin,
                store,
                guildsHook,
                economyHook,
                discordWebhook,
                this::getRewardConfig,
                this::isRunning
        );
        this.streakProcessor = new StreakProcessor(
                plugin,
                tracker,
                store,
                rewardService,
                this::getRewardConfig,
                this::isRunning
        );
        this.guildProcessor = new GuildRewardProcessor(
                plugin,
                tracker,
                store,
                rewardService,
                guildsHook,
                discordWebhook,
                this::getRewardConfig,
                this::getGuildRewardConfig,
                this::isRunning
        );
    }

    public boolean start() {
        ZoneId zone = tracker.getZoneId();
        LocalDate today = LocalDate.now(zone);

        if (state.getTrackingStartDate() == null) {
            state.setTrackingStartDate(today);
        }
        state.getOnlineDates().add(today);

        if (!store.save()) {
            plugin.getLogger().severe("Could not save initial KzDailyRewards state.");
            return false;
        }

        enabled = true;
        scheduleBackgroundTasks();

        // Trigger immediate startup crash recovery asynchronously so expired leases and partial deliveries recover quickly.
        plugin.getServer().getAsyncScheduler().runNow(plugin, task -> {
            if (isRunning()) {
                rewardService.recoverPendingDeliveries();
                guildProcessor.resumeIncompleteDistributions();
            }
        });

        plugin.getLogger().info(
                "KzDailyRewards engine enabled. Daily requirement: "
                        + tracker.getRequiredDailySeconds() + "s; cycle: "
                        + getCycleTarget() + " days (" + rewardConfig.getStreakRewards().size()
                        + " streak milestones, " + rewardConfig.getReferralRewards().size()
                        + " referral milestones, " + guildRewardConfig.getSizeMilestones().size()
                        + " guild size milestones); storage: " + store.getStorageType()
                        + " (" + store.getLockingCapability() + ")"
                        + (guildsHook == null || !guildsHook.isIntegrationEnabled()
                                ? "; guild integration disabled in config."
                                : (guildsHook.isAvailable() ? "; BMCGuilds hooked." : "."))
        );
        return true;
    }

    public void runScheduledProcessing() {
        if (!isRunning()) {
            return;
        }

        if (!processingLock.tryLock()) {
            return;
        }

        try {
            if (!isRunning()) {
                return;
            }

            LocalDate currentDate = LocalDate.now(tracker.getZoneId());
            boolean dateAdded = state.getOnlineDates().add(currentDate);
            boolean checkpointSaved = processCompletedDates();

            if ((dateAdded && !checkpointSaved) || hasDirtyPlayers()) {
                store.save();
            }
            rewardService.recoverPendingDeliveries();
            guildProcessor.resumeIncompleteDistributions();
            if (store.isSyncOnJoinQuit()) {
                rewardService.pollOnlineQueuedRewards();
            }
        } catch (RuntimeException exception) {
            plugin.getLogger().log(Level.SEVERE, "Streak processing failed.", exception);
        } finally {
            processingLock.unlock();
        }
    }

    private boolean hasDirtyPlayers() {
        for (PlayerRecord record : state.getPlayers().values()) {
            if (record.isDirty()) {
                return true;
            }
        }
        return false;
    }

    private boolean processCompletedDates() {
        if (!isRunning()) {
            return false;
        }

        boolean savedAny = false;
        LocalDateTime nowDt = LocalDateTime.now(tracker.getZoneId());
        long autoSaveSeconds = Math.max(10L, plugin.getConfig().getLong("processing.auto-save-interval-seconds", 60L));
        long configuredDelay = plugin.getConfig().getLong("processing.rollover-delay-seconds", autoSaveSeconds + 15L);
        long delaySeconds = Math.max(autoSaveSeconds + 15L, configuredDelay);
        LocalDate cutoffDate = nowDt.toLocalTime().toSecondOfDay() < delaySeconds
                ? nowDt.toLocalDate().minusDays(2)
                : nowDt.toLocalDate().minusDays(1);

        if (state.getLastProcessedDate() == null) {
            if (store.isSyncOnJoinQuit()) {
                store.refreshStateFromBackend();
            }
            if (state.getLastProcessedDate() == null) {
                LocalDate start = state.getTrackingStartDate();
                if (start == null) {
                    return false;
                }
                state.setLastProcessedDate(start.minusDays(1));
                if (!store.save()) {
                    return false;
                }
                savedAny = true;
            }
        }

        LocalDate lastProcessed = state.getLastProcessedDate();
        for (LocalDate date = lastProcessed.plusDays(1);
             !date.isAfter(cutoffDate);
             date = date.plusDays(1)) {
            if (!isRunning()) {
                return savedAny;
            }

            String leaseKey = "rollover:" + date;
            LeaseResult rolloverLease = store.tryAcquireLeaseResult(leaseKey, 120_000L);
            if (!rolloverLease.acquired()) {
                return savedAny;
            }

            boolean leaseCompleted = false;
            try {
                if (store.isSyncOnJoinQuit()) {
                    store.refreshStateFromBackend();
                }

                LocalDate remoteProcessed = state.getLastProcessedDate();
                if (remoteProcessed != null && !date.isAfter(remoteProcessed)) {
                    store.completeLease(rolloverLease);
                    leaseCompleted = true;
                    continue;
                }

                if (!state.getOnlineDates().contains(date)) {
                    state.setLastProcessedDate(date);
                    if (!store.save()) {
                        state.setLastProcessedDate(date.minusDays(1));
                        return savedAny;
                    }
                    savedAny = true;
                    plugin.getLogger().info("Preserving streaks for fully offline date " + date);
                    store.completeLease(rolloverLease);
                    leaseCompleted = true;
                    continue;
                }

                if (!streakProcessor.processDate(date)) {
                    return savedAny;
                }
                guildProcessor.processDate(date);

                LocalDate prev = state.getLastProcessedDate();
                state.setLastProcessedDate(date);
                if (!store.save()) {
                    state.setLastProcessedDate(prev);
                    return savedAny;
                }
                savedAny = true;
                store.completeLease(rolloverLease);
                leaseCompleted = true;
            } finally {
                if (!leaseCompleted) {
                    store.releaseLease(rolloverLease);
                }
            }
        }

        return savedAny;
    }

    public void shutdown() {
        enabled = false;
        if (processingTask != null) {
            processingTask.cancel();
            processingTask = null;
        }
        if (guildSizeTask != null) {
            guildSizeTask.cancel();
            guildSizeTask = null;
        }
        if (recoveryTask != null) {
            recoveryTask.cancel();
            recoveryTask = null;
        }
        if (lockCleanupTask != null) {
            lockCleanupTask.cancel();
            lockCleanupTask = null;
        }
        discordWebhook.shutdown();

        boolean locked = false;
        try {
            locked = processingLock.tryLock(2L, TimeUnit.SECONDS);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        }

        try {
            state.getOnlineDates().add(LocalDate.now(tracker.getZoneId()));
            store.save();
        } finally {
            if (locked) {
                processingLock.unlock();
            }
        }
    }

    public void reload() {
        plugin.reloadConfig();
        store.reloadNetworkSettings();
        tracker.reloadSettings();
        discordWebhook.reload(plugin.getConfig());
        rewardConfig = RewardConfig.load(plugin);
        guildRewardConfig = GuildRewardConfig.load(plugin);
        if (guildsHook != null) {
            guildsHook.invalidateCache();
        }
        if (enabled) {
            scheduleBackgroundTasks();
        }
    }

    private void scheduleBackgroundTasks() {
        if (processingTask != null) {
            processingTask.cancel();
            processingTask = null;
        }
        if (guildSizeTask != null) {
            guildSizeTask.cancel();
            guildSizeTask = null;
        }
        if (recoveryTask != null) {
            recoveryTask.cancel();
            recoveryTask = null;
        }
        if (lockCleanupTask != null) {
            lockCleanupTask.cancel();
            lockCleanupTask = null;
        }

        long checkInterval = Math.max(5L, plugin.getConfig().getLong("processing.check-interval-seconds", 60L));
        processingTask = plugin.getServer().getAsyncScheduler().runAtFixedRate(
                plugin,
                task -> runScheduledProcessing(),
                checkInterval,
                checkInterval,
                TimeUnit.SECONDS
        );

        long recoveryInterval = Math.max(10L, plugin.getConfig().getLong("processing.delivery.recovery-interval-seconds", 30L));
        recoveryTask = plugin.getServer().getAsyncScheduler().runAtFixedRate(
                plugin,
                task -> {
                    if (isRunning()) {
                        rewardService.recoverPendingDeliveries();
                        guildProcessor.resumeIncompleteDistributions();
                    }
                },
                recoveryInterval,
                recoveryInterval,
                TimeUnit.SECONDS
        );

        if (plugin.getConfig().getBoolean("storage.claim-locks.cleanup-enabled", true)) {
            long intervalMin = Math.max(5L, plugin.getConfig().getLong("storage.claim-locks.cleanup-interval-minutes", 60L));
            int completedDays = Math.max(1, plugin.getConfig().getInt("storage.claim-locks.completed-retention-days", 7));
            int expiredDays = Math.max(1, plugin.getConfig().getInt("storage.claim-locks.expired-retention-days", 3));
            lockCleanupTask = plugin.getServer().getAsyncScheduler().runAtFixedRate(
                    plugin,
                    task -> {
                        if (isRunning()) {
                            long cleaned = store.cleanupClaimLocks(completedDays, expiredDays);
                            if (cleaned > 0L) {
                                plugin.getLogger().info(
                                        "Claim lock retention cleanup removed " + cleaned + " expired/completed lock(s)."
                                );
                            }
                        }
                    },
                    intervalMin,
                    intervalMin,
                    TimeUnit.MINUTES
            );
        }

        if (guildsHook != null && guildsHook.isAvailable()) {
            long sizeInterval = Math.max(30L, guildRewardConfig.getSizeCheckIntervalSeconds());
            guildSizeTask = plugin.getServer().getAsyncScheduler().runAtFixedRate(
                    plugin,
                    task -> guildProcessor.checkSizeMilestones(),
                    sizeInterval,
                    sizeInterval,
                    TimeUnit.SECONDS
            );
        }
    }

    public boolean isRunning() {
        return enabled && plugin.isEnabled();
    }

    public RewardConfig getRewardConfig() {
        return rewardConfig;
    }

    public GuildRewardConfig getGuildRewardConfig() {
        return guildRewardConfig;
    }

    public GuildRewardProcessor getGuildProcessor() {
        return guildProcessor;
    }

    public BMCGuildsHook getGuildsHook() {
        return guildsHook;
    }

    public GuildRecord getGuildRecord(long guildId) {
        return store.getGuild(guildId);
    }

    public void setGuildStreak(long guildId, String guildName, int days) {
        if (guildId <= 0L) {
            return;
        }
        GuildRecord record = store.getOrCreateGuild(guildId, guildName);
        int clamped = Math.max(0, days);
        synchronized (record) {
            record.setCurrentStreak(clamped);
            if (clamped > record.getLongestStreak()) {
                record.setLongestStreak(clamped);
            }
            record.markAdminOverwrite();
        }
        store.saveAsync();
    }

    public boolean resetGuildStreak(long guildId) {
        GuildRecord record = store.getGuild(guildId);
        if (record == null) {
            return false;
        }
        synchronized (record) {
            record.setCurrentStreak(0);
            record.clearClaimedStreakMilestones();
            record.markAdminOverwrite();
        }
        store.saveAsync();
        return true;
    }

    public DiscordWebhookClient getDiscordWebhook() {
        return discordWebhook;
    }

    public RewardService getRewardService() {
        return rewardService;
    }

    public void syncPlayerOnJoinAsync(Player player) {
        if (!store.isLoaded() || !isRunning()) {
            return;
        }
        if (!store.isSyncOnJoinQuit()) {
            rewardService.deliverQueuedRewards(player);
            return;
        }
        UUID uuid = player.getUniqueId();
        plugin.getServer().getAsyncScheduler().runNow(plugin, task -> {
            if (!isRunning()) {
                return;
            }
            store.reloadPlayer(uuid);
            if (player.isOnline()) {
                rewardService.deliverQueuedRewards(player);
            }
        });
    }

    public void deliverQueuedRewards(Player player) {
        if (store.isLoaded() && isRunning()) {
            rewardService.deliverQueuedRewards(player);
        }
    }

    public void deliverQueuedRewards(Player player, java.util.function.IntConsumer callback) {
        if (store.isLoaded() && isRunning()) {
            rewardService.deliverQueuedRewards(player, callback);
        } else if (callback != null) {
            callback.accept(0);
        }
    }

    public int getCycleTarget() {
        return rewardConfig.getCycleDays();
    }

    public int getReferralCycleTarget() {
        return rewardConfig.getCycleReferrals();
    }

    public int getCurrentStreak(UUID uuid) {
        PlayerRecord record = state.getPlayers().get(uuid);
        return record == null ? 0 : record.getCurrentStreak();
    }

    public int getLongestStreak(UUID uuid) {
        PlayerRecord record = state.getPlayers().get(uuid);
        return record == null ? 0 : record.getLongestStreak();
    }

    public int getTotalQualifiedDays(UUID uuid) {
        PlayerRecord record = state.getPlayers().get(uuid);
        if (record == null) {
            return 0;
        }
        int base = record.getTotalQualifiedDays();
        return getCurrentStreakIncludingToday(uuid) > record.getCurrentStreak() ? base + 1 : base;
    }

    public int getCompletedStreakCycles(UUID uuid) {
        PlayerRecord record = state.getPlayers().get(uuid);
        return record == null ? 0 : record.getCompletedStreakCycles();
    }

    public int getTotalStreakRewardsClaimed(UUID uuid) {
        PlayerRecord record = state.getPlayers().get(uuid);
        return record == null ? 0 : record.getTotalStreakRewardsClaimed();
    }

    public int getTotalReferralRewardsClaimed(UUID uuid) {
        PlayerRecord record = state.getPlayers().get(uuid);
        return record == null ? 0 : record.getTotalReferralRewardsClaimed();
    }

    public int getTotalRewardsClaimed(UUID uuid) {
        PlayerRecord record = state.getPlayers().get(uuid);
        return record == null ? 0 : (record.getTotalStreakRewardsClaimed() + record.getTotalReferralRewardsClaimed());
    }

    public int getStreakSeasonalKeys(UUID uuid) {
        PlayerRecord record = state.getPlayers().get(uuid);
        return record == null ? 0 : record.getStreakSeasonalKeys();
    }

    public int getReferralSeasonalKeys(UUID uuid) {
        PlayerRecord record = state.getPlayers().get(uuid);
        return record == null ? 0 : record.getReferralSeasonalKeys();
    }

    public LocalDate getLastQualifiedDate(UUID uuid) {
        PlayerRecord record = state.getPlayers().get(uuid);
        return record == null ? null : record.getLastQualifiedDate();
    }

    public int getQueuedRewardCount(UUID uuid) {
        PlayerRecord record = state.getPlayers().get(uuid);
        return record == null ? 0 : record.getQueuedRewards().size();
    }

    public Set<Integer> getClaimedStreakMilestones(UUID uuid) {
        PlayerRecord record = state.getPlayers().get(uuid);
        return record == null ? Set.of() : record.getClaimedStreakMilestones();
    }

    public Set<Integer> getClaimedReferralMilestones(UUID uuid) {
        PlayerRecord record = state.getPlayers().get(uuid);
        return record == null ? Set.of() : record.getClaimedReferralMilestones();
    }

    public int getCurrentStreakIncludingToday(UUID uuid) {
        PlayerRecord record = state.getPlayers().get(uuid);
        int streak = record == null ? 0 : record.getCurrentStreak();

        if (state.getTrackingStartDate() == null) {
            return streak;
        }

        LocalDate today = LocalDate.now(tracker.getZoneId());
        LocalDate playerLastProcessed = record == null ? null : record.getLastProcessedDate();
        boolean todayProcessed = playerLastProcessed != null && !today.isAfter(playerLastProcessed);

        if (!todayProcessed
                && !today.isBefore(state.getTrackingStartDate())
                && tracker.getSeconds(uuid, today) >= tracker.getRequiredDailySeconds()) {
            streak++;
        }

        return streak;
    }

    public RewardDefinition getNextStreakReward(UUID uuid) {
        return rewardConfig.getNextStreakReward(
                getCurrentStreakIncludingToday(uuid),
                getClaimedStreakMilestones(uuid)
        );
    }

    public void setStreak(UUID uuid, int days) {
        PlayerRecord record = state.getPlayers().get(uuid);
        if (record == null) {
            return;
        }
        int clamped = Math.max(0, days);
        synchronized (record) {
            record.setCurrentStreak(clamped);
            if (clamped > record.getLongestStreak()) {
                record.setLongestStreak(clamped);
            }
            record.markAdminOverwrite();
        }
        store.saveAsync();
    }

    public int addStreak(UUID uuid, int delta) {
        PlayerRecord record = state.getPlayers().get(uuid);
        if (record == null) {
            return 0;
        }
        int updated;
        synchronized (record) {
            updated = Math.max(0, record.getCurrentStreak() + delta);
            record.setCurrentStreak(updated);
            if (updated > record.getLongestStreak()) {
                record.setLongestStreak(updated);
            }
            record.markAdminOverwrite();
        }
        store.saveAsync();
        return updated;
    }

    public void resetStreak(UUID uuid) {
        PlayerRecord record = state.getPlayers().get(uuid);
        if (record == null) {
            return;
        }
        synchronized (record) {
            record.setCurrentStreak(0);
            record.clearClaimedStreakMilestones();
            record.markAdminOverwrite();
        }
        store.saveAsync();
    }

    public boolean resolvePendingClaim(UUID uuid) {
        PlayerRecord record = state.getPlayers().get(uuid);
        if (record == null) {
            return false;
        }
        synchronized (record) {
            if (record.getPendingRewardId() == null && !record.isRewardAttempted()) {
                return false;
            }
            record.setPendingRewardId(null);
            record.setRewardAttempted(false);
            record.markAdminOverwrite();
        }
        store.saveAsync();
        return true;
    }

    public List<PendingClaim> getPendingClaims() {
        List<PendingClaim> claims = new ArrayList<>();
        for (PlayerRecord record : state.getPlayers().values()) {
            PlayerRecord.Snapshot s = record.snapshot();
            if (s.pendingRewardId() != null) {
                claims.add(new PendingClaim(
                        s.uuid(),
                        s.name().isBlank() ? "Unknown" : s.name(),
                        s.pendingRewardId(),
                        s.rewardAttempted()
                ));
            }
        }
        return List.copyOf(claims);
    }

    public record PendingClaim(UUID uuid, String playerName, String rewardId, boolean attempted) {
    }
}
