package com.kzdailyrewards.rewards;

import com.kibbelsreferals.event.ReferralSuccessEvent;
import com.kzdailyrewards.config.RewardConfig;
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
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.logging.Level;

public final class ReferralMilestoneListener implements Listener {

    private final JavaPlugin plugin;
    private final DailyRewardsStore store;
    private final RewardService rewardService;
    private final Supplier<RewardConfig> rewardConfigSupplier;

    public ReferralMilestoneListener(
            JavaPlugin plugin,
            DailyRewardsStore store,
            RewardService rewardService,
            Supplier<RewardConfig> rewardConfigSupplier
    ) {
        this.plugin = plugin;
        this.store = store;
        this.rewardService = rewardService;
        this.rewardConfigSupplier = rewardConfigSupplier;
    }

    @EventHandler
    public void onReferralSuccess(ReferralSuccessEvent event) {
        RewardConfig rewardConfig = rewardConfigSupplier.get();
        int totalReferrals = event.getTotalReferrals();
        UUID inviterUuid = event.getInviterUuid();

        PlayerRecord record = store.getOrCreate(inviterUuid, "Unknown");
        List<RewardDefinition> unlocked = new ArrayList<>();
        String cachedName;

        synchronized (record) {
            for (RewardDefinition def : rewardConfig.getReferralRewards().values()) {
                if (totalReferrals >= def.milestone()
                        && !record.hasClaimedReferralMilestone(def.milestone())) {
                    record.markReferralMilestoneClaimed(def.milestone());
                    unlocked.add(def);
                }
            }

            if (unlocked.isEmpty()) {
                return;
            }

            record.setReferralMilestoneClaimed(true);
            cachedName = record.getName();
        }

        Player onlineInviter = plugin.getServer().getPlayer(inviterUuid);
        String resolvedOnlineName = onlineInviter != null ? onlineInviter.getName() : null;

        plugin.getServer().getAsyncScheduler().runNow(plugin, asyncTask -> {
            if (!plugin.isEnabled()) {
                rollbackClaims(record, unlocked);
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

            if (!store.save()) {
                rollbackClaims(record, unlocked);
                plugin.getLogger().severe(
                        "Could not save referral milestone claim(s) for " + playerName + "."
                );
                return;
            }

            String fallbackMsg = plugin.getConfig().getString(
                    "notifications.referral-reward.message",
                    "&a&lReferral Reward! &7You've received a Seasonal Key!"
            );

            boolean anyChanged = false;
            for (RewardDefinition def : unlocked) {
                List<String> commands = def.renderCommands(inviterUuid, playerName, totalReferrals, true);
                if (commands.isEmpty()) {
                    continue;
                }

                String message = def.renderMessage(inviterUuid, playerName, totalReferrals, true, fallbackMsg);
                String broadcast = def.renderBroadcast(inviterUuid, playerName, totalReferrals, true);

                Player currentOnline = plugin.getServer().getPlayer(inviterUuid);
                if (def.requireOnline() && (currentOnline == null || !currentOnline.isOnline())) {
                    record.addQueuedReward(new QueuedReward(
                            inviterUuid + ":ref:" + def.milestone(),
                            "referral",
                            def.milestone(),
                            def.name(),
                            commands,
                            message,
                            broadcast,
                            def.countAsSeasonalKey(),
                            System.currentTimeMillis()
                    ));
                    anyChanged = true;
                    continue;
                }

                boolean allOk = true;
                for (String cmd : commands) {
                    AtomicBoolean started = new AtomicBoolean(false);
                    try {
                        if (!rewardService.dispatchConsoleCommand(cmd, started)) {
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
                        anyChanged = true;
                    }
                }
            }

            if (anyChanged) {
                store.save();
            }
        });
    }

    private void rollbackClaims(PlayerRecord record, List<RewardDefinition> unlocked) {
        synchronized (record) {
            for (RewardDefinition def : unlocked) {
                record.unmarkReferralMilestoneClaimed(def.milestone());
            }
            if (record.getClaimedReferralMilestones().isEmpty()) {
                record.setReferralMilestoneClaimed(false);
            }
        }
    }
}
