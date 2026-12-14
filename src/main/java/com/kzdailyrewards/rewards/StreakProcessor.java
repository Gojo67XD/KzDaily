package com.kzdailyrewards.rewards;

import com.kzdailyrewards.config.RewardConfig;
import com.kzdailyrewards.daily.PlayerSessionTracker;
import com.kzdailyrewards.model.PlayerRecord;
import com.kzdailyrewards.model.PluginState;
import com.kzdailyrewards.model.RewardDefinition;
import com.kzdailyrewards.storage.DailyRewardsStore;
import org.bukkit.plugin.java.JavaPlugin;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

public final class StreakProcessor {

    private final JavaPlugin plugin;
    private final PlayerSessionTracker tracker;
    private final DailyRewardsStore store;
    private final PluginState state;
    private final RewardService rewardService;
    private final Supplier<RewardConfig> rewardConfigSupplier;
    private final BooleanSupplier runningCheck;

    public StreakProcessor(
            JavaPlugin plugin,
            PlayerSessionTracker tracker,
            DailyRewardsStore store,
            RewardService rewardService,
            Supplier<RewardConfig> rewardConfigSupplier,
            BooleanSupplier runningCheck
    ) {
        this.plugin = plugin;
        this.tracker = tracker;
        this.store = store;
        this.state = store.getState();
        this.rewardService = rewardService;
        this.rewardConfigSupplier = rewardConfigSupplier;
        this.runningCheck = runningCheck;
    }

    public boolean processDate(LocalDate date) {
        RewardConfig rewardConfig = rewardConfigSupplier.get();
        long requiredSeconds = tracker.getRequiredDailySeconds();
        List<UpdatedPlayer> unsavedUpdates = new ArrayList<>();

        for (UUID uuid : store.getTrackedPlayerIds()) {
            if (!runningCheck.getAsBoolean()) {
                restoreAll(unsavedUpdates);
                return false;
            }

            PlayerRecord record = state.getPlayers().get(uuid);
            if (record == null) {
                continue;
            }

            long seconds = tracker.getSeconds(uuid, date);
            boolean qualified = seconds >= requiredSeconds;

            PlayerSnapshot previous;
            String logMessage;
            RewardDefinition milestoneReward = null;
            boolean shouldAttemptReward = false;

            synchronized (record) {
                LocalDate lastProcessed = record.getLastProcessedDate();
                if (lastProcessed != null && !date.isAfter(lastProcessed)) {
                    continue;
                }

                previous = new PlayerSnapshot(record);

                if (qualified) {
                    record.incrementTotalQualifiedDays();
                    int newStreak = record.getCurrentStreak() + 1;
                    record.setCurrentStreak(newStreak);
                    record.setLastQualifiedDate(date);

                    if (newStreak > record.getLongestStreak()) {
                        record.setLongestStreak(newStreak);
                    }

                    logMessage = record.getName() + " qualified on " + date + ". Streak: " + newStreak;

                    milestoneReward = rewardConfig.getStreakReward(newStreak);
                    if (milestoneReward != null && !record.hasClaimedStreakMilestone(newStreak)) {
                        shouldAttemptReward = true;
                    } else if (rewardConfig.isResetAfterCycle()
                            && newStreak >= rewardConfig.getCycleDays()) {
                        record.incrementCompletedStreakCycles();
                        record.setCurrentStreak(0);
                        record.clearClaimedStreakMilestones();
                    }
                } else {
                    if (record.getCurrentStreak() > 0) {
                        logMessage = "Resetting " + record.getName()
                                + "'s streak after missing " + date;
                    } else {
                        logMessage = null;
                    }
                    record.setCurrentStreak(0);
                    record.clearClaimedStreakMilestones();
                }

                record.setLastProcessedDate(date);
            }

            if (logMessage != null) {
                plugin.getLogger().info(logMessage);
            }

            unsavedUpdates.add(new UpdatedPlayer(record, previous));

            if (shouldAttemptReward) {
                if (!store.save()) {
                    restoreAll(unsavedUpdates);
                    plugin.getLogger().severe(
                            "Could not save streak data for " + record.getName()
                                    + " on " + date + ". In-memory updates restored."
                    );
                    throw new IllegalStateException("Streak data save failed for " + uuid + " on " + date);
                }

                unsavedUpdates.clear();
                rewardService.attemptReward(
                        uuid,
                        record,
                        date,
                        milestoneReward,
                        rewardConfig.getCycleDays(),
                        rewardConfig.isResetAfterCycle()
                );
            }
        }

        if (!unsavedUpdates.isEmpty()) {
            if (!runningCheck.getAsBoolean()) {
                restoreAll(unsavedUpdates);
                return false;
            }

            if (!store.save()) {
                restoreAll(unsavedUpdates);
                plugin.getLogger().severe(
                        "Could not save streak data for " + date + ". In-memory updates restored."
                );
                throw new IllegalStateException("Streak data save failed on " + date);
            }
        }

        return true;
    }

    private void restoreAll(List<UpdatedPlayer> updates) {
        for (int i = updates.size() - 1; i >= 0; i--) {
            UpdatedPlayer update = updates.get(i);
            synchronized (update.record) {
                update.previous.restore(update.record);
            }
        }
    }

    private record UpdatedPlayer(PlayerRecord record, PlayerSnapshot previous) {
    }

    private static final class PlayerSnapshot {
        private final int currentStreak;
        private final int longestStreak;
        private final int totalQualifiedDays;
        private final int completedStreakCycles;
        private final int totalStreakRewardsClaimed;
        private final int totalReferralRewardsClaimed;
        private final LocalDate lastProcessedDate;
        private final LocalDate lastQualifiedDate;
        private final String pendingRewardId;
        private final boolean rewardAttempted;
        private final Set<Integer> claimedStreakMilestones;

        private PlayerSnapshot(PlayerRecord record) {
            this.currentStreak = record.getCurrentStreak();
            this.longestStreak = record.getLongestStreak();
            this.totalQualifiedDays = record.getTotalQualifiedDays();
            this.completedStreakCycles = record.getCompletedStreakCycles();
            this.totalStreakRewardsClaimed = record.getTotalStreakRewardsClaimed();
            this.totalReferralRewardsClaimed = record.getTotalReferralRewardsClaimed();
            this.lastProcessedDate = record.getLastProcessedDate();
            this.lastQualifiedDate = record.getLastQualifiedDate();
            this.pendingRewardId = record.getPendingRewardId();
            this.rewardAttempted = record.isRewardAttempted();
            this.claimedStreakMilestones = record.getClaimedStreakMilestones();
        }

        private void restore(PlayerRecord record) {
            record.setCurrentStreak(currentStreak);
            record.setLongestStreak(longestStreak);
            record.loadTotals(totalQualifiedDays, completedStreakCycles, totalStreakRewardsClaimed, totalReferralRewardsClaimed);
            record.setLastProcessedDate(lastProcessedDate);
            record.setLastQualifiedDate(lastQualifiedDate);
            record.setPendingRewardId(pendingRewardId);
            record.setRewardAttempted(rewardAttempted);
            record.loadClaimedStreakMilestones(claimedStreakMilestones);
            record.markDirty();
        }
    }
}
