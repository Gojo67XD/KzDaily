package com.kzdailyrewards.commands;

import com.kzdailyrewards.KzDailyRewardsPlugin;
import com.kzdailyrewards.integration.BMCGuildsHook;
import com.kzdailyrewards.model.DeliveryAction;
import com.kzdailyrewards.model.DeliveryStatus;
import com.kzdailyrewards.model.GuildDistribution;
import com.kzdailyrewards.model.GuildRecord;
import com.kzdailyrewards.model.PlayerRecord;
import com.kzdailyrewards.model.RewardDefinition;
import com.kzdailyrewards.model.RewardDelivery;
import com.kzdailyrewards.rewards.DeliveryMetrics;
import com.kzdailyrewards.rewards.RewardsManager;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;

public final class DailyAdminCommand implements TabExecutor {

    private final KzDailyRewardsPlugin plugin;

    public DailyAdminCommand(KzDailyRewardsPlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public boolean onCommand(
            @NotNull CommandSender sender,
            @NotNull Command command,
            @NotNull String label,
            @NotNull String[] args
    ) {
        if (!sender.hasPermission("kzdailyrewards.admin")) {
            sender.sendMessage("§cYou don't have permission.");
            return true;
        }

        if (args.length == 0) {
            return sendHelp(sender);
        }

        switch (args[0].toLowerCase(Locale.ROOT)) {
            case "stats" -> {
                if (!checkPerm(sender, "kzdailyrewards.command.admin.stats")) return true;
                return handleStats(sender, args);
            }
            case "debugtime" -> {
                if (!checkPerm(sender, "kzdailyrewards.command.admin.debugtime")) return true;
                return handleDebugTime(sender, args);
            }
            case "pending" -> {
                if (!checkPerm(sender, "kzdailyrewards.command.admin.pending")) return true;
                return handlePending(sender);
            }
            case "resolve" -> {
                if (!checkPerm(sender, "kzdailyrewards.command.admin.resolve")) return true;
                return handleResolve(sender, args);
            }
            case "setstreak" -> {
                if (!checkPerm(sender, "kzdailyrewards.command.admin.setstreak")) return true;
                return handleSetStreak(sender, args);
            }
            case "addstreak" -> {
                if (!checkPerm(sender, "kzdailyrewards.command.admin.addstreak")) return true;
                return handleAddStreak(sender, args);
            }
            case "resetstreak" -> {
                if (!checkPerm(sender, "kzdailyrewards.command.admin.resetstreak")) return true;
                return handleResetStreak(sender, args);
            }
            case "addtime" -> {
                if (!checkPerm(sender, "kzdailyrewards.command.admin.addtime")) return true;
                return handleAddTime(sender, args);
            }
            case "givereward" -> {
                if (!checkPerm(sender, "kzdailyrewards.command.admin.givereward")) return true;
                return handleGiveReward(sender, args);
            }
            case "guild" -> {
                if (!checkPerm(sender, "kzdailyrewards.command.admin.guild")) return true;
                return handleGuildAdmin(sender, args);
            }
            case "delivery" -> {
                if (!checkPerm(sender, "kzdailyrewards.command.admin.delivery")) return true;
                return handleDeliveryAdmin(sender, args);
            }
            case "queue" -> {
                if (!checkPerm(sender, "kzdailyrewards.command.admin.queue")) return true;
                return handleQueueStatus(sender, args);
            }
            case "process" -> {
                if (!checkPerm(sender, "kzdailyrewards.command.admin.process")) return true;
                return handleProcess(sender);
            }
            case "reload" -> {
                if (!checkPerm(sender, "kzdailyrewards.command.admin.reload")) return true;
                return handleReload(sender);
            }
            default -> {
                return sendHelp(sender);
            }
        }
    }

    private boolean checkPerm(CommandSender sender, String perm) {
        if (!sender.hasPermission(perm)) {
            sender.sendMessage("§cYou don't have permission (" + perm + ").");
            return false;
        }
        return true;
    }

    private boolean handleStats(CommandSender sender, String[] args) {
        if (args.length < 2) {
            sender.sendMessage("§cUsage: /dailyadmin stats <player>");
            return true;
        }

        resolvePlayerAsync(args[1], record -> {
            if (record == null) {
                sendOnSenderThread(sender, "§cNo tracked record found for '" + args[1] + "'.");
                return;
            }
            UUID uuid = record.getUuid();
            long todaySeconds = plugin.getTracker().getTodaySeconds(uuid);
            long sessionSeconds = plugin.getTracker().getSessionSeconds(uuid);
            boolean afk = plugin.getTracker().isAfk(uuid);
            boolean afkBypass = plugin.getTracker().hasAfkBypass(uuid);
            RewardsManager rewards = plugin.getRewardsManager();
            String name = record.getName().isBlank() ? args[1] : record.getName();

            sendOnSenderThread(sender, () -> {
                sender.sendMessage("§8§m--------------------------------");
                sender.sendMessage("§b§lKzDailyRewards Admin §7» §f" + name);
                sender.sendMessage("§7Today eligible: §a" + formatTime(todaySeconds)
                        + " §7(AFK: " + (afk ? "§cYes" : "§aNo")
                        + (afkBypass ? " §b[Bypass]" : "") + "§7)");
                sender.sendMessage("§7Current session: §f" + formatTime(sessionSeconds));
                sender.sendMessage("§7Streak: §6" + rewards.getCurrentStreakIncludingToday(uuid)
                        + "§7/§e" + rewards.getCycleTarget()
                        + " §7(saved: §f" + rewards.getCurrentStreak(uuid)
                        + "§7, longest: §f" + rewards.getLongestStreak(uuid) + "§7)");
                sender.sendMessage("§7Lifetime totals: §a" + rewards.getTotalQualifiedDays(uuid) + " qualified days"
                        + " §7| §e" + rewards.getCompletedStreakCycles(uuid) + " cycles"
                        + " §7| §b" + rewards.getTotalRewardsClaimed(uuid) + " rewards");
                sender.sendMessage("§7Seasonal keys: §e" + rewards.getStreakSeasonalKeys(uuid)
                        + " streak§7, §a" + rewards.getReferralSeasonalKeys(uuid) + " referral");
                sender.sendMessage("§7Queued rewards: §f" + rewards.getQueuedRewardCount(uuid));
                sender.sendMessage("§8§m--------------------------------");
            });
        });
        return true;
    }

    private boolean handleDebugTime(CommandSender sender, String[] args) {
        if (args.length != 3) {
            sender.sendMessage("§cUsage: /dailyadmin debugtime <player> <yyyy-mm-dd>");
            return true;
        }

        LocalDate date;
        try {
            date = LocalDate.parse(args[2]);
        } catch (DateTimeParseException exception) {
            sender.sendMessage("§cInvalid date. Use yyyy-mm-dd.");
            return true;
        }

        resolvePlayerAsync(args[1], record -> {
            if (record == null) {
                sendOnSenderThread(sender, "§cNo tracked record found for '" + args[1] + "'.");
                return;
            }
            UUID uuid = record.getUuid();
            long seconds = plugin.getTracker().getSeconds(uuid, date);
            long required = plugin.getTracker().getRequiredDailySeconds();
            String displayName = record.getName().isBlank() ? args[1] : record.getName();

            sendOnSenderThread(sender, () -> {
                sender.sendMessage("§8§m--------------------------------");
                sender.sendMessage("§b§lPlaytime Diagnostic §7» §f" + displayName);
                sender.sendMessage("§7Date: §f" + date);
                sender.sendMessage("§7Eligible time: §f" + seconds + "s (" + formatTime(seconds) + ")");
                sender.sendMessage("§7Required: §f" + required + "s (" + formatTime(required) + ")");
                sender.sendMessage(seconds >= required ? "§aStatus: QUALIFIED" : "§cStatus: NOT QUALIFIED");
                sender.sendMessage("§8§m--------------------------------");
            });
        });
        return true;
    }

    private boolean handlePending(CommandSender sender) {
        plugin.getServer().getAsyncScheduler().runNow(plugin, task -> {
            plugin.getStore().refreshStateFromBackend();
            List<RewardsManager.PendingClaim> claims = plugin.getRewardsManager().getPendingClaims();
            sendOnSenderThread(sender, () -> {
                sender.sendMessage("§8§m--------------------------------");
                sender.sendMessage("§b§lKzDailyRewards §7» §fPending Reward Claims");
                if (claims.isEmpty()) {
                    sender.sendMessage("§aNo pending reward claims.");
                    sender.sendMessage("§8§m--------------------------------");
                    return;
                }
                for (RewardsManager.PendingClaim claim : claims) {
                    sender.sendMessage("§f" + claim.playerName() + " §8(" + claim.uuid() + ")");
                    sender.sendMessage("  §7Reward ID: §f" + claim.rewardId());
                    sender.sendMessage("  §7Attempted: " + (claim.attempted() ? "§eYes (use /dailyadmin resolve)" : "§aNo"));
                }
                sender.sendMessage("§8§m--------------------------------");
            });
        });
        return true;
    }

    private boolean handleResolve(CommandSender sender, String[] args) {
        if (args.length < 2) {
            sender.sendMessage("§cUsage: /dailyadmin resolve <player>");
            return true;
        }
        resolvePlayerAsync(args[1], record -> {
            if (record == null) {
                sendOnSenderThread(sender, "§cNo tracked record found for '" + args[1] + "'.");
                return;
            }
            UUID uuid = record.getUuid();
            String displayName = record.getName().isBlank() ? args[1] : record.getName();
            boolean resolved = plugin.getRewardsManager().resolvePendingClaim(uuid);
            if (resolved) {
                plugin.getStore().savePlayerNow(uuid);
                sendOnSenderThread(sender, "§aCleared pending reward claim for §f" + displayName + "§a.");
            } else {
                sendOnSenderThread(sender, "§eNo pending reward claim found for §f" + displayName + "§e.");
            }
        });
        return true;
    }

    private boolean handleSetStreak(CommandSender sender, String[] args) {
        if (args.length < 3) {
            sender.sendMessage("§cUsage: /dailyadmin setstreak <player> <days>");
            return true;
        }
        int days;
        try {
            days = Integer.parseInt(args[2]);
        } catch (NumberFormatException exception) {
            sender.sendMessage("§cInvalid number: " + args[2]);
            return true;
        }
        resolvePlayerAsync(args[1], record -> {
            if (record == null) {
                sendOnSenderThread(sender, "§cNo tracked record found for '" + args[1] + "'.");
                return;
            }
            UUID uuid = record.getUuid();
            String displayName = record.getName().isBlank() ? args[1] : record.getName();
            plugin.getRewardsManager().setStreak(uuid, days);
            plugin.getStore().savePlayerNow(uuid);
            sendOnSenderThread(sender, "§aSet §f" + displayName + "§a's streak to §e" + Math.max(0, days) + " §adays.");
        });
        return true;
    }

    private boolean handleAddStreak(CommandSender sender, String[] args) {
        if (args.length < 3) {
            sender.sendMessage("§cUsage: /dailyadmin addstreak <player> <days>");
            return true;
        }
        int delta;
        try {
            delta = Integer.parseInt(args[2]);
        } catch (NumberFormatException exception) {
            sender.sendMessage("§cInvalid number: " + args[2]);
            return true;
        }
        resolvePlayerAsync(args[1], record -> {
            if (record == null) {
                sendOnSenderThread(sender, "§cNo tracked record found for '" + args[1] + "'.");
                return;
            }
            UUID uuid = record.getUuid();
            String displayName = record.getName().isBlank() ? args[1] : record.getName();
            int updated = plugin.getRewardsManager().addStreak(uuid, delta);
            plugin.getStore().savePlayerNow(uuid);
            sendOnSenderThread(sender, "§aUpdated §f" + displayName + "§a's streak to §e" + updated + " §adays.");
        });
        return true;
    }

    private boolean handleResetStreak(CommandSender sender, String[] args) {
        if (args.length < 2) {
            sender.sendMessage("§cUsage: /dailyadmin resetstreak <player>");
            return true;
        }
        resolvePlayerAsync(args[1], record -> {
            if (record == null) {
                sendOnSenderThread(sender, "§cNo tracked record found for '" + args[1] + "'.");
                return;
            }
            UUID uuid = record.getUuid();
            String displayName = record.getName().isBlank() ? args[1] : record.getName();
            plugin.getRewardsManager().resetStreak(uuid);
            plugin.getStore().savePlayerNow(uuid);
            sendOnSenderThread(sender, "§eReset streak and cycle milestones for §f" + displayName + "§e.");
        });
        return true;
    }

    private boolean handleAddTime(CommandSender sender, String[] args) {
        if (args.length < 3) {
            sender.sendMessage("§cUsage: /dailyadmin addtime <player> <minutes>");
            return true;
        }
        long minutes;
        try {
            minutes = Long.parseLong(args[2]);
        } catch (NumberFormatException exception) {
            sender.sendMessage("§cInvalid number: " + args[2]);
            return true;
        }
        if (minutes <= 0) {
            sender.sendMessage("§cMinutes must be > 0.");
            return true;
        }
        resolvePlayerAsync(args[1], record -> {
            if (record == null) {
                sendOnSenderThread(sender, "§cNo tracked record found for '" + args[1] + "'.");
                return;
            }
            UUID uuid = record.getUuid();
            String displayName = record.getName().isBlank() ? args[1] : record.getName();
            LocalDate today = LocalDate.now(plugin.getTracker().getZoneId());
            plugin.getTracker().addSeconds(uuid, today, minutes * 60L);
            plugin.getStore().savePlayerNow(uuid);
            sendOnSenderThread(sender, "§aAdded §e" + minutes + "m §aeligible playtime for §f" + displayName + " §atoday.");
        });
        return true;
    }

    private boolean handleGiveReward(CommandSender sender, String[] args) {
        if (args.length < 3) {
            sender.sendMessage("§cUsage: /dailyadmin givereward <player> <day>");
            return true;
        }
        Player target = plugin.getServer().getPlayerExact(args[1]);
        if (target == null) {
            sender.sendMessage("§cPlayer must be online to grant a test reward.");
            return true;
        }
        int day;
        try {
            day = Integer.parseInt(args[2]);
        } catch (NumberFormatException exception) {
            sender.sendMessage("§cInvalid day: " + args[2]);
            return true;
        }
        RewardDefinition def = plugin.getRewardsManager().getRewardConfig().getStreakReward(day);
        if (def == null) {
            sender.sendMessage("§cNo streak reward configured for Day " + day + ".");
            return true;
        }
        plugin.getServer().getAsyncScheduler().runNow(plugin, task -> {
            boolean ok = plugin.getRewardsManager().getRewardService().grantManualReward(target, def);
            String msg = ok
                    ? "§aGranted Day " + day + " (" + def.name() + ") to §f" + target.getName() + "§a."
                    : "§cFailed to grant Day " + day + " reward.";
            sendOnSenderThread(sender, msg);
        });
        return true;
    }

    private boolean handleProcess(CommandSender sender) {
        plugin.getServer().getAsyncScheduler().runNow(plugin, task -> {
            plugin.getRewardsManager().runScheduledProcessing();
            sendOnSenderThread(sender, "§aCompleted streak date rollover processing.");
        });
        sender.sendMessage("§7Running completed-date streak processing asynchronously...");
        return true;
    }

    private boolean handleGuildAdmin(CommandSender sender, String[] args) {
        if (args.length < 2) {
            sender.sendMessage("§cUsage: /dailyadmin guild <info <guildId|name|player>|status <guildId>|rollover <guildId> [date]|setstreak <guildId> <days>|resetstreak <guildId>|checksize>");
            return true;
        }

        BMCGuildsHook hook = plugin.getGuildsHook();
        if (hook == null || !hook.isIntegrationEnabled()) {
            sender.sendMessage("§cGuild integration is disabled in config.yml (integrations.guilds.enabled: false).");
            return true;
        }
        String sub = args[1].toLowerCase(Locale.ROOT);
        switch (sub) {
            case "status" -> {
                if (args.length < 3) {
                    sender.sendMessage("§cUsage: /dailyadmin guild status <guildId>");
                    return true;
                }
                long guildId;
                try {
                    guildId = Long.parseLong(args[2]);
                } catch (NumberFormatException exception) {
                    sender.sendMessage("§cInvalid guildId.");
                    return true;
                }
                plugin.getServer().getAsyncScheduler().runNow(plugin, t -> {
                    GuildRecord record = plugin.getStore().reloadGuild(guildId);
                    List<GuildDistribution> dists = plugin.getStore().findGuildDistributions(guildId, null);
                    sendOnSenderThread(sender, () -> {
                        sender.sendMessage("§8§m--------------------------------");
                        sender.sendMessage("§d§lGuild Status §8» §f#" + guildId);
                        if (record != null) {
                            sender.sendMessage("§7Streak: §6" + record.getCurrentStreak()
                                    + " §7(longest: §f" + record.getLongestStreak()
                                    + "§7, lastProcessed: §f" + record.getLastProcessedDate()
                                    + "§7, distributions accounted: §a" + record.getTotalRewardsGranted() + "§7)");
                        }
                        if (dists.isEmpty()) {
                            sender.sendMessage("§7No distribution history found for guild #" + guildId + ".");
                        } else {
                            int shown = 0;
                            for (GuildDistribution gd : dists) {
                                if (shown++ >= 5) break;
                                sender.sendMessage("§7• §f" + gd.distributionId()
                                        + " §7[" + gd.status() + "] ok=§a" + gd.successfulRecipients()
                                        + "§7/§f" + gd.totalRecipients()
                                        + " fail=§c" + gd.failedRecipients()
                                        + " §7pend=§e" + gd.pendingRecipients()
                                        + " §7global=§f" + gd.globalCommandStatus());
                            }
                        }
                        sender.sendMessage("§8§m--------------------------------");
                    });
                });
                return true;
            }
            case "rollover" -> {
                if (args.length < 3) {
                    sender.sendMessage("§cUsage: /dailyadmin guild rollover <guildId> [yyyy-mm-dd]");
                    return true;
                }
                long guildId;
                try {
                    guildId = Long.parseLong(args[2]);
                } catch (NumberFormatException exception) {
                    sender.sendMessage("§cInvalid guildId.");
                    return true;
                }
                LocalDate targetDate = LocalDate.now(plugin.getTracker().getZoneId()).minusDays(1);
                if (args.length >= 4) {
                    try {
                        targetDate = LocalDate.parse(args[3]);
                    } catch (DateTimeParseException exception) {
                        sender.sendMessage("§cInvalid date. Use yyyy-mm-dd.");
                        return true;
                    }
                }
                if (!hook.isAvailable()) {
                    sender.sendMessage("§cBMCGuilds is not enabled.");
                    return true;
                }
                LocalDate finalDate = targetDate;
                hook.fetchGuildSnapshot(guildId).thenAccept(opt -> {
                    if (opt.isEmpty()) {
                        sendOnSenderThread(sender, "§cGuild #" + guildId + " not found in BMCGuilds MySQL.");
                        return;
                    }
                    var snap = opt.get();
                    var guildCfg = plugin.getRewardsManager().getGuildRewardConfig();
                    boolean ran = plugin.getRewardsManager().getGuildProcessor().processGuildRollover(snap, finalDate, guildCfg);
                    sendOnSenderThread(sender, ran
                            ? "§aCompleted/resumed guild rollover for #" + guildId + " (" + snap.name() + ") on " + finalDate + "."
                            : "§eGuild rollover could not acquire lease or was skipped for #" + guildId + " on " + finalDate + ".");
                });
                return true;
            }
            case "checksize" -> {
                if (!hook.isAvailable()) {
                    sender.sendMessage("§cBMCGuilds is not enabled.");
                    return true;
                }
                plugin.getServer().getAsyncScheduler().runNow(plugin, t -> {
                    int unlocked = plugin.getRewardsManager().getGuildProcessor().checkSizeMilestones();
                    sendOnSenderThread(sender, "§aChecked guild size milestones; unlocked §e" + unlocked + " §amile-stone(s).");
                });
                return true;
            }
            case "info" -> {
                if (args.length < 3) {
                    sender.sendMessage("§cUsage: /dailyadmin guild info <guildId|name|player>");
                    return true;
                }
                String query = args[2];
                try {
                    long guildId = Long.parseLong(query);
                    if (!hook.isAvailable()) {
                        plugin.getServer().getAsyncScheduler().runNow(plugin, t -> {
                            GuildRecord local = plugin.getStore().reloadGuild(guildId);
                            if (local == null) {
                                sendOnSenderThread(sender, "§cNo stored record for guild #" + guildId + ".");
                            } else {
                                sendOnSenderThread(sender, () -> sendGuildAdminDetails(sender, null, local));
                            }
                        });
                        return true;
                    }
                    hook.fetchGuildSnapshot(guildId).thenAccept(opt -> {
                        if (opt.isPresent()) {
                            var snap = opt.get();
                            GuildRecord record = plugin.getStore().reloadGuild(snap.guildId());
                            sendOnSenderThread(sender, () -> sendGuildAdminDetails(sender, snap, record));
                        } else {
                            sendOnSenderThread(sender, "§cGuild #" + guildId + " not found in BMCGuilds MySQL.");
                        }
                    });
                    return true;
                } catch (NumberFormatException ignored) {
                }

                if (!hook.isAvailable()) {
                    sender.sendMessage("§cBMCGuilds is not enabled.");
                    return true;
                }

                hook.findGuildsByName(query).thenAccept(matches -> {
                    if (matches.size() == 1) {
                        var snap = matches.get(0);
                        GuildRecord record = plugin.getStore().reloadGuild(snap.guildId());
                        sendOnSenderThread(sender, () -> sendGuildAdminDetails(sender, snap, record));
                    } else if (matches.size() > 1) {
                        sendOnSenderThread(sender, () -> {
                            sender.sendMessage("§eMultiple guilds share name '" + query + "'. Use unique guild ID:");
                            for (var g : matches) {
                                sender.sendMessage(" §7- §f#" + g.guildId() + " §e" + g.name()
                                        + " §7(status=" + g.status() + ", members=" + g.memberCount() + ")");
                            }
                        });
                    } else {
                        Player onlineTarget = plugin.getServer().getPlayerExact(query);
                        PlayerRecord rec = onlineTarget != null
                                ? plugin.getStore().reloadPlayer(onlineTarget.getUniqueId())
                                : plugin.getStore().findOrReloadPlayerByName(query);
                        UUID playerUuid = rec != null ? rec.getUuid()
                                : (onlineTarget != null ? onlineTarget.getUniqueId() : null);
                        if (playerUuid == null) {
                            sendOnSenderThread(sender, "§cNo guild or tracked player found matching '" + query + "'.");
                            return;
                        }
                        hook.fetchPlayerGuild(playerUuid).thenAccept(opt -> {
                            if (opt.isEmpty()) {
                                sendOnSenderThread(sender, "§cPlayer '" + query + "' is not in a guild.");
                            } else {
                                var snap = opt.get().guild();
                                GuildRecord record = plugin.getStore().reloadGuild(snap.guildId());
                                sendOnSenderThread(sender, () -> sendGuildAdminDetails(sender, snap, record));
                            }
                        });
                    }
                });
                return true;
            }
            case "setstreak" -> {
                if (args.length < 4) {
                    sender.sendMessage("§cUsage: /dailyadmin guild setstreak <guildId> <days>");
                    return true;
                }
                long guildId;
                int days;
                try {
                    guildId = Long.parseLong(args[2]);
                    days = Integer.parseInt(args[3]);
                } catch (NumberFormatException exception) {
                    sender.sendMessage("§cInvalid guildId or days.");
                    return true;
                }
                plugin.getServer().getAsyncScheduler().runNow(plugin, t -> {
                    plugin.getStore().reloadGuild(guildId);
                    plugin.getRewardsManager().setGuildStreak(guildId, "Guild#" + guildId, days);
                    plugin.getStore().saveGuildNow(guildId);
                    sendOnSenderThread(sender, "§aSet streak for guild #" + guildId + " to §e" + Math.max(0, days) + " §adays.");
                });
                return true;
            }
            case "resetstreak" -> {
                if (args.length < 3) {
                    sender.sendMessage("§cUsage: /dailyadmin guild resetstreak <guildId>");
                    return true;
                }
                long guildId;
                try {
                    guildId = Long.parseLong(args[2]);
                } catch (NumberFormatException exception) {
                    sender.sendMessage("§cInvalid guildId.");
                    return true;
                }
                plugin.getServer().getAsyncScheduler().runNow(plugin, t -> {
                    plugin.getStore().reloadGuild(guildId);
                    boolean reset = plugin.getRewardsManager().resetGuildStreak(guildId);
                    if (reset) {
                        plugin.getStore().saveGuildNow(guildId);
                        sendOnSenderThread(sender, "§eReset streak and claimed guild streak milestones for guild #" + guildId + ".");
                    } else {
                        sendOnSenderThread(sender, "§cNo guild record found for guild #" + guildId + ".");
                    }
                });
                return true;
            }
            default -> {
                sender.sendMessage("§cUsage: /dailyadmin guild <info <guildId|name|player>|status <guildId>|rollover <guildId> [date]|setstreak <guildId> <days>|resetstreak <guildId>|checksize>");
                return true;
            }
        }
    }

    private boolean handleDeliveryAdmin(CommandSender sender, String[] args) {
        if (args.length < 2) {
            sender.sendMessage("§cUsage: /dailyadmin delivery <<delivery_id>|retry <delivery_id>|cancel <delivery_id> [reason]>");
            return true;
        }
        String sub = args[1].toLowerCase(Locale.ROOT);
        if ("retry".equals(sub)) {
            if (args.length < 3) {
                sender.sendMessage("§cUsage: /dailyadmin delivery retry <delivery_id>");
                return true;
            }
            String deliveryId = args[2];
            String operator = sender.getName();
            plugin.getServer().getAsyncScheduler().runNow(plugin, task -> {
                Optional<RewardDelivery> before = plugin.getStore().loadDelivery(deliveryId);
                if (before.isEmpty()) {
                    sendOnSenderThread(sender, "§cDelivery not found: " + deliveryId);
                    return;
                }
                if (before.get().status() == DeliveryStatus.COMPLETED) {
                    sendOnSenderThread(sender, "§eDelivery " + deliveryId + " is already COMPLETED and cannot be re-executed.");
                    return;
                }
                if (!plugin.getStore().adminRecoverDelivery(deliveryId, operator)) {
                    sendOnSenderThread(sender, "§cCould not mark delivery " + deliveryId + " for retry (status=" + before.get().status() + ").");
                    return;
                }
                plugin.getLogger().info("Admin retry initiated delivery_id=" + deliveryId + " operator=" + operator);
                var outcome = plugin.getRewardsManager().getRewardService().deliverDeliveryById(deliveryId);
                sendOnSenderThread(sender, "§aTriggered manual recovery for §f" + deliveryId + "§a (completed actions preserved). Outcome: §e" + outcome);
            });
            return true;
        }
        if ("cancel".equals(sub)) {
            if (args.length < 3) {
                sender.sendMessage("§cUsage: /dailyadmin delivery cancel <delivery_id> [reason]");
                return true;
            }
            String deliveryId = args[2];
            String reason = args.length > 3
                    ? String.join(" ", Arrays.copyOfRange(args, 3, args.length))
                    : "Cancelled by administrator";
            String operator = sender.getName();
            plugin.getServer().getAsyncScheduler().runNow(plugin, task -> {
                boolean cancelled = plugin.getStore().adminCancelDelivery(deliveryId, operator, reason);
                if (cancelled) {
                    plugin.getLogger().warning("Admin cancelled delivery_id=" + deliveryId + " operator=" + operator + " reason=" + reason);
                    sendOnSenderThread(sender, "§eCancelled delivery §f" + deliveryId + " §e(audit trail saved).");
                } else {
                    sendOnSenderThread(sender, "§cDelivery not found or already terminal: " + deliveryId);
                }
            });
            return true;
        }

        String deliveryId = args[1];
        plugin.getServer().getAsyncScheduler().runNow(plugin, task -> {
            Optional<RewardDelivery> opt = plugin.getStore().loadDelivery(deliveryId);
            if (opt.isEmpty()) {
                sendOnSenderThread(sender, "§cNo delivery found with ID '" + deliveryId + "'.");
                return;
            }
            RewardDelivery d = opt.get();
            sendOnSenderThread(sender, () -> {
                sender.sendMessage("§8§m--------------------------------");
                sender.sendMessage("§b§lDelivery §8» §f" + d.deliveryId());
                sender.sendMessage("§7Player: §f" + d.playerName() + " §8(" + d.playerUuid() + ")");
                sender.sendMessage("§7Reward: §f" + d.rewardId() + " §7(" + d.rewardName() + ")");
                sender.sendMessage("§7Status: §e" + d.status() + " §7| Attempts: §f" + d.attemptCount()
                        + " §7| Server: §f" + (d.processingServer().isBlank() ? "-" : d.processingServer()));
                if (!d.lastError().isBlank()) {
                    sender.sendMessage("§7Last error: §c" + d.lastError());
                }
                for (DeliveryAction a : d.actions()) {
                    sender.sendMessage("  §7#" + a.actionIndex() + " [" + a.status() + "] §f"
                            + a.actionType() + " §7(" + a.actionId() + ")");
                }
                sender.sendMessage("§8§m--------------------------------");
            });
        });
        return true;
    }

    private boolean handleQueueStatus(CommandSender sender, String[] args) {
        if (args.length >= 2 && !args[1].equalsIgnoreCase("status")) {
            sender.sendMessage("§cUsage: /dailyadmin queue status");
            return true;
        }
        plugin.getServer().getAsyncScheduler().runNow(plugin, task -> {
            Map<DeliveryStatus, Long> counts = plugin.getStore().countDeliveriesByStatus();
            DeliveryMetrics m = plugin.getStore().getMetrics();
            var incompleteGuildDists = plugin.getStore().findIncompleteGuildDistributions(50);
            sendOnSenderThread(sender, () -> {
                sender.sendMessage("§8§m--------------------------------");
                sender.sendMessage("§b§lKzDailyRewards Queue & Metrics");
                sender.sendMessage("§7Storage: §f" + plugin.getStore().getStorageType()
                        + " §7(" + plugin.getStore().getLockingCapability().name() + ")");
                sender.sendMessage("§7Deliveries: §ePENDING=" + counts.getOrDefault(DeliveryStatus.PENDING, 0L)
                        + " §bPROCESSING=" + counts.getOrDefault(DeliveryStatus.PROCESSING, 0L)
                        + " §6PARTIAL=" + counts.getOrDefault(DeliveryStatus.PARTIALLY_DELIVERED, 0L)
                        + " §eRETRY=" + counts.getOrDefault(DeliveryStatus.RETRY_PENDING, 0L));
                sender.sendMessage("§7Terminal: §aCOMPLETED=" + counts.getOrDefault(DeliveryStatus.COMPLETED, 0L)
                        + " §cFAILED=" + counts.getOrDefault(DeliveryStatus.FAILED, 0L));
                sender.sendMessage("§7Metrics: §fretries=" + m.getDeliveryRetries()
                        + " avgMs=" + String.format(Locale.ROOT, "%.1f", m.getAverageDeliveryLatencyMillis())
                        + " expiredLeases=" + m.getExpiredLeasesRecovered()
                        + " queueErrors=" + m.getQueuePersistenceErrors());
                sender.sendMessage("§7Guild dists: §acompleted=" + m.getCompletedGuildDistributions()
                        + " §epartial/incomplete=" + incompleteGuildDists.size());
                sender.sendMessage("§8§m--------------------------------");
            });
        });
        return true;
    }

    private void sendGuildAdminDetails(
            CommandSender sender,
            BMCGuildsHook.GuildSnapshot snap,
            GuildRecord record
    ) {
        long id = snap != null ? snap.guildId() : record.getGuildId();
        String name = snap != null ? snap.name() : record.getName();
        sender.sendMessage("§8§m--------------------------------");
        sender.sendMessage("§d§lGuild Admin §8» §e" + name + " §7(#" + id + ")");
        if (snap != null) {
            sender.sendMessage("§7Status: §f" + snap.status() + " §7| Tax: §f" + snap.taxStatus()
                    + " §7| Members: §f" + snap.memberCount() + " (Online: " + snap.onlineMemberCount() + ")");
            sender.sendMessage("§7Qualified today: §a"
                    + plugin.getRewardsManager().getGuildProcessor().countTodayQualifiedMembers(snap)
                    + "§7/§e" + plugin.getRewardsManager().getGuildRewardConfig().computeEffectiveDailyGoal(snap.memberCount()));
        }
        if (record != null) {
            sender.sendMessage("§7Guild streak: §6" + record.getCurrentStreak()
                    + " §7(longest: §f" + record.getLongestStreak()
                    + "§7, total qualified: §a" + record.getTotalQualifiedDays()
                    + "§7, cycles: §e" + record.getCompletedStreakCycles()
                    + "§7, last qualified: §f"
                    + (record.getLastQualifiedDate() == null ? "Never" : record.getLastQualifiedDate()) + "§7)");
            sender.sendMessage("§7Claimed size milestones: §f" + record.getClaimedSizeMilestones());
            sender.sendMessage("§7Claimed streak milestones: §f" + record.getClaimedStreakMilestones());
            sender.sendMessage("§7Rewards dispatched: §f" + record.getTotalRewardsGranted());
        } else {
            sender.sendMessage("§7No reward history recorded yet for this guild ID.");
        }
        sender.sendMessage("§8§m--------------------------------");
    }

    private boolean handleReload(CommandSender sender) {
        plugin.getServer().getAsyncScheduler().runNow(plugin, task -> {
            plugin.getRewardsManager().reload();
            plugin.rescheduleSaveTask();
            var config = plugin.getRewardsManager().getRewardConfig();
            var guildCfg = plugin.getRewardsManager().getGuildRewardConfig();
            sendOnSenderThread(sender, "§aReloaded config.yml, rewards.yml (§f"
                    + config.getStreakRewards().size() + " streak§a, §f"
                    + config.getReferralRewards().size() + " referral§a), and rewards_guilds.yml (§f"
                    + guildCfg.getGuildStreakRewards().size() + " guild streak§a, §f"
                    + guildCfg.getSizeMilestones().size() + " guild size§a).");
        });
        return true;
    }

    private void sendOnSenderThread(CommandSender sender, String msg) {
        sendOnSenderThread(sender, () -> sender.sendMessage(msg));
    }

    private void sendOnSenderThread(CommandSender sender, Runnable action) {
        if (sender instanceof Player player) {
            player.getScheduler().run(plugin, t -> action.run(), () -> {});
        } else {
            plugin.getServer().getGlobalRegionScheduler().execute(plugin, action);
        }
    }

    private boolean sendHelp(CommandSender sender) {
        sender.sendMessage("§8§m--------------------------------");
        sender.sendMessage("§b§lKzDailyRewards Admin Commands");
        sender.sendMessage("§e/dailyadmin stats <player> §7- Full player diagnostics");
        sender.sendMessage("§e/dailyadmin debugtime <player> <yyyy-mm-dd> §7- Check date playtime");
        sender.sendMessage("§e/dailyadmin pending §7| §eresolve <player> §7- Pending claims");
        sender.sendMessage("§e/dailyadmin delivery <id|retry <id>|cancel <id> [reason]>");
        sender.sendMessage("§e/dailyadmin queue status §7- Delivery queue counts & metrics");
        sender.sendMessage("§e/dailyadmin setstreak|addstreak <player> <days>");
        sender.sendMessage("§e/dailyadmin resetstreak <player> §7| §eaddtime <player> <min>");
        sender.sendMessage("§e/dailyadmin givereward <player> <day> §7| §eguild <info|status|rollover|...> §7| §eprocess §7| §ereload");
        sender.sendMessage("§8§m--------------------------------");
        return true;
    }

    private void resolvePlayerAsync(String playerName, Consumer<PlayerRecord> callback) {
        Player online = plugin.getServer().getPlayerExact(playerName);
        UUID onlineUuid = online != null ? online.getUniqueId() : null;
        String onlineName = online != null ? online.getName() : null;
        plugin.getServer().getAsyncScheduler().runNow(plugin, task -> {
            PlayerRecord record = onlineUuid != null
                    ? plugin.getStore().reloadPlayer(onlineUuid)
                    : plugin.getStore().findOrReloadPlayerByName(playerName);
            if (record == null && onlineUuid != null) {
                record = plugin.getStore().getOrCreate(onlineUuid, onlineName);
            }
            callback.accept(record);
        });
    }

    @Override
    public List<String> onTabComplete(
            @NotNull CommandSender sender,
            @NotNull Command command,
            @NotNull String alias,
            @NotNull String[] args
    ) {
        if (!sender.hasPermission("kzdailyrewards.admin")) {
            return List.of();
        }

        if (args.length == 1) {
            List<String> subs = new ArrayList<>();
            if (sender.hasPermission("kzdailyrewards.command.admin.stats")) subs.add("stats");
            if (sender.hasPermission("kzdailyrewards.command.admin.debugtime")) subs.add("debugtime");
            if (sender.hasPermission("kzdailyrewards.command.admin.pending")) subs.add("pending");
            if (sender.hasPermission("kzdailyrewards.command.admin.resolve")) subs.add("resolve");
            if (sender.hasPermission("kzdailyrewards.command.admin.setstreak")) subs.add("setstreak");
            if (sender.hasPermission("kzdailyrewards.command.admin.addstreak")) subs.add("addstreak");
            if (sender.hasPermission("kzdailyrewards.command.admin.resetstreak")) subs.add("resetstreak");
            if (sender.hasPermission("kzdailyrewards.command.admin.addtime")) subs.add("addtime");
            if (sender.hasPermission("kzdailyrewards.command.admin.givereward")) subs.add("givereward");
            if (sender.hasPermission("kzdailyrewards.command.admin.guild")) subs.add("guild");
            if (sender.hasPermission("kzdailyrewards.command.admin.delivery")) subs.add("delivery");
            if (sender.hasPermission("kzdailyrewards.command.admin.queue")) subs.add("queue");
            if (sender.hasPermission("kzdailyrewards.command.admin.process")) subs.add("process");
            if (sender.hasPermission("kzdailyrewards.command.admin.reload")) subs.add("reload");
            String prefix = args[0].toLowerCase(Locale.ROOT);
            return subs.stream().filter(s -> s.startsWith(prefix)).toList();
        }

        if (args.length == 2) {
            String sub = args[0].toLowerCase(Locale.ROOT);
            if (sub.equals("guild") && sender.hasPermission("kzdailyrewards.command.admin.guild")) {
                String prefix = args[1].toLowerCase(Locale.ROOT);
                return List.of("info", "status", "rollover", "setstreak", "resetstreak", "checksize").stream()
                        .filter(s -> s.startsWith(prefix))
                        .toList();
            }
            if (sub.equals("delivery") && sender.hasPermission("kzdailyrewards.command.admin.delivery")) {
                String prefix = args[1].toLowerCase(Locale.ROOT);
                return List.of("retry", "cancel").stream().filter(s -> s.startsWith(prefix)).toList();
            }
            if (sub.equals("queue") && sender.hasPermission("kzdailyrewards.command.admin.queue")) {
                return List.of("status");
            }
            if (!sub.equals("pending") && !sub.equals("process") && !sub.equals("reload")
                    && !sub.equals("guild") && !sub.equals("delivery") && !sub.equals("queue")) {
                String prefix = args[1].toLowerCase(Locale.ROOT);
                return plugin.getServer().getOnlinePlayers().stream()
                        .map(Player::getName)
                        .filter(n -> n.toLowerCase(Locale.ROOT).startsWith(prefix))
                        .toList();
            }
        }

        if (args.length == 3) {
            String sub = args[0].toLowerCase(Locale.ROOT);
            if (sub.equals("debugtime")) {
                return List.of(LocalDate.now(plugin.getTracker().getZoneId()).toString());
            }
            if (sub.equals("givereward")) {
                return plugin.getRewardsManager().getRewardConfig().getStreakRewards().keySet().stream()
                        .map(String::valueOf)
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
