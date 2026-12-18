package com.kzdailyrewards;

import com.bendersmc.guild.model.Guild;
import com.bendersmc.guild.model.GuildMember;
import com.kzdailyrewards.config.GuildMultiplierSettings;
import com.kzdailyrewards.config.GuildRewardConfig;
import com.kzdailyrewards.daily.PlayerSessionTracker;
import com.kzdailyrewards.integration.BMCGuildsHook;
import com.kzdailyrewards.model.DistributionStatus;
import com.kzdailyrewards.model.GuildDistribution;
import com.kzdailyrewards.model.GuildRecord;
import com.kzdailyrewards.model.PlayerRecord;
import com.kzdailyrewards.rewards.GuildRewardProcessor;
import com.kzdailyrewards.rewards.RewardService;
import com.kzdailyrewards.storage.DailyRewardsStore;
import com.kzdailyrewards.storage.LeaseResult;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Constructor;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.NavigableMap;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class GuildRolloverRecoveryTest {

    @Test
    void failedGoalStreakResetAndLastProcessedDatePersistImmediately(@TempDir Path dir) {
        String dbName = "guild_fail_goal.db";
        Plugin plugin = TestHarness.createPluginProxy(dir, dbName, "srv-a");
        DailyRewardsStore store = new DailyRewardsStore(plugin);
        assertTrue(store.load());

        try {
            UUID alice = UUID.randomUUID();
            LocalDate prev = LocalDate.of(2026, 12, 15);
            LocalDate target = LocalDate.of(2026, 12, 16);

            GuildRecord gRec = store.getOrCreateGuild(5L, "Ember");
            gRec.setCurrentStreak(4);
            gRec.setLongestStreak(4);
            gRec.markStreakMilestoneClaimed(3);
            gRec.setLastProcessedDate(prev);
            assertTrue(store.saveGuildNow(5L));

            // Alice only has 30s (needs 600s) -> fails daily goal
            PlayerRecord pRec = store.getOrCreate(alice, "Alice");
            pRec.addSeconds(target, 30L);
            assertTrue(store.savePlayerNow(alice));

            GuildRewardConfig guildCfg = buildGuildConfig(true, 1, false, List.of());
            GuildRewardProcessor processor = new GuildRewardProcessor(
                    plugin, new PlayerSessionTracker(plugin, store), store,
                    TestHarness.newRewardService(plugin, store, new TestHarness.RecordingActionExecutor()),
                    null, null, () -> null, () -> guildCfg, () -> true
            );

            BMCGuildsHook.GuildSnapshot snap = new BMCGuildsHook.GuildSnapshot(
                    5L, "Ember", alice, Guild.Status.ACTIVE, Guild.TaxStatus.PAID, 30,
                    List.of(new GuildMember(5L, alice, GuildMember.Role.OWNER, Instant.now().minusSeconds(100_000)))
            );

            assertTrue(processor.processGuildRollover(snap, target, guildCfg));

            // Check directly via a second store inspecting DB (proving failed-goal path persisted immediately!)
            DailyRewardsStore verifier = new DailyRewardsStore(TestHarness.createPluginProxy(dir, dbName, "srv-verify"));
            assertTrue(verifier.load());
            try {
                GuildRecord persisted = verifier.reloadGuild(5L);
                assertEquals(0, persisted.getCurrentStreak());
                assertEquals(4, persisted.getLongestStreak());
                assertEquals(target, persisted.getLastProcessedDate());
                assertTrue(persisted.getClaimedStreakMilestones().isEmpty());
            } finally {
                verifier.close();
            }
        } finally {
            store.close();
        }
    }

    @Test
    void crashAfterLeaseAcquisitionExpiredTakeoverAndStaleWriterFencing(@TempDir Path dir) throws Exception {
        String dbName = "guild_fence.db";
        Plugin pluginA = TestHarness.createPluginProxy(dir, dbName, "srv-a");
        Plugin pluginB = TestHarness.createPluginProxy(dir, dbName, "srv-b");
        DailyRewardsStore storeA = new DailyRewardsStore(pluginA);
        DailyRewardsStore storeB = new DailyRewardsStore(pluginB);
        assertTrue(storeA.load());
        assertTrue(storeB.load());

        try {
            String leaseKey = "guild_rollover:77:2026-12-16";
            LeaseResult leaseA = storeA.tryAcquireLeaseResult(leaseKey, 60_000L);
            assertTrue(leaseA.acquired());
            assertEquals(1L, leaseA.fencingToken());

            // Unexpired: Server B cannot take over
            assertFalse(storeB.tryAcquireLeaseResult(leaseKey, 60_000L).acquired());

            // Expire lease in DB (simulating Server A crash after lease acquisition)
            try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dir.resolve(dbName).toAbsolutePath());
                 PreparedStatement ps = conn.prepareStatement(
                         "UPDATE kzdailyrewards_claim_locks SET expires_at = ? WHERE lock_key = ?")) {
                ps.setLong(1, System.currentTimeMillis() - 5_000L);
                ps.setString(2, leaseKey);
                assertEquals(1, ps.executeUpdate());
            }

            // Server B takes over with fencing_token = 2
            LeaseResult leaseB = storeB.tryAcquireLeaseResult(leaseKey, 60_000L);
            assertTrue(leaseB.acquired());
            assertEquals(2L, leaseB.fencingToken());
            assertTrue(storeB.validateLease(leaseB));
            assertFalse(storeA.validateLease(leaseA));

            // Server B saves guild state under fencing_token = 2
            GuildRecord recB = storeB.getOrCreateGuild(77L, "Phoenix");
            recB.setCurrentStreak(5);
            recB.setLastProcessedDate(LocalDate.of(2026, 12, 16));
            assertTrue(storeB.saveGuildWithFencing(77L, leaseB));

            // Stale Server A wakes up and attempts fenced write with fencing_token = 1 -> REJECTED!
            GuildRecord staleA = storeA.getOrCreateGuild(77L, "Phoenix");
            staleA.setCurrentStreak(99);
            assertFalse(storeA.saveGuildWithFencing(77L, leaseA));

            // Confirm DB kept Server B's value (streak 5, not 99!)
            assertEquals(5, storeB.reloadGuild(77L).getCurrentStreak());
            assertEquals(2L, storeB.reloadGuild(77L).getLastFencingToken());
        } finally {
            storeA.close();
            storeB.close();
        }
    }

    @Test
    void crashAfterStreakUpdateResumesIncompleteDistributionWithoutDoubleStreak(@TempDir Path dir) {
        String dbName = "guild_crash_mid.db";
        Plugin pluginA = TestHarness.createPluginProxy(dir, dbName, "srv-a");
        Plugin pluginB = TestHarness.createPluginProxy(dir, dbName, "srv-b");
        DailyRewardsStore storeA = new DailyRewardsStore(pluginA);
        DailyRewardsStore storeB = new DailyRewardsStore(pluginB);
        assertTrue(storeA.load());
        assertTrue(storeB.load());

        try {
            UUID alice = UUID.randomUUID();
            LocalDate prev = LocalDate.of(2026, 12, 15);
            LocalDate target = LocalDate.of(2026, 12, 16);

            GuildRecord seed = storeA.getOrCreateGuild(88L, "Aurora");
            seed.setCurrentStreak(4);
            seed.setLongestStreak(4);
            for (int i = 0; i < 4; i++) seed.incrementTotalQualifiedDays();
            seed.setLastProcessedDate(prev);
            assertTrue(storeA.saveGuildNow(88L));

            PlayerRecord aliceRec = storeA.getOrCreate(alice, "Alice");
            aliceRec.addSeconds(target, 700L);
            assertTrue(storeA.savePlayerNow(alice));

            var executor = new TestHarness.RecordingActionExecutor();
            executor.onlinePlayers.add(alice);
            // Simulate partial failure during Server A's daily distribution
            executor.failNextOrAlways("guild_daily_cmd", RewardService.ActionOutcomeStatus.TEMPORARY_FAILURE, "Transient fail");

            GuildRewardConfig guildCfg = buildGuildConfig(false, 1, false, List.of("guild_daily_cmd {player}"));
            BMCGuildsHook.GuildSnapshot snap = new BMCGuildsHook.GuildSnapshot(
                    88L, "Aurora", alice, Guild.Status.ACTIVE, Guild.TaxStatus.PAID, 30,
                    List.of(new GuildMember(88L, alice, GuildMember.Role.OWNER, Instant.now().minusSeconds(100_000)))
            );

            GuildRewardProcessor procA = new GuildRewardProcessor(
                    pluginA, new PlayerSessionTracker(pluginA, storeA), storeA,
                    TestHarness.newRewardService(pluginA, storeA, executor), null, null,
                    () -> null, () -> guildCfg, () -> true
            );
            assertTrue(procA.processGuildRollover(snap, target, guildCfg));

            // Streak updated to 5 & persisted, but distribution remained incomplete (RETRY_PENDING)
            assertEquals(5, storeB.reloadGuild(88L).getCurrentStreak());
            assertEquals(0, storeB.reloadGuild(88L).getTotalRewardsGranted());

            // Heal failure and let Server B resume distribution / rollover
            executor.heal("guild_daily_cmd");
            storeB.adminRecoverDelivery("guild_daily:88:2026-12-16:" + alice, "Recovery");
            GuildRewardProcessor procB = new GuildRewardProcessor(
                    pluginB, new PlayerSessionTracker(pluginB, storeB), storeB,
                    TestHarness.newRewardService(pluginB, storeB, executor), null, null,
                    () -> null, () -> guildCfg, () -> true
            );
            assertEquals(1, procB.resumeIncompleteDistributions());

            // Verify streak stayed 5 (no double increment!), totalRewardsGranted became 1, distribution COMPLETED!
            GuildRecord finalGuild = storeB.reloadGuild(88L);
            assertEquals(5, finalGuild.getCurrentStreak());
            assertEquals(5, finalGuild.getTotalQualifiedDays());
            assertEquals(1, finalGuild.getTotalRewardsGranted());

            GuildDistribution dist = storeB.loadGuildDistribution("guild_daily:88:2026-12-16").orElseThrow();
            assertEquals(DistributionStatus.COMPLETED, dist.status());
        } finally {
            storeA.close();
            storeB.close();
        }
    }

    @Test
    void twoServersRaceForSameGuildDateRolloverLease(@TempDir Path dir) throws Exception {
        String dbName = "guild_race.db";
        DailyRewardsStore storeA = new DailyRewardsStore(TestHarness.createPluginProxy(dir, dbName, "srv-a"));
        DailyRewardsStore storeB = new DailyRewardsStore(TestHarness.createPluginProxy(dir, dbName, "srv-b"));
        assertTrue(storeA.load());
        assertTrue(storeB.load());

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch go = new CountDownLatch(1);
            String key = "guild_rollover:99:2026-12-16";

            Future<Boolean> f1 = pool.submit(() -> {
                ready.countDown();
                go.await();
                return storeA.tryAcquireLeaseResult(key, 60_000L).acquired();
            });
            Future<Boolean> f2 = pool.submit(() -> {
                ready.countDown();
                go.await();
                return storeB.tryAcquireLeaseResult(key, 60_000L).acquired();
            });

            assertTrue(ready.await(5, TimeUnit.SECONDS));
            go.countDown();

            int acquiredCount = (f1.get(5, TimeUnit.SECONDS) ? 1 : 0) + (f2.get(5, TimeUnit.SECONDS) ? 1 : 0);
            assertEquals(1, acquiredCount);
        } finally {
            pool.shutdownNow();
            storeA.close();
            storeB.close();
        }
    }

    private static GuildRewardConfig buildGuildConfig(
            boolean knownOnly,
            int minQualified,
            boolean resetCycle,
            List<String> dailyCommands
    ) {
        try {
            GuildRewardConfig.GuildRewardEntry dailyEntry = new GuildRewardConfig.GuildRewardEntry(
                    0, "Daily Goal", List.of(), dailyCommands, List.of(), List.of(), 0.0,
                    false, 0.0, false, false, "", ""
            );
            Constructor<?> ctor = GuildRewardConfig.class.getDeclaredConstructors()[0];
            ctor.setAccessible(true);
            return (GuildRewardConfig) ctor.newInstance(
                    true, true, false, 0, 1, knownOnly,
                    GuildRewardConfig.RecipientMode.ALL_ELIGIBLE,
                    false, GuildMultiplierSettings.disabled(),
                    true, minQualified, 0, dailyEntry,
                    resetCycle, 14, new TreeMap<Integer, GuildRewardConfig.GuildRewardEntry>(),
                    false, 300, true, new TreeMap<Integer, GuildRewardConfig.GuildRewardEntry>()
            );
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
    }
}
