package com.kzdailyrewards.rewards;

import com.kibbelsreferals.event.ReferralSuccessEvent;
import com.kzdailyrewards.config.RewardConfig;
import com.kzdailyrewards.integration.DiscordWebhookClient;
import com.kzdailyrewards.model.PlayerRecord;
import com.kzdailyrewards.model.QueuedReward;
import com.kzdailyrewards.model.RewardDefinition;
import com.kzdailyrewards.storage.DailyRewardsStore;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.logging.Level;

public final class ReferralMilestoneListener implements Listener {

    private final JavaPlugin plugin;
    private final DailyRewardsStore store;
    private final RewardService rewardService;
    private final DiscordWebhookClient discordWebhook;
    private final Supplier<RewardConfig> rewardConfigSupplier;

    public ReferralMilestoneListener(
            JavaPlugin plugin,
            DailyRewardsStore store,
            RewardService rewardService,
            Supplier<RewardConfig> rewardConfigSupplier
    ) {
        this(plugin, store, rewardService, null, rewardConfigSupplier);
    }

    public ReferralMilestoneListener(
            JavaPlugin plugin,
            DailyRewardsStore store,
            RewardService rewardService,
            DiscordWebhookClient discordWebhook,
            Supplier<RewardConfig> rewardConfigSupplier
    ) {
        this.plugin = plugin;
        this.store = store;
        this.rewardService = rewardService;
        this.discordWebhook = discordWebhook;
        this.rewardConfigSupplier = rewardConfigSupplier;
    }

    @EventHandler
    public void onReferralSuccess(ReferralSuccessEvent event) {
        RewardConfig rewardConfig = rewardConfigSupplier.get();
        int totalReferrals = event.getTotalReferrals();
        int cycleReferrals = rewardConfig.getCycleReferrals();
        boolean resetAfterCycle = rewardConfig.isReferralResetAfterCycle();
        int cycleProgress = rewardConfig.getEffectiveReferralEventProgress(totalReferrals);
        int cycleIndex = resetAfterCycle && cycleReferrals > 0
                ? (Math.max(0, totalReferrals - 1) / cycleReferrals)
                : 0;
        UUID inviterUuid = event.getInviterUuid();

        Player onlineInviter = plugin.getServer().getPlayer(inviterUuid);
        String resolvedOnlineName = onlineInviter != null ? onlineInviter.getName() : null;

        plugin.getServer().getAsyncScheduler().runNow(plugin, asyncTask -> {
            if (!plugin.isEnabled()) {
                return;
            }

            PlayerRecord record = store.isSyncOnJoinQuit()
                    ? store.reloadPlayer(inviterUuid)
                    : store.getOrCreate(inviterUuid, "Unknown");
            if (record == null) {
                record = store.getOrCreate(inviterUuid, "Unknown");
            }

            List<RewardDefinition> unlocked = new ArrayList<>();
            Set<Integer> previousClaimedSnapshot;
            boolean resetTriggered = false;
            String cachedName;

            synchronized (record) {
                previousClaimedSnapshot = record.getClaimedReferralMilestones();

                if (resetAfterCycle
                        && totalReferrals > cycleReferrals
                        && cycleProgress < cycleReferrals
                        && record.hasClaimedReferralMilestone(cycleReferrals)) {
                    record.clearClaimedReferralMilestones();
                }

                for (RewardDefinition def : rewardConfig.getReferralRewards().values()) {
                    if (cycleProgress >= def.milestone()
                            && !record.hasClaimedReferralMilestone(def.milestone())) {
                        String lockKey = "ref_milestone:" + inviterUuid + ":c" + cycleIndex + ":m" + def.milestone();
                        if (!store.tryClaimLock(lockKey)) {
                            record.markReferralMilestoneClaimed(def.milestone());
                            continue;
                        }
                        record.markReferralMilestoneClaimed(def.milestone());
                        record.incrementTotalReferralRewardsClaimed();
                        unlocked.add(def);
                    }
                }

                if (resetAfterCycle && cycleReferrals > 0 && cycleProgress >= cycleReferrals) {
                    record.clearClaimedReferralMilestones();
                    resetTriggered = true;
                }

                if (unlocked.isEmpty() && !resetTriggered) {
                    return;
                }

                if (!unlocked.isEmpty()) {
                    record.setReferralMilestoneClaimed(true);
                }
                cachedName = record.getName();
            }

            if (unlocked.isEmpty()) {
                store.savePlayerNow(inviterUuid);
                return;
            }

            String playerName = resolvedOnlineName;
            if (playerName == null || playerName.isBlank() || playerName.equals("Unknown")) {
                playerName = cachedName;
            }
            if (playerName == null || playerName.isBlank() || playerName.equals("Unknown")) {
                playerName = plugin.getServer().getOfflinePlayer(inviterUuid).getName();
            }
            if (playerName == null || playerName.isBlank()) {
                playerName = inviterUuid.toString();
            }

            record.setName(playerName);

            if (!store.savePlayerNow(inviterUuid)) {
                rollbackClaims(record, previousClaimedSnapshot, unlocked.size());
                plugin.getLogger().severe(
                        "Could not save referral milestone claim(s) for " + playerName + "."
                );
                return;
            }

            String fallbackMsg = plugin.getConfig().getString(
                    "notifications.referral-reward.message",
                    "&a&lReferral Reward! &7You've received a Seasonal Key!"
            );

            boolean keyUpdated = false;
            for (RewardDefinition def : unlocked) {
                List<String> commands = renderReferralTexts(
                        def.renderCommands(inviterUuid, playerName, cycleProgress, true),
                        cycleProgress,
                        totalReferrals
                );
                if (commands.isEmpty()) {
                    continue;
                }

                String message = renderReferralText(
                        def.renderMessage(inviterUuid, playerName, cycleProgress, true, fallbackMsg),
                        cycleProgress,
                        totalReferrals
                );
                String broadcast = renderReferralText(
                        def.renderBroadcast(inviterUuid, playerName, cycleProgress, true),
                        cycleProgress,
                        totalReferrals
                );

                Player currentOnline = plugin.getServer().getPlayer(inviterUuid);
                boolean needsOnline = def.requireOnline() || RewardService.containsItemAction(commands);
                if (needsOnline && (currentOnline == null || !currentOnline.isOnline())) {
                    store.enqueueQueuedReward(inviterUuid, playerName, new QueuedReward(
                            inviterUuid + ":ref:c" + cycleIndex + ":" + def.milestone(),
                            "referral",
                            def.milestone(),
                            def.name(),
                            commands,
                            message,
                            broadcast,
                            def.countAsSeasonalKey(),
                            System.currentTimeMillis()
                    ));
                    sendReferralWebhook(playerName, def, cycleProgress, totalReferrals);
                    continue;
                }

                boolean allOk = true;
                for (String cmd : commands) {
                    AtomicBoolean started = new AtomicBoolean(false);
                    try {
                        if (!rewardService.dispatchAction(inviterUuid, cmd, started)) {
                            allOk = false;
                            break;
                        }
                    } catch (RuntimeException exception) {
                        allOk = false;
                        plugin.getLogger().log(
                                Level.SEVERE,
                                "Referral reward dispatch failed for " + playerName,
                                exception
                        );
                        break;
                    }
                }

                if (allOk) {
                    rewardService.notifyPlayer(inviterUuid, "notifications.referral-reward.enabled", message);
                    rewardService.broadcastMessage(broadcast);
                    if (def.countAsSeasonalKey()) {
                        synchronized (record) {
                            record.setReferralSeasonalKeys(record.getReferralSeasonalKeys() + 1);
                        }
                        keyUpdated = true;
                    }
                    sendReferralWebhook(playerName, def, cycleProgress, totalReferrals);
                }
            }

            if (keyUpdated) {
                store.savePlayerNow(inviterUuid);
            }
        });
    }

    private void sendReferralWebhook(String playerName, RewardDefinition def, int cycleProgress, int totalReferrals) {
        if (discordWebhook != null) {
            discordWebhook.sendEvent("referral-milestone", Map.of(
                    "player", playerName,
                    "milestone", Integer.toString(def.milestone()),
                    "reward", def.name(),
                    "referral_cycle", Integer.toString(cycleProgress),
                    "referral_total", Integer.toString(totalReferrals)
            ));
        }
    }

    private static List<String> renderReferralTexts(List<String> templates, int cycleProgress, int totalReferrals) {
        List<String> out = new ArrayList<>(templates.size());
        for (String t : templates) {
            out.add(renderReferralText(t, cycleProgress, totalReferrals));
        }
        return out;
    }

    private static String renderReferralText(String text, int cycleProgress, int totalReferrals) {
        if (text == null || text.isBlank()) {
            return "";
        }
        return text
                .replace("{referral_cycle}", Integer.toString(cycleProgress))
                .replace("{referral_total}", Integer.toString(totalReferrals));
    }

    private void rollbackClaims(PlayerRecord record, Set<Integer> previousClaimedSnapshot, int decrementCount) {
        synchronized (record) {
            record.loadClaimedReferralMilestones(previousClaimedSnapshot);
            int revertedTotal = Math.max(0, record.getTotalReferralRewardsClaimed() - decrementCount);
            record.loadTotals(
                    record.getTotalQualifiedDays(),
                    record.getCompletedStreakCycles(),
                    record.getTotalStreakRewardsClaimed(),
                    revertedTotal
            );
            if (previousClaimedSnapshot.isEmpty() && revertedTotal == 0) {
                record.setReferralMilestoneClaimed(false);
            }
            record.markDirty();
        }
    }
}
