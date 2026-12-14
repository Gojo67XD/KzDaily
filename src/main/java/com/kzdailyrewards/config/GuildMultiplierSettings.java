package com.kzdailyrewards.config;

import com.bendersmc.guild.model.GuildMember;
import com.kzdailyrewards.integration.BMCGuildsHook;
import org.bukkit.configuration.ConfigurationSection;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NavigableMap;
import java.util.TreeMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Shared multiplier, numeric scaling, and chance-roll rules for guild-boosted rewards.
 */
public final class GuildMultiplierSettings {

    public static final String ITEM_ACTION_PREFIX = "@item:";
    public static final String MONEY_ACTION_PREFIX = "@money:";

    private static final Pattern SCALED_PATTERN = Pattern.compile("\\{scaled(_floor|_ceil)?:([0-9]+(?:\\.[0-9]+)?)}");

    private final boolean enabled;
    private final boolean requireActiveStatus;
    private final boolean requireTaxNotDue;
    private final int minMembershipHours;
    private final double maxMultiplier;
    private final NavigableMap<Integer, Double> sizeTiers;
    private final Map<GuildMember.Role, Double> roleBonuses;
    private final double onlineMemberBonus;
    private final double onlineMemberBonusCap;
    private final boolean chanceEnabled;
    private final boolean notifyBonus;
    private final String bonusMessage;

    private GuildMultiplierSettings(
            boolean enabled,
            boolean requireActiveStatus,
            boolean requireTaxNotDue,
            int minMembershipHours,
            double maxMultiplier,
            NavigableMap<Integer, Double> sizeTiers,
            Map<GuildMember.Role, Double> roleBonuses,
            double onlineMemberBonus,
            double onlineMemberBonusCap,
            boolean chanceEnabled,
            boolean notifyBonus,
            String bonusMessage
    ) {
        this.enabled = enabled;
        this.requireActiveStatus = requireActiveStatus;
        this.requireTaxNotDue = requireTaxNotDue;
        this.minMembershipHours = minMembershipHours;
        this.maxMultiplier = maxMultiplier;
        this.sizeTiers = Collections.unmodifiableNavigableMap(sizeTiers);
        this.roleBonuses = Collections.unmodifiableMap(roleBonuses);
        this.onlineMemberBonus = onlineMemberBonus;
        this.onlineMemberBonusCap = onlineMemberBonusCap;
        this.chanceEnabled = chanceEnabled;
        this.notifyBonus = notifyBonus;
        this.bonusMessage = bonusMessage;
    }

    public static GuildMultiplierSettings load(ConfigurationSection section) {
        if (section == null) {
            return disabled();
        }

        boolean enabled = section.getBoolean("enabled", true);
        boolean requireActive = section.getBoolean("require-active-status", true);
        boolean requireTaxNotDue = section.getBoolean("require-tax-not-due", false);
        int minHours = Math.max(0, section.getInt("min-membership-hours", 0));
        double maxMultiplier = Math.max(1.0, section.getDouble("max-multiplier", 3.0));

        NavigableMap<Integer, Double> tiers = new TreeMap<>();
        ConfigurationSection tierSec = section.getConfigurationSection("size-tiers");
        if (tierSec != null) {
            for (String key : tierSec.getKeys(false)) {
                try {
                    int minMembers = Integer.parseInt(key.trim());
                    double mult = tierSec.getDouble(key, 1.0);
                    if (minMembers > 0 && mult >= 1.0) {
                        tiers.put(minMembers, mult);
                    }
                } catch (NumberFormatException ignored) {
                }
            }
        }

        Map<GuildMember.Role, Double> roleMap = new EnumMap<>(GuildMember.Role.class);
        ConfigurationSection roleSec = section.getConfigurationSection("role-bonus");
        if (roleSec != null) {
            for (GuildMember.Role role : GuildMember.Role.values()) {
                double bonus = roleSec.getDouble(role.name(), roleSec.getDouble(role.name().toLowerCase(Locale.ROOT), 0.0));
                if (bonus > 0.0) {
                    roleMap.put(role, bonus);
                }
            }
        }

        double onlineBonus = Math.max(0.0, section.getDouble("online-member-bonus", 0.0));
        double onlineCap = Math.max(0.0, section.getDouble("online-member-bonus-cap", 0.25));

        ConfigurationSection chanceSec = section.getConfigurationSection("chance-system");
        boolean chanceEnabled = chanceSec == null || chanceSec.getBoolean("enabled", true);
        boolean notifyBonus = chanceSec == null || chanceSec.getBoolean("notify-bonus", true);
        String bonusMsg = chanceSec == null
                ? "&d&lGuild Bonus ({multiplier}x)! &7Your guild bonus triggered &e+{bonus_rolls} &7extra reward roll(s)!"
                : chanceSec.getString(
                        "bonus-message",
                        "&d&lGuild Bonus ({multiplier}x)! &7Your guild bonus triggered &e+{bonus_rolls} &7extra reward roll(s)!"
                );

        return new GuildMultiplierSettings(
                enabled,
                requireActive,
                requireTaxNotDue,
                minHours,
                maxMultiplier,
                tiers,
                roleMap,
                onlineBonus,
                onlineCap,
                chanceEnabled,
                notifyBonus,
                bonusMsg == null ? "" : bonusMsg
        );
    }

    public static GuildMultiplierSettings disabled() {
        return new GuildMultiplierSettings(
                false,
                true,
                false,
                0,
                1.0,
                new TreeMap<>(),
                Map.of(),
                0.0,
                0.0,
                false,
                false,
                ""
        );
    }

    public MultiplierBreakdown evaluate(BMCGuildsHook.PlayerGuildSnapshot playerGuild) {
        if (playerGuild == null) {
            return MultiplierBreakdown.none();
        }
        BMCGuildsHook.GuildSnapshot guild = playerGuild.guild();
        int memberCount = guild.memberCount();
        int onlineCount = guild.onlineMemberCount();

        if (!enabled || !guild.isEligible(requireActiveStatus, requireTaxNotDue)) {
            return new MultiplierBreakdown(
                    guild.guildId(),
                    guild.name(),
                    guild.status().name(),
                    playerGuild.role().name(),
                    memberCount,
                    onlineCount,
                    1.0,
                    1.0,
                    0.0,
                    0.0
            );
        }

        if (!BMCGuildsHook.meetsMembershipAge(playerGuild.joinedAt(), minMembershipHours, Instant.now())) {
            return new MultiplierBreakdown(
                    guild.guildId(),
                    guild.name(),
                    guild.status().name(),
                    playerGuild.role().name(),
                    memberCount,
                    onlineCount,
                    1.0,
                    1.0,
                    0.0,
                    0.0
            );
        }

        Map.Entry<Integer, Double> tier = sizeTiers.floorEntry(memberCount);
        double sizeMult = tier == null ? 1.0 : Math.max(1.0, tier.getValue());
        double roleAdd = roleBonuses.getOrDefault(playerGuild.role(), 0.0);
        int otherOnline = Math.max(0, onlineCount - 1);
        double onlineAdd = onlineMemberBonus <= 0.0
                ? 0.0
                : Math.min(onlineMemberBonusCap, otherOnline * onlineMemberBonus);

        double total = Math.min(maxMultiplier, Math.max(1.0, sizeMult + roleAdd + onlineAdd));
        return new MultiplierBreakdown(
                guild.guildId(),
                guild.name(),
                guild.status().name(),
                playerGuild.role().name(),
                memberCount,
                onlineCount,
                total,
                sizeMult,
                roleAdd,
                onlineAdd
        );
    }

    public int rollBonusCount(double multiplier, double rewardBonusChanceMultiplier) {
        if (!enabled || !chanceEnabled || multiplier <= 1.0 || rewardBonusChanceMultiplier <= 0.0) {
            return 0;
        }
        double effectiveBonus = Math.max(0.0, (multiplier - 1.0) * rewardBonusChanceMultiplier);
        int guaranteed = (int) Math.floor(effectiveBonus + 1.0e-9);
        double remainder = effectiveBonus - guaranteed;
        int extra = guaranteed;
        if (remainder > 1.0e-6 && ThreadLocalRandom.current().nextDouble() < remainder) {
            extra++;
        }
        return extra;
    }

    public List<String> rollAndRenderBonusCommands(
            List<String> bonusTemplates,
            MultiplierBreakdown breakdown,
            double rewardBonusChanceMultiplier,
            TemplateVars vars
    ) {
        int rolls = rollBonusCount(breakdown.totalMultiplier(), rewardBonusChanceMultiplier);
        if (rolls <= 0 || bonusTemplates == null || bonusTemplates.isEmpty()) {
            return List.of();
        }
        List<String> out = new ArrayList<>(bonusTemplates.size() * rolls);
        for (int i = 0; i < rolls; i++) {
            for (String template : bonusTemplates) {
                if (template != null && !template.isBlank()) {
                    out.add(applyVars(template, vars, breakdown, rolls));
                }
            }
        }
        return out;
    }

    public String renderBonusNotification(MultiplierBreakdown breakdown, int bonusRolls) {
        if (!notifyBonus || bonusMessage.isBlank() || bonusRolls <= 0) {
            return "";
        }
        return applyGuildPlaceholders(bonusMessage, breakdown, bonusRolls);
    }

    public static String applyVars(
            String template,
            TemplateVars vars,
            MultiplierBreakdown breakdown,
            int bonusRolls
    ) {
        if (template == null || template.isBlank()) {
            return "";
        }
        String text = template;
        if (vars != null) {
            text = vars.apply(text);
        }
        MultiplierBreakdown safeBreakdown = breakdown == null ? MultiplierBreakdown.none() : breakdown;
        text = applyGuildPlaceholders(text, safeBreakdown, bonusRolls);
        return applyScaledTokens(text, safeBreakdown.totalMultiplier());
    }

    public static String applyGuildPlaceholders(String template, MultiplierBreakdown breakdown, int bonusRolls) {
        MultiplierBreakdown safe = breakdown == null ? MultiplierBreakdown.none() : breakdown;
        String multStr = String.format(Locale.ROOT, "%.2f", safe.totalMultiplier());
        int multPct = (int) Math.round(safe.totalMultiplier() * 100.0);
        int bonusPct = Math.max(0, multPct - 100);
        return template
                .replace("{multiplier}", multStr)
                .replace("{multiplier_percent}", multPct + "%")
                .replace("{guild_bonus_percent}", bonusPct + "%")
                .replace("{guild_id}", Long.toString(safe.guildId()))
                .replace("{guild_name}", safe.guildName())
                .replace("{guild_size}", Integer.toString(safe.guildSize()))
                .replace("{guild_online}", Integer.toString(safe.guildOnline()))
                .replace("{guild_role}", safe.roleName())
                .replace("{guild_status}", safe.statusName())
                .replace("{bonus_rolls}", Integer.toString(Math.max(0, bonusRolls)))
                .replace("{total_rolls}", Integer.toString(1 + Math.max(0, bonusRolls)));
    }

    public static List<String> buildNativeActions(List<String> itemSpecs, double money, double multiplier) {
        List<String> actions = new ArrayList<>();
        double mult = Math.max(1.0, multiplier);
        if (money > 0.0) {
            double scaled = Math.round(money * mult * 100.0) / 100.0;
            if (scaled > 0.0) {
                actions.add(MONEY_ACTION_PREFIX + String.format(Locale.ROOT, "%.2f", scaled));
            }
        }
        if (itemSpecs != null) {
            for (String spec : itemSpecs) {
                if (spec == null || spec.isBlank()) {
                    continue;
                }
                String resolved = applyScaledTokens(spec.trim(), mult);
                String[] parts = resolved.split("[:\\s]+", 2);
                if (parts.length == 0 || parts[0].isBlank()) {
                    continue;
                }
                int amount = 1;
                if (parts.length == 2) {
                    try {
                        amount = Math.max(1, Integer.parseInt(parts[1].trim()));
                    } catch (NumberFormatException ignored) {
                        amount = 1;
                    }
                }
                actions.add(ITEM_ACTION_PREFIX + parts[0].trim().toUpperCase(Locale.ROOT) + ":" + amount);
            }
        }
        return actions;
    }

    public static String applyScaledTokens(String input, double multiplier) {
        if (input == null || !input.contains("{scaled")) {
            return input;
        }
        Matcher matcher = SCALED_PATTERN.matcher(input);
        StringBuilder sb = new StringBuilder();
        double mult = Math.max(1.0, multiplier);
        while (matcher.find()) {
            String mode = matcher.group(1);
            double base = Double.parseDouble(matcher.group(2));
            double product = base * mult;
            long scaled;
            if ("_floor".equals(mode)) {
                scaled = (long) Math.floor(product + 1.0e-9);
            } else if ("_ceil".equals(mode)) {
                scaled = (long) Math.ceil(product - 1.0e-9);
            } else {
                scaled = Math.round(product);
            }
            matcher.appendReplacement(sb, Matcher.quoteReplacement(Long.toString(Math.max(0L, scaled))));
        }
        matcher.appendTail(sb);
        return sb.toString();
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

    public double getMaxMultiplier() {
        return maxMultiplier;
    }

    public NavigableMap<Integer, Double> getSizeTiers() {
        return sizeTiers;
    }

    public Map<GuildMember.Role, Double> getRoleBonuses() {
        return roleBonuses;
    }

    public double getOnlineMemberBonus() {
        return onlineMemberBonus;
    }

    public double getOnlineMemberBonusCap() {
        return onlineMemberBonusCap;
    }

    public boolean isChanceEnabled() {
        return chanceEnabled;
    }

    public boolean isNotifyBonus() {
        return notifyBonus;
    }

    public String getBonusMessage() {
        return bonusMessage;
    }

    public record MultiplierBreakdown(
            long guildId,
            String guildName,
            String statusName,
            String roleName,
            int guildSize,
            int guildOnline,
            double totalMultiplier,
            double sizeMultiplier,
            double roleBonus,
            double onlineBonus
    ) {

        public static MultiplierBreakdown none() {
            return new MultiplierBreakdown(0L, "None", "NONE", "NONE", 0, 0, 1.0, 1.0, 0.0, 0.0);
        }

        public boolean inGuild() {
            return guildId > 0L;
        }

        public int bonusPercent() {
            return Math.max(0, (int) Math.round((totalMultiplier - 1.0) * 100.0));
        }

        public int fractionalChancePercent() {
            if (totalMultiplier <= 1.0) {
                return 0;
            }
            double bonus = totalMultiplier - 1.0;
            double remainder = bonus - Math.floor(bonus + 1.0e-9);
            return (int) Math.round(Math.max(0.0, remainder) * 100.0);
        }

        public int guaranteedExtraRolls() {
            if (totalMultiplier <= 1.0) {
                return 0;
            }
            return (int) Math.floor((totalMultiplier - 1.0) + 1.0e-9);
        }
    }

    @FunctionalInterface
    public interface TemplateVars {
        String apply(String text);
    }
}
