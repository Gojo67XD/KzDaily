package com.kzdailyrewards;

import com.bendersmc.guild.model.Guild;
import com.bendersmc.guild.model.GuildMember;
import com.kzdailyrewards.config.GuildMultiplierSettings;
import com.kzdailyrewards.integration.BMCGuildsHook;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class GuildMultiplierSettingsTest {

    @Test
    void scalesTokensUsingRoundFloorAndCeil() {
        assertEquals("give Steve diamond 3",
                GuildMultiplierSettings.applyScaledTokens("give Steve diamond {scaled:2}", 1.50));
        assertEquals("give Steve diamond 2",
                GuildMultiplierSettings.applyScaledTokens("give Steve diamond {scaled_floor:2}", 1.40));
        assertEquals("give Steve diamond 3",
                GuildMultiplierSettings.applyScaledTokens("give Steve diamond {scaled_ceil:2}", 1.10));
        assertEquals("eco give Steve 1500",
                GuildMultiplierSettings.applyScaledTokens("eco give Steve {scaled:1000}", 1.50));
    }

    @Test
    void evaluatesTierRoleCapAndExcludesSuspendedGuilds() {
        YamlConfiguration cfg = new YamlConfiguration();
        cfg.set("enabled", true);
        cfg.set("require-active-status", true);
        cfg.set("max-multiplier", 2.20);
        cfg.set("size-tiers.5", 1.25);
        cfg.set("size-tiers.10", 1.50);
        cfg.set("size-tiers.20", 2.00);
        cfg.set("role-bonus.OWNER", 0.30);

        GuildMultiplierSettings settings = GuildMultiplierSettings.load(cfg);

        List<GuildMember> tenMembers = java.util.stream.IntStream.range(0, 10)
                .mapToObj(i -> new GuildMember(42L, UUID.randomUUID(),
                        i == 0 ? GuildMember.Role.OWNER : GuildMember.Role.MEMBER,
                        Instant.now().minus(5, ChronoUnit.DAYS)))
                .toList();

        BMCGuildsHook.GuildSnapshot activeGuild = new BMCGuildsHook.GuildSnapshot(
                42L, "Knights", tenMembers.get(0).uuid(),
                Guild.Status.ACTIVE, Guild.TaxStatus.PAID, 25, tenMembers
        );
        BMCGuildsHook.PlayerGuildSnapshot ownerSnap = new BMCGuildsHook.PlayerGuildSnapshot(
                activeGuild, GuildMember.Role.OWNER, Instant.now().minus(5, ChronoUnit.DAYS)
        );
        var activeBreakdown = settings.evaluate(ownerSnap);
        assertEquals(42L, activeBreakdown.guildId());
        assertEquals(1.80, activeBreakdown.totalMultiplier(), 1.0e-6);

        BMCGuildsHook.GuildSnapshot suspended = new BMCGuildsHook.GuildSnapshot(
                43L, "Knights", tenMembers.get(0).uuid(),
                Guild.Status.SUSPENDED, Guild.TaxStatus.DUE, 25, tenMembers
        );
        var suspendedBreakdown = settings.evaluate(
                new BMCGuildsHook.PlayerGuildSnapshot(suspended, GuildMember.Role.OWNER, Instant.now())
        );
        assertEquals(1.0, suspendedBreakdown.totalMultiplier(), 1.0e-6);
    }

    @Test
    void chanceRollsMatchGuaranteedAndFractionalExpectation() {
        YamlConfiguration cfg = new YamlConfiguration();
        cfg.set("enabled", true);
        cfg.set("chance-system.enabled", true);
        GuildMultiplierSettings settings = GuildMultiplierSettings.load(cfg);

        assertEquals(0, settings.rollBonusCount(1.0, 1.0));

        int twoX = settings.rollBonusCount(2.0, 1.0);
        assertEquals(1, twoX);

        int hits = 0;
        int trials = 2000;
        for (int i = 0; i < trials; i++) {
            int rolls = settings.rollBonusCount(2.50, 1.0);
            assertTrue(rolls == 1 || rolls == 2, "2.50x must yield 1 or 2 bonus rolls");
            hits += rolls;
        }
        double mean = hits / (double) trials;
        assertTrue(mean > 1.35 && mean < 1.65, "Expected mean ~1.50, got " + mean);
    }

    @Test
    void buildsNativeItemAndMoneyActionsAndTotalRollsToken() {
        var actions = GuildMultiplierSettings.buildNativeActions(
                List.of("diamond:{scaled:2}", "EMERALD_BLOCK:1"),
                500.0,
                1.50
        );
        assertEquals(List.of("@money:750.00", "@item:DIAMOND:3", "@item:EMERALD_BLOCK:1"), actions);

        String cmd = GuildMultiplierSettings.applyVars(
                "pcrates giveKey seasonal {player} {total_rolls}",
                t -> t.replace("{player}", "Kibbles"),
                GuildMultiplierSettings.MultiplierBreakdown.none(),
                2
        );
        assertEquals("pcrates giveKey seasonal Kibbles 3", cmd);
    }
}
