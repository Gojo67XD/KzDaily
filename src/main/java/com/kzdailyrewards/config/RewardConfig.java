package com.kzdailyrewards.config;

import com.kzdailyrewards.model.RewardDefinition;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.NavigableMap;
import java.util.Set;
import java.util.TreeMap;

public final class RewardConfig {

    private final boolean resetAfterCycle;
    private final int cycleDays;
    private final boolean referralResetAfterCycle;
    private final int cycleReferrals;
    private final NavigableMap<Integer, RewardDefinition> streakRewards;
    private final NavigableMap<Integer, RewardDefinition> referralRewards;
    private final GuildMultiplierSettings guildMultipliers;

    private RewardConfig(
            boolean resetAfterCycle,
            int cycleDays,
            boolean referralResetAfterCycle,
            int cycleReferrals,
            NavigableMap<Integer, RewardDefinition> streakRewards,
            NavigableMap<Integer, RewardDefinition> referralRewards,
            GuildMultiplierSettings guildMultipliers
    ) {
        this.resetAfterCycle = resetAfterCycle;
        this.cycleDays = cycleDays;
        this.referralResetAfterCycle = referralResetAfterCycle;
        this.cycleReferrals = cycleReferrals;
        this.streakRewards = Collections.unmodifiableNavigableMap(streakRewards);
        this.referralRewards = Collections.unmodifiableNavigableMap(referralRewards);
        this.guildMultipliers = guildMultipliers;
    }

    public static RewardConfig load(JavaPlugin plugin) {
        File rewardsFile = new File(plugin.getDataFolder(), "rewards.yml");
        if (!rewardsFile.exists()) {
            plugin.saveResource("rewards.yml", false);
        }

        FileConfiguration mainConfig = plugin.getConfig();
        YamlConfiguration rewardsYaml = YamlConfiguration.loadConfiguration(rewardsFile);

        boolean resetAfterCycle = rewardsYaml.getBoolean("streak-rewards.reset-after-cycle", true);
        int configuredCycleDays = Math.max(0, rewardsYaml.getInt("streak-rewards.cycle-days", 0));

        NavigableMap<Integer, RewardDefinition> streakMap = parseSection(
                plugin,
                rewardsYaml.getConfigurationSection("streak-rewards.days"),
                "Day "
        );

        if (streakMap.isEmpty()) {
            int fallbackDays = Math.max(1, mainConfig.getInt("login-streak.reward-streak-days", 30));
            String fallbackCommand = mainConfig.getString(
                    "rewards.seasonal-key.command",
                    "pcrates giveKey seasonal {player} 1"
            );
            String fallbackMsg = mainConfig.getString(
                    "notifications.streak-reward.message",
                    "&6&lStreak Reward! &7You've received &e1 Seasonal Key &7for completing your streak!"
            );
            List<String> cmds = (fallbackCommand == null || fallbackCommand.isBlank())
                    ? List.of()
                    : List.of(fallbackCommand);
            streakMap.put(fallbackDays, new RewardDefinition(
                    fallbackDays,
                    "Day " + fallbackDays + " Reward",
                    cmds,
                    fallbackMsg,
                    "",
                    false,
                    true
            ));
        }

        int resolvedCycleDays = configuredCycleDays > 0
                ? configuredCycleDays
                : (streakMap.isEmpty() ? 30 : streakMap.lastKey());

        boolean referralResetAfterCycle = rewardsYaml.getBoolean("referral-rewards.reset-after-cycle", true);
        int configuredCycleReferrals = Math.max(0, rewardsYaml.getInt("referral-rewards.cycle-referrals", 0));

        NavigableMap<Integer, RewardDefinition> referralMap = parseSection(
                plugin,
                rewardsYaml.getConfigurationSection("referral-rewards.milestones"),
                "Referral "
        );

        if (referralMap.isEmpty()) {
            int fallbackRefs = Math.max(1, mainConfig.getInt("referrals.required-qualified-referrals", 10));
            String fallbackCommand = mainConfig.getString(
                    "referrals.reward-command",
                    "pcrates giveKey seasonal {player} 1"
            );
            String fallbackMsg = mainConfig.getString(
                    "notifications.referral-reward.message",
                    "&a&lReferral Reward! &7You've received a Seasonal Key for reaching the referral milestone!"
            );
            List<String> cmds = (fallbackCommand == null || fallbackCommand.isBlank())
                    ? List.of()
                    : List.of(fallbackCommand);
            referralMap.put(fallbackRefs, new RewardDefinition(
                    fallbackRefs,
                    fallbackRefs + " Referrals",
                    cmds,
                    fallbackMsg,
                    "",
                    false,
                    true
            ));
        }

        int resolvedCycleReferrals = configuredCycleReferrals > 0
                ? configuredCycleReferrals
                : (referralMap.isEmpty() ? 10 : referralMap.lastKey());

        GuildMultiplierSettings guildMultipliers = GuildMultiplierSettings.load(
                rewardsYaml.getConfigurationSection("guild-multipliers")
        );

        return new RewardConfig(
                resetAfterCycle,
                resolvedCycleDays,
                referralResetAfterCycle,
                resolvedCycleReferrals,
                streakMap,
                referralMap,
                guildMultipliers
        );
    }

    private static NavigableMap<Integer, RewardDefinition> parseSection(
            JavaPlugin plugin,
            ConfigurationSection section,
            String defaultPrefix
    ) {
        NavigableMap<Integer, RewardDefinition> map = new TreeMap<>();
        if (section == null) {
            return map;
        }

        for (String key : section.getKeys(false)) {
            int milestone;
            try {
                milestone = Integer.parseInt(key.trim());
            } catch (NumberFormatException exception) {
                plugin.getLogger().warning("Skipping non-numeric milestone '" + key + "' in rewards.yml.");
                continue;
            }

            if (milestone <= 0) {
                plugin.getLogger().warning("Skipping milestone <= 0 (" + key + ") in rewards.yml.");
                continue;
            }

            ConfigurationSection entry = section.getConfigurationSection(key);
            if (entry == null) {
                continue;
            }

            String name = entry.getString("name", defaultPrefix + milestone);
            List<String> commands = new ArrayList<>();
            for (String cmd : entry.getStringList("commands")) {
                if (cmd != null && !cmd.isBlank()) {
                    commands.add(cmd);
                }
            }
            if (commands.isEmpty()) {
                String single = entry.getString("command", "");
                if (single != null && !single.isBlank()) {
                    commands.add(single);
                }
            }

            List<String> bonusCommands = new ArrayList<>();
            for (String cmd : entry.getStringList("bonus-commands")) {
                if (cmd != null && !cmd.isBlank()) {
                    bonusCommands.add(cmd);
                }
            }

            List<String> items = new ArrayList<>();
            for (String item : entry.getStringList("items")) {
                if (item != null && !item.isBlank()) {
                    items.add(item);
                }
            }
            double money = Math.max(0.0, entry.getDouble("money", 0.0));

            String message = entry.getString("message", "");
            String broadcast = entry.getString("broadcast", "");
            boolean requireOnline = entry.getBoolean("require-online", false);
            boolean countAsKey = entry.getBoolean("count-as-seasonal-key", false);
            boolean applyGuildMult = entry.getBoolean("apply-guild-multiplier", true);
            double bonusChanceMult = Math.max(0.0, entry.getDouble("bonus-chance-multiplier", 1.0));

            map.put(milestone, new RewardDefinition(
                    milestone,
                    name,
                    commands,
                    bonusCommands,
                    items,
                    money,
                    message,
                    broadcast,
                    requireOnline,
                    countAsKey,
                    applyGuildMult,
                    bonusChanceMult
            ));
        }

        return map;
    }

    public boolean isResetAfterCycle() {
        return resetAfterCycle;
    }

    public int getCycleDays() {
        return cycleDays;
    }

    public boolean isReferralResetAfterCycle() {
        return referralResetAfterCycle;
    }

    public int getCycleReferrals() {
        return cycleReferrals;
    }

    public int getReferralCycleProgress(int totalReferrals) {
        int clamped = Math.max(0, totalReferrals);
        if (!referralResetAfterCycle || cycleReferrals <= 0) {
            return clamped;
        }
        return clamped % cycleReferrals;
    }

    public int getEffectiveReferralEventProgress(int totalReferrals) {
        int clamped = Math.max(0, totalReferrals);
        if (clamped == 0) {
            return 0;
        }
        if (!referralResetAfterCycle || cycleReferrals <= 0) {
            return clamped;
        }
        return ((clamped - 1) % cycleReferrals) + 1;
    }

    public int getCompletedReferralCycles(int totalReferrals) {
        if (!referralResetAfterCycle || cycleReferrals <= 0 || totalReferrals <= 0) {
            return 0;
        }
        return totalReferrals / cycleReferrals;
    }

    public RewardDefinition getStreakReward(int day) {
        return streakRewards.get(day);
    }

    public NavigableMap<Integer, RewardDefinition> getStreakRewards() {
        return streakRewards;
    }

    public NavigableMap<Integer, RewardDefinition> getReferralRewards() {
        return referralRewards;
    }

    public GuildMultiplierSettings getGuildMultipliers() {
        return guildMultipliers;
    }

    public RewardDefinition getNextStreakReward(int currentStreak, Set<Integer> claimedDays) {
        for (RewardDefinition def : streakRewards.values()) {
            if (def.milestone() > currentStreak
                    || (def.milestone() == currentStreak && !claimedDays.contains(def.milestone()))) {
                return def;
            }
        }
        return streakRewards.isEmpty() ? null : streakRewards.firstEntry().getValue();
    }

    public RewardDefinition getNextReferralReward(int currentReferrals, Set<Integer> claimedMilestones) {
        int progress = getReferralCycleProgress(currentReferrals);
        for (RewardDefinition def : referralRewards.values()) {
            if (def.milestone() > progress
                    || (def.milestone() == progress && !claimedMilestones.contains(def.milestone()))) {
                return def;
            }
        }
        return (referralResetAfterCycle && !referralRewards.isEmpty())
                ? referralRewards.firstEntry().getValue()
                : null;
    }
}
