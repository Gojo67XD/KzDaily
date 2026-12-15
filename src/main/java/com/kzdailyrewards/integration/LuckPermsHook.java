package com.kzdailyrewards.integration;

import com.kzdailyrewards.KzDailyRewardsPlugin;
import com.kzdailyrewards.config.GuildMultiplierSettings;
import com.kzdailyrewards.config.RewardConfig;
import com.kzdailyrewards.model.GuildRecord;
import net.luckperms.api.LuckPerms;
import net.luckperms.api.LuckPermsProvider;
import net.luckperms.api.context.ContextCalculator;
import net.luckperms.api.context.ContextConsumer;
import net.luckperms.api.context.ContextSet;
import net.luckperms.api.context.ImmutableContextSet;
import org.bukkit.entity.Player;

import java.util.Optional;
import java.util.logging.Level;

public final class LuckPermsHook {

    private final KzDailyRewardsPlugin plugin;
    private LuckPerms luckPerms;
    private DailyRewardsContextCalculator contextCalculator;

    public LuckPermsHook(KzDailyRewardsPlugin plugin) {
        this.plugin = plugin;
    }

    public boolean register() {
        if (plugin.getServer().getPluginManager().getPlugin("LuckPerms") == null) {
            return false;
        }

        try {
            luckPerms = LuckPermsProvider.get();
            contextCalculator = new DailyRewardsContextCalculator(plugin);
            luckPerms.getContextManager().registerCalculator(contextCalculator);
            return true;
        } catch (IllegalStateException exception) {
            plugin.getLogger().log(Level.WARNING, "LuckPerms API is not ready yet.", exception);
            luckPerms = null;
            return false;
        }
    }

    public void unregister() {
        if (luckPerms != null && contextCalculator != null) {
            luckPerms.getContextManager().unregisterCalculator(contextCalculator);
            contextCalculator = null;
        }
    }

    public boolean isEnabled() {
        return luckPerms != null;
    }

    private static final class DailyRewardsContextCalculator implements ContextCalculator<Player> {

        private final KzDailyRewardsPlugin plugin;

        private DailyRewardsContextCalculator(KzDailyRewardsPlugin plugin) {
            this.plugin = plugin;
        }

        @Override
        public void calculate(Player target, ContextConsumer consumer) {
            boolean qualifiedToday = plugin.getTracker().isQualifiedToday(target.getUniqueId());
            boolean afk = plugin.getTracker().isAfk(target.getUniqueId());
            boolean afkBypass = plugin.getTracker().hasAfkBypass(target.getUniqueId());
            int streak = plugin.getRewardsManager().getCurrentStreakIncludingToday(target.getUniqueId());

            String tier = streak >= 30 ? "30+"
                    : streak >= 14 ? "14+"
                    : streak >= 7 ? "7+"
                    : streak >= 3 ? "3+"
                    : streak >= 1 ? "1+"
                    : "0";

            consumer.accept("kzdailyrewards:qualified_today", Boolean.toString(qualifiedToday));
            consumer.accept("kzdailyrewards:afk", Boolean.toString(afk));
            consumer.accept("kzdailyrewards:afk_bypass", Boolean.toString(afkBypass));
            consumer.accept("kzdailyrewards:streak_tier", tier);

            BMCGuildsHook guildsHook = plugin.getGuildsHook();
            Optional<BMCGuildsHook.PlayerGuildSnapshot> guildOpt =
                    guildsHook == null ? Optional.empty() : guildsHook.getCachedPlayerGuild(target.getUniqueId());
            boolean inGuild = guildOpt.isPresent();
            consumer.accept("kzdailyrewards:in_guild", Boolean.toString(inGuild));

            double mult = 1.0;
            boolean guildStreakActive = false;
            if (inGuild) {
                RewardConfig rc = plugin.getRewardsManager().getRewardConfig();
                if (rc != null) {
                    GuildMultiplierSettings.MultiplierBreakdown breakdown = rc.getGuildMultipliers().evaluate(guildOpt.get());
                    mult = breakdown.totalMultiplier();
                }
                GuildRecord gr = plugin.getStore().getGuild(guildOpt.get().guild().guildId());
                guildStreakActive = gr != null && gr.getCurrentStreak() > 0;
            }

            String multTier = mult >= 2.5 ? "2.5x+"
                    : mult >= 2.0 ? "2.0x+"
                    : mult >= 1.5 ? "1.5x+"
                    : mult >= 1.25 ? "1.25x+"
                    : "1.0x";

            consumer.accept("kzdailyrewards:guild_multiplier_tier", multTier);
            consumer.accept("kzdailyrewards:guild_streak_active", Boolean.toString(guildStreakActive));
        }

        @Override
        public ContextSet estimatePotentialContexts() {
            return ImmutableContextSet.builder()
                    .add("kzdailyrewards:qualified_today", "true")
                    .add("kzdailyrewards:qualified_today", "false")
                    .add("kzdailyrewards:afk", "true")
                    .add("kzdailyrewards:afk", "false")
                    .add("kzdailyrewards:afk_bypass", "true")
                    .add("kzdailyrewards:afk_bypass", "false")
                    .add("kzdailyrewards:streak_tier", "0")
                    .add("kzdailyrewards:streak_tier", "1+")
                    .add("kzdailyrewards:streak_tier", "3+")
                    .add("kzdailyrewards:streak_tier", "7+")
                    .add("kzdailyrewards:streak_tier", "14+")
                    .add("kzdailyrewards:streak_tier", "30+")
                    .add("kzdailyrewards:in_guild", "true")
                    .add("kzdailyrewards:in_guild", "false")
                    .add("kzdailyrewards:guild_multiplier_tier", "1.0x")
                    .add("kzdailyrewards:guild_multiplier_tier", "1.25x+")
                    .add("kzdailyrewards:guild_multiplier_tier", "1.5x+")
                    .add("kzdailyrewards:guild_multiplier_tier", "2.0x+")
                    .add("kzdailyrewards:guild_multiplier_tier", "2.5x+")
                    .add("kzdailyrewards:guild_streak_active", "true")
                    .add("kzdailyrewards:guild_streak_active", "false")
                    .build();
        }
    }
}
