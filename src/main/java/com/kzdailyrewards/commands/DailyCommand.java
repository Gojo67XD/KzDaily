package com.kzdailyrewards.commands;

import com.kibbelsreferals.KibbelsReferalsPlugin;
import com.kzdailyrewards.KzDailyRewardsPlugin;
import com.kzdailyrewards.config.GuildMultiplierSettings;
import com.kzdailyrewards.config.GuildRewardConfig;
import com.kzdailyrewards.config.RewardConfig;
import com.kzdailyrewards.integration.BMCGuildsHook;
import com.kzdailyrewards.model.GuildRecord;
import com.kzdailyrewards.model.PlayerRecord;
import com.kzdailyrewards.model.RewardDefinition;
import com.kzdailyrewards.rewards.RewardsManager;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.NotNull;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

public final class DailyCommand implements TabExecutor {

    private final KzDailyRewardsPlugin plugin;

    public DailyCommand(KzDailyRewardsPlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public boolean onCommand(
            @NotNull CommandSender sender,
            @NotNull Command command,
            @NotNull String label,
            @NotNull String[] args
    ) {
        if (!sender.hasPermission("kzdailyrewards.command.use")) {
            sender.sendMessage("§cYou don't have permission.");
            return true;
        }

        if (args.length == 0) {
            if (sender instanceof Player player) {
                return handleTime(player);
            }
            return handleHelp(sender);
        }

        switch (args[0].toLowerCase(Locale.ROOT)) {
            case "time" -> {
                return handleTime(sender);
            }
            case "streak" -> {
                return handleStreak(sender, args);
            }
            case "rewards" -> {
                return handleRewards(sender);
            }
            case "claim" -> {
                return handleClaim(sender);
            }
            case "refer" -> {
                return handleRefer(sender, args);
            }
            case "guild" -> {
                return handleGuild(sender, args);
            }
            case "info" -> {
                return handleInfo(sender);
            }
            case "version" -> {
                return handleVersion(sender);
            }
            case "help" -> {
                return handleHelp(sender);
            }
            default -> {
                sender.sendMessage("§cUnknown subcommand. Use §f/daily help");
                return true;
            }
        }
    }

    private boolean handleTime(CommandSender sender) {
        if (!sender.hasPermission("kzdailyrewards.command.time")) {
            sender.sendMessage("§cYou don't have permission.");
            return true;
        }
        if (!(sender instanceof Player player)) {
            sender.sendMessage("§cOnly players can use /daily time.");
            return true;
        }

        long todaySeconds = plugin.getTracker().getTodaySeconds(player.getUniqueId());
        long requiredSeconds = plugin.getTracker().getRequiredDailySeconds();
        boolean qualified = todaySeconds >= requiredSeconds;
        boolean excluded = plugin.getTracker().isExcluded(player.getUniqueId());

        sender.sendMessage("§8§m--------------------------------");
        sender.sendMessage("§b§lKzDailyRewards §7» §f" + player.getName());
        sender.sendMessage("§7Eligible time today: §a" + formatTime(todaySeconds));
        if (excluded) {
            sender.sendMessage("§7Timer status: §ePaused (excluded world or gamemode)");
        }
        sender.sendMessage("§7Daily qualification: "
                + (qualified
                ? "§aQualified (" + formatTime(requiredSeconds) + " minimum)"
                : "§eNot yet qualified (" + formatTime(requiredSeconds) + " minimum)"));
        sender.sendMessage("§8§m--------------------------------");
        return true;
    }

    private boolean handleStreak(CommandSender sender, String[] args) {
        String targetQuery;
        UUID onlineUuid = null;
        String onlineName = null;
        if (args.length == 1) {
            if (!sender.hasPermission("kzdailyrewards.command.streak")) {
                sender.sendMessage("§cYou don't have permission.");
                return true;
            }
            if (!(sender instanceof Player player)) {
                sender.sendMessage("§cConsole usage: /daily streak <player>");
                return true;
            }
            targetQuery = player.getName();
            onlineUuid = player.getUniqueId();
            onlineName = player.getName();
        } else if (args.length == 2) {
            if (!sender.hasPermission("kzdailyrewards.command.streak.others")) {
                sender.sendMessage("§cYou don't have permission to inspect another player's streak.");
                return true;
            }
            targetQuery = args[1];
            Player online = plugin.getServer().getPlayerExact(targetQuery);
            if (online != null) {
                onlineUuid = online.getUniqueId();
                onlineName = online.getName();
            }
        } else {
            sender.sendMessage("§cUsage: /daily streak [player]");
            return true;
        }

        final UUID knownUuid = onlineUuid;
        final String fallbackName = onlineName != null ? onlineName : targetQuery;
        plugin.getServer().getAsyncScheduler().runNow(plugin, task -> {
            PlayerRecord record = knownUuid != null
                    ? (plugin.getStore().isSyncOnJoinQuit()
                            ? plugin.getStore().reloadPlayer(knownUuid)
                            : plugin.getStore().get(knownUuid))
                    : plugin.getStore().findOrReloadPlayerByName(targetQuery);

            UUID resolvedUuid = record != null ? record.getUuid() : knownUuid;
            if (resolvedUuid == null) {
                sendOnSenderThread(sender, () -> sender.sendMessage("§cNo tracked record found for '" + targetQuery + "'."));
                return;
            }

            String displayName = (record != null && !record.getName().isBlank()) ? record.getName() : fallbackName;
            RewardsManager rewards = plugin.getRewardsManager();
            int currentStreak = rewards.getCurrentStreakIncludingToday(resolvedUuid);
            int longest = rewards.getLongestStreak(resolvedUuid);
            int cycleTarget = rewards.getCycleTarget();
            int totalDays = rewards.getTotalQualifiedDays(resolvedUuid);
            int completedCycles = rewards.getCompletedStreakCycles(resolvedUuid);
            int totalRewards = rewards.getTotalStreakRewardsClaimed(resolvedUuid);
            LocalDate lastQualified = rewards.getLastQualifiedDate(resolvedUuid);
            RewardDefinition nextReward = rewards.getNextStreakReward(resolvedUuid);
            int queued = rewards.getQueuedRewardCount(resolvedUuid);

            sendOnSenderThread(sender, () -> {
                sender.sendMessage("§8§m--------------------------------");
                sender.sendMessage("§6§lLogin Streak §8» §f" + displayName);
                sender.sendMessage("§7Current cycle streak: §6§l" + currentStreak + "§7/§e" + cycleTarget + " §7days");
                sender.sendMessage("§7Total qualified days: §a" + totalDays
                        + " §7(cycles: §e" + completedCycles + "§7, rewards claimed: §b" + totalRewards + "§7)");
                sender.sendMessage("§7Longest streak: §f" + longest + " days");
                sender.sendMessage("§7Last qualified: §f" + (lastQualified == null ? "None" : lastQualified));

                if (nextReward != null) {
                    int remaining = Math.max(0, nextReward.milestone() - currentStreak);
                    sender.sendMessage("§7Next reward: §eDay " + nextReward.milestone()
                            + " §7(" + nextReward.name() + ") in §e" + remaining + " §7qualifying day(s)");
                }
                if (queued > 0) {
                    sender.sendMessage("§7Queued rewards: §a" + queued + " §7(run §f/daily claim§7)");
                }
                sender.sendMessage("§8§m--------------------------------");
            });
        });
        return true;
    }

    private boolean handleRewards(CommandSender sender) {
        if (!sender.hasPermission("kzdailyrewards.command.rewards")) {
            sender.sendMessage("§cYou don't have permission.");
            return true;
        }

        RewardConfig config = plugin.getRewardsManager().getRewardConfig();
        UUID uuid = sender instanceof Player player ? player.getUniqueId() : null;
        int streak = uuid == null ? 0 : plugin.getRewardsManager().getCurrentStreakIncludingToday(uuid);
        Set<Integer> claimedStreak = uuid == null
                ? Set.of()
                : plugin.getRewardsManager().getClaimedStreakMilestones(uuid);

        sender.sendMessage("§8§m--------------------------------");
        sender.sendMessage("§b§lKzDailyRewards §7» §fStreak Milestones §7("
                + (uuid == null ? "Cycle: " + config.getCycleDays() + "d"
                        : "Cycle: " + streak + "/" + config.getCycleDays()
                                + " | Total days: " + plugin.getRewardsManager().getTotalQualifiedDays(uuid))
                + ")");
        for (RewardDefinition def : config.getStreakRewards().values()) {
            String tag;
            if (uuid == null) {
                tag = "§7•";
            } else if (claimedStreak.contains(def.milestone())) {
                tag = "§a[Claimed]";
            } else if (streak >= def.milestone()) {
                tag = "§e[Unlocked]";
            } else {
                tag = "§7[Day " + def.milestone() + "]";
            }
            sender.sendMessage(tag + " §bDay " + def.milestone() + " §7- §f" + def.name());
        }

        if (!config.getReferralRewards().isEmpty()) {
            sender.sendMessage("");
            int refTotal = 0;
            if (uuid != null) {
                Plugin refPlugin = plugin.getServer().getPluginManager().getPlugin("KibbelsReferals");
                if (refPlugin instanceof KibbelsReferalsPlugin kibbels && refPlugin.isEnabled()) {
                    refTotal = Math.max(0, kibbels.getTotalReferrals(uuid));
                }
            }
            sender.sendMessage("§b§lReferral Milestones §7("
                    + (uuid == null
                            ? "Cycle: " + config.getCycleReferrals()
                            : (config.isReferralResetAfterCycle()
                                    ? "Cycle: " + config.getReferralCycleProgress(refTotal)
                                            + "/" + config.getCycleReferrals() + " | Total: " + refTotal
                                    : "Total: " + refTotal))
                    + ")");
            Set<Integer> claimedRef = uuid == null
                    ? Set.of()
                    : plugin.getRewardsManager().getClaimedReferralMilestones(uuid);
            for (RewardDefinition def : config.getReferralRewards().values()) {
                String tag = uuid == null
                        ? "§7•"
                        : (claimedRef.contains(def.milestone()) ? "§a[Claimed]" : "§7[Locked]");
                sender.sendMessage(tag + " §b" + def.milestone() + " Referrals §7- §f" + def.name());
            }
        }

        GuildRewardConfig guildCfg = plugin.getRewardsManager().getGuildRewardConfig();
        BMCGuildsHook hook = plugin.getGuildsHook();
        if (hook != null && hook.isIntegrationEnabled() && guildCfg != null && guildCfg.isEnabled()) {
            if (!guildCfg.getGuildStreakRewards().isEmpty()) {
                sender.sendMessage("");
                sender.sendMessage("§d§lGuild Streak Milestones §7(rewards_guilds.yml)");
                for (GuildRewardConfig.GuildRewardEntry entry : guildCfg.getGuildStreakRewards().values()) {
                    sender.sendMessage("§7• §dDay " + entry.milestone() + " §7- §f" + entry.name());
                }
            }
            if (guildCfg.isSizeMilestonesEnabled() && !guildCfg.getSizeMilestones().isEmpty()) {
                sender.sendMessage("");
                sender.sendMessage("§d§lGuild Size Milestones §7(One-time per Guild ID)");
                for (GuildRewardConfig.GuildRewardEntry entry : guildCfg.getSizeMilestones().values()) {
                    sender.sendMessage("§7• §d" + entry.milestone() + " Members §7- §f" + entry.name());
                }
            }
        }
        sender.sendMessage("§8§m--------------------------------");
        return true;
    }

    private boolean handleClaim(CommandSender sender) {
        if (!sender.hasPermission("kzdailyrewards.command.claim")) {
            sender.sendMessage("§cYou don't have permission.");
            return true;
        }
        if (!(sender instanceof Player player)) {
            sender.sendMessage("§cOnly players can claim queued rewards.");
            return true;
        }

        plugin.getRewardsManager().deliverQueuedRewards(player, delivered -> sendOnSenderThread(sender, () -> {
            if (delivered <= 0) {
                sender.sendMessage("§7You have no queued rewards waiting to be claimed.");
            } else {
                sender.sendMessage("§aDelivered §f" + delivered + " §aqueued reward(s).");
            }
        }));
        return true;
    }

    private boolean handleRefer(CommandSender sender, String[] args) {
        if (args.length > 2) {
            sender.sendMessage("§cUsage: /daily refer [player]");
            return true;
        }

        String targetName;
        UUID knownUuid = null;
        if (args.length == 1) {
            if (!sender.hasPermission("kzdailyrewards.command.refer")) {
                sender.sendMessage("§cYou don't have permission.");
                return true;
            }
            if (!(sender instanceof Player player)) {
                sender.sendMessage("§cConsole usage: /daily refer <player>");
                return true;
            }
            targetName = player.getName();
            knownUuid = player.getUniqueId();
        } else {
            if (!sender.hasPermission("kzdailyrewards.command.refer.others")) {
                sender.sendMessage("§cYou don't have permission to view another player's referral progress.");
                return true;
            }
            targetName = args[1];
            Player online = plugin.getServer().getPlayerExact(targetName);
            if (online != null) {
                knownUuid = online.getUniqueId();
                targetName = online.getName();
            }
        }

        final UUID onlineUuid = knownUuid;
        final String queryName = targetName;
        plugin.getServer().getAsyncScheduler().runNow(plugin, task -> {
            UUID targetUuid = onlineUuid;
            String resolvedName = queryName;
            if (targetUuid == null) {
                PlayerRecord dailyRec = plugin.getStore().findOrReloadPlayerByName(queryName);
                if (dailyRec != null) {
                    targetUuid = dailyRec.getUuid();
                    if (!dailyRec.getName().isBlank()) {
                        resolvedName = dailyRec.getName();
                    }
                }
            } else if (plugin.getStore().isSyncOnJoinQuit()) {
                plugin.getStore().reloadPlayer(targetUuid);
            }

            Plugin referralsPlugin = plugin.getServer().getPluginManager().getPlugin("KibbelsReferals");
            int referrals = -1;
            if (referralsPlugin instanceof KibbelsReferalsPlugin kibbels && referralsPlugin.isEnabled()) {
                if (targetUuid == null) {
                    var refData = kibbels.repository().findOrLoadByName(queryName);
                    if (refData != null) {
                        targetUuid = refData.getUuid();
                        if (refData.getLastName() != null && !refData.getLastName().isBlank()) {
                            resolvedName = refData.getLastName();
                        }
                        referrals = refData.getTotalReferrals();
                    }
                } else {
                    var refData = kibbels.repository().reloadPlayer(targetUuid);
                    referrals = refData != null ? refData.getTotalReferrals() : kibbels.getTotalReferrals(targetUuid);
                }
            }

            if (targetUuid == null) {
                org.bukkit.OfflinePlayer cached = plugin.getServer().getOfflinePlayerIfCached(queryName);
                if (cached == null) {
                    cached = plugin.getServer().getOfflinePlayer(queryName);
                }
                targetUuid = cached.getUniqueId();
                if (cached.getName() != null && !cached.getName().isBlank()) {
                    resolvedName = cached.getName();
                }
            }

            final UUID finalUuid = targetUuid;
            final String finalName = resolvedName;
            if (referrals < 0) {
                Plugin placeholderPlugin = plugin.getServer().getPluginManager().getPlugin("PlaceholderAPI");
                if (placeholderPlugin == null || !placeholderPlugin.isEnabled()) {
                    sendOnSenderThread(sender, () -> sender.sendMessage("§cKibbelsReferals is unavailable."));
                    return;
                }
                org.bukkit.OfflinePlayer offlineTarget = plugin.getServer().getOfflinePlayer(finalUuid);
                try {
                    Class<?> papi = Class.forName("me.clip.placeholderapi.PlaceholderAPI");
                    var method = papi.getMethod("setPlaceholders", org.bukkit.OfflinePlayer.class, String.class);
                    String result = (String) method.invoke(null, offlineTarget, "%kibbelsreferals_referrals%");
                    if (result == null || result.isBlank() || result.equalsIgnoreCase("%kibbelsreferals_referrals%")) {
                        sendOnSenderThread(sender, () -> sender.sendMessage("§cKibbelsReferals referral placeholder is unavailable."));
                        return;
                    }
                    referrals = Integer.parseInt(result.trim());
                } catch (ReflectiveOperationException | NumberFormatException exception) {
                    sendOnSenderThread(sender, () -> sender.sendMessage("§cUnable to retrieve referral count."));
                    return;
                }
            }

            final int finalReferrals = referrals;
            RewardConfig config = plugin.getRewardsManager().getRewardConfig();
            Set<Integer> claimed = plugin.getRewardsManager().getClaimedReferralMilestones(finalUuid);
            RewardDefinition nextRef = config.getNextReferralReward(finalReferrals, claimed);
            int cycleProgress = config.getReferralCycleProgress(finalReferrals);
            int cycleTarget = config.getCycleReferrals();
            int completedCycles = config.getCompletedReferralCycles(finalReferrals);
            int totalRefRewards = plugin.getRewardsManager().getTotalReferralRewardsClaimed(finalUuid);

            sendOnSenderThread(sender, () -> {
                sender.sendMessage("§8§m--------------------------------");
                sender.sendMessage("§b§lKzDailyRewards §7» §fReferral Progress");
                sender.sendMessage("§7Player: §f" + finalName);
                if (config.isReferralResetAfterCycle()) {
                    sender.sendMessage("§7Current cycle: §b" + cycleProgress + "§7/§b" + cycleTarget
                            + " §7(Total referrals: §e" + finalReferrals
                            + "§7, cycles: §e" + completedCycles
                            + "§7, rewards claimed: §a" + totalRefRewards + "§7)");
                } else {
                    sender.sendMessage("§7Total referrals: §b" + finalReferrals
                            + " §7(rewards claimed: §a" + totalRefRewards + "§7)");
                }
                if (nextRef != null) {
                    sender.sendMessage("§7Next milestone: §b" + cycleProgress + "§7/§b" + nextRef.milestone()
                            + " §7(§f" + nextRef.name() + "§7)");
                    sender.sendMessage(cycleProgress >= nextRef.milestone() && !claimed.contains(nextRef.milestone())
                            ? "§aMilestone reached!"
                            : "§7More referrals needed in cycle: §e" + Math.max(0, nextRef.milestone() - cycleProgress));
                } else {
                    sender.sendMessage("§aAll configured referral milestones claimed!");
                }
                sender.sendMessage("§8§m--------------------------------");
            });
        });
        return true;
    }

    private void sendOnSenderThread(CommandSender sender, Runnable action) {
        if (sender instanceof Player player) {
            player.getScheduler().run(plugin, t -> action.run(), () -> {});
        } else {
            plugin.getServer().getGlobalRegionScheduler().execute(plugin, action);
        }
    }

    private boolean handleInfo(CommandSender sender) {
        if (!sender.hasPermission("kzdailyrewards.command.info")) {
            sender.sendMessage("§cYou don't have permission.");
            return true;
        }

        RewardConfig config = plugin.getRewardsManager().getRewardConfig();
        long reqSeconds = plugin.getTracker().getRequiredDailySeconds();

        sender.sendMessage("§8§m--------------------------------");
        sender.sendMessage("§b§lKzDailyRewards §7» §fPlugin Information");
        sender.sendMessage("§7Daily requirement: §b" + formatTime(reqSeconds));
        sender.sendMessage("§7Timezone: §f" + plugin.getTracker().getZoneId().getId());
        sender.sendMessage("§7Streak cycle: §b" + config.getCycleDays()
                + " days §7(" + config.getStreakRewards().size() + " streak, "
                + config.getReferralRewards().size() + " referral milestones)");
        sender.sendMessage("§7Storage backend: §f" + plugin.getStore().getStorageType());
        BMCGuildsHook hook = plugin.getGuildsHook();
        String guildStatus = (hook != null && hook.isIntegrationEnabled())
                ? (hook.isAvailable() ? "§aEnabled (BMCGuilds hooked)" : "§eEnabled (BMCGuilds not found)")
                : "§cDisabled in config.yml";
        sender.sendMessage("§7Guild integration: " + guildStatus);
        sender.sendMessage("§8§m--------------------------------");
        return true;
    }

    private boolean handleGuild(CommandSender sender, String[] args) {
        if (args.length > 2) {
            sender.sendMessage("§cUsage: /daily guild [player]");
            return true;
        }

        UUID targetUuid;
        String targetName;
        if (args.length == 1) {
            if (!sender.hasPermission("kzdailyrewards.command.guild")) {
                sender.sendMessage("§cYou don't have permission.");
                return true;
            }
            if (!(sender instanceof Player player)) {
                sender.sendMessage("§cConsole usage: /daily guild <player>");
                return true;
            }
            targetUuid = player.getUniqueId();
            targetName = player.getName();
        } else {
            if (!sender.hasPermission("kzdailyrewards.command.guild.others")) {
                sender.sendMessage("§cYou don't have permission to view another player's guild rewards.");
                return true;
            }
            Player online = plugin.getServer().getPlayerExact(args[1]);
            if (online == null) {
                sender.sendMessage("§cThat player must be online to inspect their guild rewards.");
                return true;
            }
            targetUuid = online.getUniqueId();
            targetName = online.getName();
        }

        BMCGuildsHook hook = plugin.getGuildsHook();
        if (hook == null || !hook.isIntegrationEnabled()) {
            sender.sendMessage("§cGuild integration is disabled in config.yml.");
            return true;
        }
        if (!hook.isAvailable()) {
            sender.sendMessage("§cBMCGuilds is not enabled on this server.");
            return true;
        }

        hook.fetchPlayerGuild(targetUuid).thenAccept(opt -> {
            Runnable send = () -> sendGuildSummary(sender, targetName, opt.orElse(null));
            if (sender instanceof Player senderPlayer) {
                senderPlayer.getScheduler().run(plugin, t -> send.run(), () -> {});
            } else {
                plugin.getServer().getGlobalRegionScheduler().execute(plugin, send);
            }
        });
        return true;
    }

    private void sendGuildSummary(
            CommandSender sender,
            String targetName,
            BMCGuildsHook.PlayerGuildSnapshot pg
    ) {
        sender.sendMessage("§8§m--------------------------------");
        sender.sendMessage("§d§lGuild Rewards §8» §f" + targetName);
        if (pg == null) {
            sender.sendMessage("§7Guild: §cNone (Join an ACTIVE guild to earn reward multipliers!)");
            sender.sendMessage("§8§m--------------------------------");
            return;
        }

        BMCGuildsHook.GuildSnapshot guild = pg.guild();
        RewardConfig rewardConfig = plugin.getRewardsManager().getRewardConfig();
        GuildMultiplierSettings multSettings = rewardConfig.getGuildMultipliers();
        GuildMultiplierSettings.MultiplierBreakdown breakdown = multSettings.evaluate(pg);
        GuildRewardConfig guildCfg = plugin.getRewardsManager().getGuildRewardConfig();
        GuildRecord record = plugin.getStore().getGuild(guild.guildId());

        int qualifiedToday = plugin.getRewardsManager().getGuildProcessor().countTodayQualifiedMembers(guild);
        int goal = guildCfg.computeEffectiveDailyGoal(guild.memberCount());
        int streak = record == null ? 0 : record.getCurrentStreak();
        int longest = record == null ? 0 : record.getLongestStreak();

        sender.sendMessage("§7Guild: §e" + guild.name() + " §8(ID: #" + guild.guildId() + ")");
        sender.sendMessage("§7Status: " + (guild.isEligible(true, false) ? "§a" : "§e") + guild.status().name()
                + " §7| Role: §f" + pg.role().name());
        sender.sendMessage("§7Members: §f" + guild.memberCount() + " §7(Online: §a" + guild.onlineMemberCount() + "§7)");
        sender.sendMessage("§7Reward multiplier: §d" + String.format(Locale.ROOT, "%.2fx", breakdown.totalMultiplier())
                + " §7(+" + breakdown.bonusPercent() + "% | guaranteed extra rolls: §e"
                + breakdown.guaranteedExtraRolls() + "§7, bonus roll chance: §e"
                + breakdown.fractionalChancePercent() + "%§7)");
        sender.sendMessage("§7Daily guild goal: §f" + qualifiedToday + "§7/§e" + goal
                + " §7qualified members today");
        int totalGuildDays = record == null ? 0 : record.getTotalQualifiedDays();
        int guildCycles = record == null ? 0 : record.getCompletedStreakCycles();
        sender.sendMessage("§7Guild streak: §6" + streak + " §7days (longest: §f" + longest
                + "§7, total days: §a" + totalGuildDays
                + "§7, cycles: §e" + guildCycles + "§7)");

        var nextSize = guildCfg.getNextSizeMilestone(
                guild.memberCount(),
                record == null ? Set.of() : record.getClaimedSizeMilestones()
        );
        if (nextSize != null) {
            sender.sendMessage("§7Next size milestone: §d" + nextSize.milestone() + " members §7(" + nextSize.name() + ")");
        }
        sender.sendMessage("§8§m--------------------------------");
    }

    private boolean handleVersion(CommandSender sender) {
        if (!sender.hasPermission("kzdailyrewards.command.version")) {
            sender.sendMessage("§cYou don't have permission.");
            return true;
        }
        sender.sendMessage("§bKzDailyRewards §7version §f" + plugin.getPluginMeta().getVersion());
        sender.sendMessage("§7Platform: §f" + plugin.getServer().getName());
        return true;
    }

    private boolean handleHelp(CommandSender sender) {
        if (!sender.hasPermission("kzdailyrewards.command.help")) {
            sender.sendMessage("§cYou don't have permission.");
            return true;
        }
        sender.sendMessage("§8§m--------------------------------");
        sender.sendMessage("§b§lKzDailyRewards §7» §fCommands");
        if (sender.hasPermission("kzdailyrewards.command.time")) {
            sender.sendMessage("§b/daily [time] §7- View today's active playtime");
        }
        if (sender.hasPermission("kzdailyrewards.command.streak")) {
            sender.sendMessage("§b/daily streak [player] §7- View login streak");
        }
        if (sender.hasPermission("kzdailyrewards.command.rewards")) {
            sender.sendMessage("§b/daily rewards §7- View configured milestones");
        }
        if (sender.hasPermission("kzdailyrewards.command.claim")) {
            sender.sendMessage("§b/daily claim §7- Claim queued online rewards");
        }
        if (sender.hasPermission("kzdailyrewards.command.refer")) {
            sender.sendMessage("§b/daily refer [player] §7- View referral progress");
        }
        if (sender.hasPermission("kzdailyrewards.command.guild")) {
            sender.sendMessage("§b/daily guild [player] §7- View guild multiplier & streak");
        }
        if (sender.hasPermission("kzdailyrewards.command.info")) {
            sender.sendMessage("§b/daily info §7- Plugin configuration summary");
        }
        if (sender.hasPermission("kzdailyrewards.command.version")) {
            sender.sendMessage("§b/daily version §7- Show version");
        }
        if (sender.hasPermission("kzdailyrewards.admin")) {
            sender.sendMessage("§e/dailyadmin §7- Admin management commands");
        }
        sender.sendMessage("§8§m--------------------------------");
        return true;
    }

    @Override
    public List<String> onTabComplete(
            @NotNull CommandSender sender,
            @NotNull Command command,
            @NotNull String alias,
            @NotNull String[] args
    ) {
        if (args.length == 1) {
            List<String> options = new ArrayList<>();
            if (sender.hasPermission("kzdailyrewards.command.time")) options.add("time");
            if (sender.hasPermission("kzdailyrewards.command.streak")) options.add("streak");
            if (sender.hasPermission("kzdailyrewards.command.rewards")) options.add("rewards");
            if (sender.hasPermission("kzdailyrewards.command.claim")) options.add("claim");
            if (sender.hasPermission("kzdailyrewards.command.refer")) options.add("refer");
            if (sender.hasPermission("kzdailyrewards.command.guild")) options.add("guild");
            if (sender.hasPermission("kzdailyrewards.command.info")) options.add("info");
            if (sender.hasPermission("kzdailyrewards.command.version")) options.add("version");
            if (sender.hasPermission("kzdailyrewards.command.help")) options.add("help");

            String prefix = args[0].toLowerCase(Locale.ROOT);
            return options.stream().filter(s -> s.startsWith(prefix)).toList();
        }

        if (args.length == 2) {
            String sub = args[0].toLowerCase(Locale.ROOT);
            if ((sub.equals("streak") && sender.hasPermission("kzdailyrewards.command.streak.others"))
                    || (sub.equals("refer") && sender.hasPermission("kzdailyrewards.command.refer.others"))
                    || (sub.equals("guild") && sender.hasPermission("kzdailyrewards.command.guild.others"))) {
                String prefix = args[1].toLowerCase(Locale.ROOT);
                return plugin.getServer().getOnlinePlayers().stream()
                        .map(Player::getName)
                        .filter(name -> name.toLowerCase(Locale.ROOT).startsWith(prefix))
                        .toList();
            }
        }

        return List.of();
    }

    private String formatTime(long seconds) {
        long hours = seconds / 3600L;
        long minutes = (seconds % 3600L) / 60L;
        long rem = seconds % 60L;
        if (hours > 0L) {
            return hours + "h " + minutes + "m " + rem + "s";
        }
        if (minutes > 0L) {
            return minutes + "m " + rem + "s";
        }
        return rem + "s";
    }
}
