package com.kzdailyrewards.integration;

import com.kzdailyrewards.KzDailyRewardsPlugin;
import com.kzdailyrewards.config.GuildMultiplierSettings;
import com.kzdailyrewards.config.GuildRewardConfig;
import com.kzdailyrewards.config.RewardConfig;
import com.kzdailyrewards.integration.BMCGuildsHook;
import com.kzdailyrewards.model.GuildRecord;
import com.kzdailyrewards.model.PlayerRecord;
import com.kzdailyrewards.model.RewardDefinition;
import me.clip.placeholderapi.expansion.PlaceholderExpansion;
import org.bukkit.OfflinePlayer;
import org.jetbrains.annotations.NotNull;

import java.time.LocalDate;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

public final class KzDailyRewardsExpansion extends PlaceholderExpansion {

    private final KzDailyRewardsPlugin plugin;
    private final String identifier;

    public KzDailyRewardsExpansion(KzDailyRewardsPlugin plugin) {
        this(plugin, "kzdailyrewards");
    }

    public KzDailyRewardsExpansion(KzDailyRewardsPlugin plugin, String identifier) {
        this.plugin = plugin;
        this.identifier = identifier;
    }

    @Override
    public @NotNull String getIdentifier() {
        return identifier;
    }

    @Override
    public @NotNull String getAuthor() {
        return "Kz1eu";
    }

    @Override
    public @NotNull String getVersion() {
        return plugin.getPluginMeta().getVersion();
    }

    @Override
    public boolean persist() {
        return true;
    }

    @Override
    public String onRequest(OfflinePlayer player, @NotNull String params) {
        String key = params.toLowerCase(Locale.ROOT);

        if (key.startsWith("top_streak_name_")) {
            return topName(parsePositiveInt(key.substring("top_streak_name_".length())));
        }
        if (key.startsWith("top_streak_days_")) {
            return topStreak(parsePositiveInt(key.substring("top_streak_days_".length())));
        }
        if (key.startsWith("top_guild_streak_name_")) {
            return topGuildName(parsePositiveInt(key.substring("top_guild_streak_name_".length())));
        }
        if (key.startsWith("top_guild_streak_id_")) {
            return topGuildId(parsePositiveInt(key.substring("top_guild_streak_id_".length())));
        }
        if (key.startsWith("top_guild_streak_days_")) {
            return topGuildStreak(parsePositiveInt(key.substring("top_guild_streak_days_".length())));
        }

        if (player == null) {
            return "";
        }

        UUID uuid = player.getUniqueId();
        long todaySeconds = plugin.getTracker().getTodaySeconds(uuid);
        long requiredSeconds = plugin.getTracker().getRequiredDailySeconds();
        long sessionSeconds = plugin.getTracker().getSessionSeconds(uuid);
        int streakIncludingToday = plugin.getRewardsManager().getCurrentStreakIncludingToday(uuid);
        int cycleTarget = plugin.getRewardsManager().getCycleTarget();

        return switch (key) {
            case "time" -> formatClock(todaySeconds);
            case "time_formatted" -> formatDuration(todaySeconds);
            case "time_seconds" -> Long.toString(todaySeconds);
            case "time_minutes" -> Long.toString(todaySeconds / 60L);
            case "session_time" -> formatClock(sessionSeconds);
            case "session_seconds" -> Long.toString(sessionSeconds);
            case "required_seconds" -> Long.toString(requiredSeconds);
            case "required_minutes" -> Long.toString(requiredSeconds / 60L);
            case "remaining_seconds" -> Long.toString(Math.max(0L, requiredSeconds - todaySeconds));
            case "remaining_minutes" -> {
                long rem = Math.max(0L, requiredSeconds - todaySeconds);
                yield Long.toString((rem + 59L) / 60L);
            }
            case "progress_percent" -> {
                int pct = (int) Math.min(100L, (todaySeconds * 100L) / Math.max(1L, requiredSeconds));
                yield Integer.toString(pct);
            }
            case "qualify" -> todaySeconds >= requiredSeconds ? "Qualified" : "Not Qualified";
            case "qualified" -> Boolean.toString(todaySeconds >= requiredSeconds);
            case "afk" -> Boolean.toString(plugin.getTracker().isAfk(uuid));
            case "afk_bypass" -> Boolean.toString(plugin.getTracker().hasAfkBypass(uuid));
            case "total_days_tracked" -> Integer.toString(plugin.getStore().getTrackedDates(uuid).size());
            case "timezone" -> plugin.getTracker().getZoneId().getId();

            case "streak" -> Integer.toString(streakIncludingToday);
            case "saved_streak" -> Integer.toString(plugin.getRewardsManager().getCurrentStreak(uuid));
            case "longest_streak" -> Integer.toString(plugin.getRewardsManager().getLongestStreak(uuid));
            case "total_qualified_days" -> Integer.toString(plugin.getRewardsManager().getTotalQualifiedDays(uuid));
            case "completed_cycles", "streak_cycles" -> Integer.toString(plugin.getRewardsManager().getCompletedStreakCycles(uuid));
            case "total_streak_rewards" -> Integer.toString(plugin.getRewardsManager().getTotalStreakRewardsClaimed(uuid));
            case "total_referral_rewards" -> Integer.toString(plugin.getRewardsManager().getTotalReferralRewardsClaimed(uuid));
            case "total_rewards_claimed" -> Integer.toString(plugin.getRewardsManager().getTotalRewardsClaimed(uuid));
            case "referral_cycle_progress" -> {
                int totalRefs = fetchReferralCount(uuid);
                yield Integer.toString(plugin.getRewardsManager().getRewardConfig().getReferralCycleProgress(totalRefs));
            }
            case "referral_cycle_target" -> Integer.toString(plugin.getRewardsManager().getReferralCycleTarget());
            case "referral_total" -> Integer.toString(fetchReferralCount(uuid));
            case "referral_cycles" -> {
                int totalRefs = fetchReferralCount(uuid);
                yield Integer.toString(plugin.getRewardsManager().getRewardConfig().getCompletedReferralCycles(totalRefs));
            }
            case "last_qualified_date" -> {
                LocalDate last = plugin.getRewardsManager().getLastQualifiedDate(uuid);
                yield last == null ? "Never" : last.toString();
            }
            case "streak_keys" -> Integer.toString(plugin.getRewardsManager().getStreakSeasonalKeys(uuid));
            case "referral_keys" -> Integer.toString(plugin.getRewardsManager().getReferralSeasonalKeys(uuid));
            case "total_keys" -> Integer.toString(
                    plugin.getRewardsManager().getStreakSeasonalKeys(uuid)
                            + plugin.getRewardsManager().getReferralSeasonalKeys(uuid)
            );
            case "cycle_target" -> Integer.toString(cycleTarget);
            case "cycle_progress_percent" -> {
                int pct = (int) Math.min(100L, (streakIncludingToday * 100L) / Math.max(1, cycleTarget));
                yield Integer.toString(pct);
            }
            case "next_reward_day" -> {
                RewardDefinition next = plugin.getRewardsManager().getNextStreakReward(uuid);
                yield next == null ? "0" : Integer.toString(next.milestone());
            }
            case "days_until_reward" -> {
                RewardDefinition next = plugin.getRewardsManager().getNextStreakReward(uuid);
                yield next == null ? "0" : Integer.toString(Math.max(0, next.milestone() - streakIncludingToday));
            }
            case "next_reward_name" -> {
                RewardDefinition next = plugin.getRewardsManager().getNextStreakReward(uuid);
                yield next == null ? "None" : next.name();
            }
            case "queued_rewards" -> Integer.toString(plugin.getRewardsManager().getQueuedRewardCount(uuid));
            case "claimed_milestones" -> {
                Set<Integer> claimed = plugin.getRewardsManager().getClaimedStreakMilestones(uuid);
                if (claimed.isEmpty()) {
                    yield "None";
                }
                StringBuilder sb = new StringBuilder();
                for (Integer day : claimed) {
                    if (!sb.isEmpty()) sb.append(", ");
                    sb.append(day);
                }
                yield sb.toString();
            }
            case "streak_rank" -> Integer.toString(streakRank(uuid));
            case "guild_id", "guild_name", "guild_status", "guild_role",
                 "guild_size", "guild_online", "guild_multiplier", "guild_multiplier_percent",
                 "guild_bonus_percent", "guild_bonus_chance", "guild_streak",
                 "guild_longest_streak", "guild_total_qualified_days", "guild_completed_cycles",
                 "guild_daily_qualified", "guild_daily_goal",
                 "guild_daily_qualified_status", "guild_next_streak_day",
                 "guild_next_size_milestone" -> resolveGuildPlaceholder(uuid, key);
            default -> null;
        };
    }

    private int fetchReferralCount(UUID uuid) {
        var refPlugin = plugin.getServer().getPluginManager().getPlugin("KibbelsReferals");
        if (refPlugin instanceof com.kibbelsreferals.KibbelsReferalsPlugin kibbels && refPlugin.isEnabled()) {
            return Math.max(0, kibbels.getTotalReferrals(uuid));
        }
        return 0;
    }

    private String resolveGuildPlaceholder(UUID uuid, String key) {
        var hook = plugin.getGuildsHook();
        Optional<BMCGuildsHook.PlayerGuildSnapshot> opt =
                hook == null ? Optional.empty() : hook.getCachedPlayerGuild(uuid);

        RewardConfig rewardConfig = plugin.getRewardsManager().getRewardConfig();
        GuildMultiplierSettings multSettings = rewardConfig == null
                ? GuildMultiplierSettings.disabled()
                : rewardConfig.getGuildMultipliers();
        GuildMultiplierSettings.MultiplierBreakdown breakdown = multSettings.evaluate(opt.orElse(null));

        if (opt.isEmpty()) {
            return switch (key) {
                case "guild_id", "guild_size", "guild_online", "guild_bonus_percent",
                     "guild_bonus_chance", "guild_streak", "guild_longest_streak",
                     "guild_total_qualified_days", "guild_completed_cycles",
                     "guild_daily_qualified", "guild_daily_goal", "guild_next_streak_day",
                     "guild_next_size_milestone" -> "0";
                case "guild_multiplier" -> "1.00";
                case "guild_multiplier_percent" -> "100%";
                case "guild_daily_qualified_status" -> "No Guild";
                case "guild_status", "guild_role" -> "NONE";
                case "guild_name" -> "None";
                default -> "";
            };
        }

        BMCGuildsHook.PlayerGuildSnapshot playerGuild = opt.get();
        BMCGuildsHook.GuildSnapshot guild = playerGuild.guild();
        GuildRecord record = plugin.getStore().getGuild(guild.guildId());
        GuildRewardConfig guildCfg = plugin.getRewardsManager().getGuildRewardConfig();

        int guildStreak = record == null ? 0 : record.getCurrentStreak();
        int guildLongest = record == null ? 0 : record.getLongestStreak();
        int qualifiedToday = plugin.getRewardsManager().getGuildProcessor().countTodayQualifiedMembers(guild);
        int goal = guildCfg == null ? 0 : guildCfg.computeEffectiveDailyGoal(guild.memberCount());
        boolean dailyQualified = guildCfg != null && guildCfg.isDailyGoalEnabled()
                && guild.memberCount() >= guildCfg.getMinGuildSize()
                && qualifiedToday >= goal;

        return switch (key) {
            case "guild_id" -> Long.toString(guild.guildId());
            case "guild_name" -> guild.name();
            case "guild_status" -> guild.status().name();
            case "guild_role" -> playerGuild.role().name();
            case "guild_size" -> Integer.toString(guild.memberCount());
            case "guild_online" -> Integer.toString(guild.onlineMemberCount());
            case "guild_multiplier" -> String.format(Locale.ROOT, "%.2f", breakdown.totalMultiplier());
            case "guild_multiplier_percent" -> Math.round(breakdown.totalMultiplier() * 100.0) + "%";
            case "guild_bonus_percent" -> Integer.toString(breakdown.bonusPercent());
            case "guild_bonus_chance" -> Integer.toString(breakdown.fractionalChancePercent());
            case "guild_streak" -> Integer.toString(guildStreak);
            case "guild_longest_streak" -> Integer.toString(guildLongest);
            case "guild_total_qualified_days" -> Integer.toString(record == null ? 0 : record.getTotalQualifiedDays());
            case "guild_completed_cycles" -> Integer.toString(record == null ? 0 : record.getCompletedStreakCycles());
            case "guild_daily_qualified" -> Integer.toString(qualifiedToday);
            case "guild_daily_goal" -> Integer.toString(goal);
            case "guild_daily_qualified_status" -> dailyQualified ? "Qualified" : "Not Qualified";
            case "guild_next_streak_day" -> {
                if (guildCfg == null) yield "0";
                var next = guildCfg.getNextGuildStreakReward(
                        guildStreak,
                        record == null ? Set.of() : record.getClaimedStreakMilestones()
                );
                yield next == null ? "0" : Integer.toString(next.milestone());
            }
            case "guild_next_size_milestone" -> {
                if (guildCfg == null) yield "0";
                var next = guildCfg.getNextSizeMilestone(
                        guild.memberCount(),
                        record == null ? Set.of() : record.getClaimedSizeMilestones()
                );
                yield next == null ? "0" : Integer.toString(next.milestone());
            }
            default -> "";
        };
    }

    private List<GuildRecord> sortedGuildsByStreak() {
        return plugin.getStore().getState().getGuilds().values().stream()
                .filter(g -> g.getCurrentStreak() > 0)
                .sorted(Comparator.comparingInt(GuildRecord::getCurrentStreak)
                        .reversed()
                        .thenComparingLong(GuildRecord::getGuildId))
                .toList();
    }

    private String topGuildName(int pos) {
        if (pos <= 0) return "";
        List<GuildRecord> top = sortedGuildsByStreak();
        if (pos > top.size()) return "None";
        String name = top.get(pos - 1).getName();
        return name.isBlank() ? ("Guild#" + top.get(pos - 1).getGuildId()) : name;
    }

    private String topGuildId(int pos) {
        if (pos <= 0) return "0";
        List<GuildRecord> top = sortedGuildsByStreak();
        if (pos > top.size()) return "0";
        return Long.toString(top.get(pos - 1).getGuildId());
    }

    private String topGuildStreak(int pos) {
        if (pos <= 0) return "0";
        List<GuildRecord> top = sortedGuildsByStreak();
        if (pos > top.size()) return "0";
        return Integer.toString(top.get(pos - 1).getCurrentStreak());
    }

    private List<PlayerRecord> sortedByStreak() {
        return plugin.getStore().getAllRecords().stream()
                .filter(r -> plugin.getRewardsManager().getCurrentStreakIncludingToday(r.getUuid()) > 0)
                .sorted(Comparator.comparingInt(
                                (PlayerRecord r) -> plugin.getRewardsManager().getCurrentStreakIncludingToday(r.getUuid()))
                        .reversed()
                        .thenComparing(PlayerRecord::getName, String.CASE_INSENSITIVE_ORDER))
                .toList();
    }

    private int streakRank(UUID uuid) {
        if (plugin.getRewardsManager().getCurrentStreakIncludingToday(uuid) <= 0) {
            return 0;
        }
        int rank = 1;
        for (PlayerRecord record : sortedByStreak()) {
            if (record.getUuid().equals(uuid)) {
                return rank;
            }
            rank++;
        }
        return 0;
    }

    private String topName(int pos) {
        if (pos <= 0) {
            return "";
        }
        List<PlayerRecord> top = sortedByStreak();
        if (pos > top.size()) {
            return "None";
        }
        String name = top.get(pos - 1).getName();
        return name.isBlank() ? "Unknown" : name;
    }

    private String topStreak(int pos) {
        if (pos <= 0) {
            return "0";
        }
        List<PlayerRecord> top = sortedByStreak();
        if (pos > top.size()) {
            return "0";
        }
        return Integer.toString(
                plugin.getRewardsManager().getCurrentStreakIncludingToday(top.get(pos - 1).getUuid())
        );
    }

    private static int parsePositiveInt(String raw) {
        try {
            return Integer.parseInt(raw);
        } catch (NumberFormatException exception) {
            return -1;
        }
    }

    private static String formatClock(long seconds) {
        long hours = seconds / 3600L;
        long minutes = (seconds % 3600L) / 60L;
        long rem = seconds % 60L;
        return String.format("%02d:%02d:%02d", hours, minutes, rem);
    }

    private static String formatDuration(long seconds) {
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
