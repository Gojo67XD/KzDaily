package com.kzdailyrewards;

import com.bendersmc.guild.model.Guild;
import com.bendersmc.guild.model.GuildMember;
import com.kzdailyrewards.config.GuildMultiplierSettings;
import com.kzdailyrewards.config.GuildRewardConfig;
import com.kzdailyrewards.daily.PlayerSessionTracker;
import com.kzdailyrewards.integration.BMCGuildsHook;
import com.kzdailyrewards.model.ActionStatus;
import com.kzdailyrewards.model.DistributionStatus;
import com.kzdailyrewards.model.GuildDistribution;
import com.kzdailyrewards.model.GuildRecord;
import com.kzdailyrewards.model.RecipientDeliveryStatus;
import com.kzdailyrewards.rewards.GuildRewardProcessor;
import com.kzdailyrewards.rewards.RewardService;
import com.kzdailyrewards.storage.DailyRewardsStore;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class GuildDistributionRecoveryTest {

    @Test
    void partialRecipientAndGlobalFailureDoNotRepeatSuccessesAndOnlyCountFullCompletion(@TempDir Path dir) {
        String dbName = "guild_dist.db";
        Plugin plugin = TestHarness.createPluginProxy(dir, dbName, "srv-a");
        DailyRewardsStore store = new DailyRewardsStore(plugin);
        assertTrue(store.load());

        try {
            UUID alice = UUID.randomUUID();
            UUID bob = UUID.randomUUID();
            var executor = new TestHarness.RecordingActionExecutor();
            executor.onlinePlayers.add(alice);
            executor.onlinePlayers.add(bob);
            // Fail Bob's member command AND fail global command on attempt 1
            executor.failNextOrAlways(bob.toString(), RewardService.ActionOutcomeStatus.TEMPORARY_FAILURE, "Bob region error");
            executor.failNextOrAlways("guild global_cmd", RewardService.ActionOutcomeStatus.TEMPORARY_FAILURE, "Global cmd failed");

            RewardService rewardService = TestHarness.newRewardService(plugin, store, executor);
            PlayerSessionTracker tracker = new PlayerSessionTracker(plugin, store);
            GuildRewardProcessor processor = new GuildRewardProcessor(
                    plugin, tracker, store, rewardService, null, null,
                    () -> null, () -> null, () -> true
            );

            List<GuildMember> members = List.of(
                    new GuildMember(10L, alice, GuildMember.Role.OWNER, Instant.now().minusSeconds(100_000)),
                    new GuildMember(10L, bob, GuildMember.Role.MEMBER, Instant.now().minusSeconds(100_000))
            );
            BMCGuildsHook.GuildSnapshot guild = new BMCGuildsHook.GuildSnapshot(
                    10L, "Solstice", alice, Guild.Status.ACTIVE, Guild.TaxStatus.PAID, 30, members
            );
            GuildRewardConfig.GuildRewardEntry entry = new GuildRewardConfig.GuildRewardEntry(
                    7,
                    "Weekly Guild Reward",
                    List.of("guild global_cmd {guild_name}"),
                    List.of("reward member {uuid}"),
                    List.of(),
                    List.of(),
                    0.0,
                    false,
                    0.0,
                    false,
                    false,
                    "",
                    ""
            );

            GuildRecord record = store.getOrCreateGuild(10L, "Solstice");
            store.saveGuildNow(10L);

            GuildDistribution dist = processor.buildOrLoadDistribution(
                    "guild_streak:10:2026-12-16:d7",
                    "guild-streak",
                    guild,
                    LocalDate.of(2026, 12, 16),
                    7,
                    2,
                    2,
                    entry,
                    members,
                    members,
                    GuildRewardConfig.RecipientMode.ALL_ELIGIBLE,
                    GuildMultiplierSettings.disabled()
            );
            assertNotNull(dist);
            assertEquals(2, dist.recipients().size());
            assertEquals(1, dist.globalActions().size());

            // Attempt 1: Alice succeeds, Bob fails, global fails -> NOT completed, rewardsGranted remains 0!
            assertFalse(processor.processDistribution(dist, record));
            assertEquals(0, record.getTotalRewardsGranted());

            GuildDistribution after1 = store.loadGuildDistribution(dist.distributionId()).orElseThrow();
            assertEquals(DistributionStatus.RETRY_PENDING, after1.status());
            assertEquals(1, after1.successfulRecipients());
            assertEquals(1, after1.pendingRecipients());
            assertEquals(ActionStatus.RETRY_PENDING, after1.globalCommandStatus());
            assertFalse(after1.rewardsGrantedAccounted());
            assertEquals(RecipientDeliveryStatus.COMPLETED,
                    after1.recipients().stream().filter(r -> r.playerUuid().equals(alice)).findFirst().orElseThrow().status());
            assertEquals(RecipientDeliveryStatus.RETRY_PENDING,
                    after1.recipients().stream().filter(r -> r.playerUuid().equals(bob)).findFirst().orElseThrow().status());

            // Simulate server restart: close storeA and open fresh storeB on same SQLite DB!
            store.close();
            Plugin pluginRestart = TestHarness.createPluginProxy(dir, dbName, "srv-a-restarted");
            DailyRewardsStore store2 = new DailyRewardsStore(pluginRestart);
            assertTrue(store2.load());

            try {
                // Heal ONLY Bob first (global command still broken) -> Alice must NOT re-execute!
                executor.heal(bob.toString());
                GuildRewardProcessor processor2 = new GuildRewardProcessor(
                        pluginRestart, new PlayerSessionTracker(pluginRestart, store2), store2,
                        TestHarness.newRewardService(pluginRestart, store2, executor), null, null,
                        () -> null, () -> null, () -> true
                );
                // Force retry ready on Bob's underlying delivery
                store2.adminRecoverDelivery("guild_streak:10:2026-12-16:d7:" + bob, "System");
                assertEquals(0, processor2.resumeIncompleteDistributions());

                GuildDistribution after2 = store2.loadGuildDistribution(dist.distributionId()).orElseThrow();
                assertEquals(2, after2.successfulRecipients());
                assertEquals(0, after2.pendingRecipients());
                assertEquals(ActionStatus.RETRY_PENDING, after2.globalCommandStatus());
                assertFalse(after2.rewardsGrantedAccounted());
                assertEquals(0, store2.reloadGuild(10L).getTotalRewardsGranted());
                assertEquals(1, executor.countInvocations(alice.toString()));

                // Now heal global command -> resumes ONLY global command, completes distribution ONCE, increments rewardsGranted to 1!
                executor.heal("guild global_cmd");
                assertEquals(1, processor2.resumeIncompleteDistributions());

                GuildDistribution completed = store2.loadGuildDistribution(dist.distributionId()).orElseThrow();
                assertEquals(DistributionStatus.COMPLETED, completed.status());
                assertEquals(ActionStatus.COMPLETED, completed.globalCommandStatus());
                assertTrue(completed.rewardsGrantedAccounted());
                assertEquals(1, store2.reloadGuild(10L).getTotalRewardsGranted());
                // Alice & Bob executed only ONCE successfully each!
                assertEquals(1, executor.countInvocations(alice.toString()));

                // Repeated resume cannot increment rewardsGranted again.
                processor2.processDistribution(completed, store2.reloadGuild(10L));
                assertEquals(1, store2.reloadGuild(10L).getTotalRewardsGranted());
            } finally {
                store2.close();
            }
        } finally {
            store.close();
        }
    }
}
