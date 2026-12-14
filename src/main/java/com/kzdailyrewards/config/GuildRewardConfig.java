package com.kzdailyrewards.config;

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.NavigableMap;
import java.util.Set;
import java.util.TreeMap;

/**
 * Configuration loader for rewards_guilds.yml.
 */
public final class GuildRewardConfig {

    public enum RecipientMode {
        QUALIFIED_ONLY,
        ALL_ELIGIBLE,
        ONLINE_ONLY;

        public static RecipientMode parse(String raw) {
            if (raw == null || raw.isBlank()) {
                return ALL_ELIGIBLE;
            }
            return switch (raw.trim().toUpperCase(Locale.ROOT)) {
                case "QUALIFIED_ONLY", "QUALIFIED" -> QUALIFIED_ONLY;
                case "ONLINE_ONLY", "ONLINE" -> ONLINE_ONLY;
                default -> ALL_ELIGIBLE;
            };
        }
    }

    public record GuildRewardEntry(
            int milestone,
            String name,
            List<String> globalCommands,
            List<String> commands,
            List<String> bonusCommands,
            List<String> items,
            double money,
            boolean applyGuildMultiplier,
            double bonusChanceMultiplier,
            boolean requireOnline,
            boolean countAsSeasonalKey,
            String message,
            String broadcast
    ) {

        public GuildRewardEntry {
            name = (name == null || name.isBlank()) ? ("Milestone " + milestone) : name;
            globalCommands = globalCommands == null ? List.of() : List.copyOf(globalCommands);
            commands = commands == null ? List.of() : List.copyOf(commands);
            bonusCommands = bonusCommands == null ? List.of() : List.copyOf(bonusCommands);
            items = items == null ? List.of() : List.copyOf(items);
            money = Math.max(0.0, money);
            bonusChanceMultiplier = Math.max(0.0, bonusChanceMultiplier);
            message = message == null ? "" : message;
            broadcast = broadcast == null ? "" : broadcast;
        }
    }

    private final boolean enabled;
    private final boolean requireActiveStatus;
    private final boolean requireTaxNotDue;
    private final int minMembershipHours;
    private final int minGuildSize;
    private final boolean knownPlayersOnly;
    private final RecipientMode recipientMode;
    private final boolean useRewardsYmlMultipliers;
    private final GuildMultiplierSettings overrideMultipliers;

    private final boolean dailyGoalEnabled;
    private final int minQualifiedMembers;
    private final int minQualifiedPercent;
    private final GuildRewardEntry dailyGoalReward;

    private final boolean resetAfterCycle;
    private final int cycleDays;
    private final NavigableMap<Integer, GuildRewardEntry> guildStreakRewards;

    private final boolean sizeMilestonesEnabled;
    private final int sizeCheckIntervalSeconds;
    private final boolean onlyHighestTierPerCheck;
    private final NavigableMap<Integer, GuildRewardEntry> sizeMilestones;

    private GuildRewardConfig(
            boolean enabled,
            boolean requireActiveStatus,
            boolean requireTaxNotDue,
            int minMembershipHours,
            int minGuildSize,
            boolean knownPlayersOnly,
            RecipientMode recipientMode,
            boolean useRewardsYmlMultipliers,
            GuildMultiplierSettings overrideMultipliers,
            boolean dailyGoalEnabled,
            int minQualifiedMembers,
            int minQualifiedPercent,
            GuildRewardEntry dailyGoalReward,
            boolean resetAfterCycle,
            int cycleDays,
            NavigableMap<Integer, GuildRewardEntry> guildStreakRewards,
            boolean sizeMilestonesEnabled,
            int sizeCheckIntervalSeconds,
            boolean onlyHighestTierPerCheck,
            NavigableMap<Integer, GuildRewardEntry> sizeMilestones
    ) {
        this.enabled = enabled;
        this.requireActiveStatus = requireActiveStatus;
        this.requireTaxNotDue = requireTaxNotDue;
        this.minMembershipHours = minMembershipHours;
        this.minGuildSize = minGuildSize;
        this.knownPlayersOnly = knownPlayersOnly;
        this.recipientMode = recipientMode;
        this.useRewardsYmlMultipliers = useRewardsYmlMultipliers;
        this.overrideMultipliers = overrideMultipliers;
        this.dailyGoalEnabled = dailyGoalEnabled;
        this.minQualifiedMembers = minQualifiedMembers;
        this.minQualifiedPercent = minQualifiedPercent;
        this.dailyGoalReward = dailyGoalReward;
        this.resetAfterCycle = resetAfterCycle;
        this.cycleDays = cycleDays;
        this.guildStreakRewards = Collections.unmodifiableNavigableMap(guildStreakRewards);
        this.sizeMilestonesEnabled = sizeMilestonesEnabled;
        this.sizeCheckIntervalSeconds = sizeCheckIntervalSeconds;
        this.onlyHighestTierPerCheck = onlyHighestTierPerCheck;
        this.sizeMilestones = Collections.unmodifiableNavigableMap(sizeMilestones);
    }

    public static GuildRewardConfig load(JavaPlugin plugin) {
        File file = new File(plugin.getDataFolder(), "rewards_guilds.yml");
        if (!file.exists()) {
            plugin.saveResource("rewards_guilds.yml", false);
        }

        YamlConfiguration yaml = YamlConfiguration.loadConfiguration(file);
        boolean enabled = yaml.getBoolean("enabled", true);
        boolean requireActive = yaml.getBoolean("settings.require-active-status", true);
        boolean requireTaxNotDue = yaml.getBoolean("settings.require-tax-not-due", false);
        int minHours = Math.max(0, yaml.getInt("settings.min-membership-hours", 12));
        int minSize = Math.max(1, yaml.getInt("settings.min-guild-size", 2));
        boolean knownPlayersOnly = yaml.getBoolean("settings.known-players-only", true);
        RecipientMode recipientMode = RecipientMode.parse(yaml.getString("settings.recipient-mode", "ALL_ELIGIBLE"));
        boolean useRewardsYmlMult = yaml.getBoolean("settings.use-rewards-yml-multipliers", true);
        GuildMultiplierSettings overrideMult = GuildMultiplierSettings.load(
                yaml.getConfigurationSection("guild-multipliers")
        );

        ConfigurationSection dailySec = yaml.getConfigurationSection("daily-goal");
        boolean dailyGoalEnabled = dailySec == null || dailySec.getBoolean("enabled", true);
        int minQualifiedMembers = dailySec == null ? 3 : Math.max(1, dailySec.getInt("min-qualified-members", 3));
        int minQualifiedPercent = dailySec == null ? 0 : Math.max(0, Math.min(100, dailySec.getInt("min-qualified-percent", 0)));
        GuildRewardEntry dailyReward = parseEntry(0, dailySec, "Guild Daily Goal");

        boolean resetAfterCycle = yaml.getBoolean("guild-streak-rewards.reset-after-cycle", true);
        int configuredCycle = Math.max(0, yaml.getInt("guild-streak-rewards.cycle-days", 0));
        NavigableMap<Integer, GuildRewardEntry> streakMap = parseSection(
                plugin,
                yaml.getConfigurationSection("guild-streak-rewards.days"),
                "Guild Day "
        );
        int resolvedCycle = configuredCycle > 0
                ? configuredCycle
                : (streakMap.isEmpty() ? 14 : streakMap.lastKey());

        boolean sizeEnabled = yaml.getBoolean("size-milestones.enabled", true);
        int checkInterval = Math.max(30, yaml.getInt("size-milestones.check-interval-seconds", 300));
        boolean onlyHighestTier = yaml.getBoolean("size-milestones.only-highest-tier-per-check", true);
        NavigableMap<Integer, GuildRewardEntry> sizeMap = parseSection(
                plugin,
                yaml.getConfigurationSection("size-milestones.tiers"),
                "Guild Size "
        );

        return new GuildRewardConfig(
                enabled,
                requireActive,
                requireTaxNotDue,
                minHours,
                minSize,
                knownPlayersOnly,
                recipientMode,
                useRewardsYmlMult,
                overrideMult,
                dailyGoalEnabled,
                minQualifiedMembers,
                minQualifiedPercent,
                dailyReward,
                resetAfterCycle,
                resolvedCycle,
                streakMap,
                sizeEnabled,
                checkInterval,
                onlyHighestTier,
                sizeMap
        );
    }

    private static NavigableMap<Integer, GuildRewardEntry> parseSection(
            JavaPlugin plugin,
            ConfigurationSection section,
            String prefix
    ) {
        NavigableMap<Integer, GuildRewardEntry> map = new TreeMap<>();
        if (section == null) {
            return map;
        }
        for (String key : section.getKeys(false)) {
            int milestone;
            try {
                milestone = Integer.parseInt(key.trim());
            } catch (NumberFormatException exception) {
                plugin.getLogger().warning("Skipping non-numeric guild milestone '" + key + "' in rewards_guilds.yml.");
                continue;
            }
            if (milestone <= 0) {
                continue;
            }
            ConfigurationSection entrySec = section.getConfigurationSection(key);
            if (entrySec != null) {
                map.put(milestone, parseEntry(milestone, entrySec, prefix + milestone));
            }
        }
        return map;
    }

    private static GuildRewardEntry parseEntry(int milestone, ConfigurationSection entry, String defaultName) {
        if (entry == null) {
            return new GuildRewardEntry(milestone, defaultName, List.of(), List.of(), List.of(), List.of(), 0.0, true, 1.0, true, false, "", "");
        }
        String name = entry.getString("name", defaultName);
        List<String> globalCmds = nonBlankLines(entry.getStringList("global-commands"));
        List<String> commands = nonBlankLines(entry.getStringList("commands"));
        if (commands.isEmpty()) {
            commands = nonBlankLines(entry.getStringList("member-commands"));
        }
        if (commands.isEmpty()) {
            String single = entry.getString("command", "");
            if (single != null && !single.isBlank()) {
                commands = List.of(single);
            }
        }
        List<String> bonusCmds = nonBlankLines(entry.getStringList("bonus-commands"));
        List<String> items = nonBlankLines(entry.getStringList("items"));
        double money = Math.max(0.0, entry.getDouble("money", 0.0));
        boolean applyMult = entry.getBoolean("apply-guild-multiplier", true);
        double bonusChanceMult = Math.max(0.0, entry.getDouble("bonus-chance-multiplier", 1.0));
        boolean requireOnline = entry.getBoolean("require-online", true);
        boolean countAsKey = entry.getBoolean("count-as-seasonal-key", false);
        String msg = entry.getString("message", "");
        String broadcast = entry.getString("broadcast", "");
        return new GuildRewardEntry(
                milestone,
                name,
                globalCmds,
                commands,
                bonusCmds,
                items,
                money,
                applyMult,
                bonusChanceMult,
                requireOnline,
                countAsKey,
                msg,
                broadcast
        );
    }

    private static List<String> nonBlankLines(List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        List<String> out = new ArrayList<>(raw.size());
        for (String line : raw) {
            if (line != null && !line.isBlank()) {
                out.add(line);
            }
        }
        return out;
    }

    public int computeEffectiveDailyGoal(int memberCount) {
        if (memberCount <= 0) {
            return minQualifiedMembers;
        }
        int byPercent = minQualifiedPercent <= 0
                ? 0
                : (int) Math.ceil(memberCount * (minQualifiedPercent / 100.0));
        return Math.min(memberCount, Math.max(minQualifiedMembers, byPercent));
    }

    public GuildMultiplierSettings resolveMultipliers(RewardConfig rewardConfig) {
        if (useRewardsYmlMultipliers && rewardConfig != null) {
            return rewardConfig.getGuildMultipliers();
        }
        return overrideMultipliers;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public boolean isRequireActiveStatus() {
        return requireActiveStatus;
    }

    public boolean isRequireTaxNotDue() {
        return requireTaxNotDue;
    }

    public int getMinMembershipHours() {
        return minMembershipHours;
    }

    public int getMinGuildSize() {
        return minGuildSize;
    }

    public boolean isKnownPlayersOnly() {
        return knownPlayersOnly;
    }

    public RecipientMode getRecipientMode() {
        return recipientMode;
    }

    public boolean isOnlyHighestTierPerCheck() {
        return onlyHighestTierPerCheck;
    }

    public boolean isDailyGoalEnabled() {
        return dailyGoalEnabled;
    }

    public int getMinQualifiedMembers() {
        return minQualifiedMembers;
    }

    public int getMinQualifiedPercent() {
        return minQualifiedPercent;
    }

    public GuildRewardEntry getDailyGoalReward() {
        return dailyGoalReward;
    }

    public boolean isResetAfterCycle() {
        return resetAfterCycle;
    }

    public int getCycleDays() {
        return cycleDays;
    }

    public NavigableMap<Integer, GuildRewardEntry> getGuildStreakRewards() {
        return guildStreakRewards;
    }

    public GuildRewardEntry getNextGuildStreakReward(int currentStreak, Set<Integer> claimed) {
        for (GuildRewardEntry entry : guildStreakRewards.values()) {
            if (entry.milestone() > currentStreak
                    || (entry.milestone() == currentStreak && !claimed.contains(entry.milestone()))) {
                return entry;
            }
        }
        return guildStreakRewards.isEmpty() ? null : guildStreakRewards.firstEntry().getValue();
    }

    public boolean isSizeMilestonesEnabled() {
        return sizeMilestonesEnabled;
    }

    public int getSizeCheckIntervalSeconds() {
        return sizeCheckIntervalSeconds;
    }

    public NavigableMap<Integer, GuildRewardEntry> getSizeMilestones() {
        return sizeMilestones;
    }

    public GuildRewardEntry getNextSizeMilestone(int currentSize, Set<Integer> claimed) {
        for (GuildRewardEntry entry : sizeMilestones.values()) {
            if (!claimed.contains(entry.milestone())) {
                return entry;
            }
        }
        return null;
    }
}
