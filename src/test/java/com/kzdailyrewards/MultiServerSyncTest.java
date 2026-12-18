package com.kzdailyrewards;

import com.kzdailyrewards.daily.PlayerSessionTracker;
import com.kzdailyrewards.model.PlayerRecord;
import com.kzdailyrewards.rewards.RewardService;
import com.kzdailyrewards.rewards.StreakProcessor;
import com.kzdailyrewards.storage.DailyRewardsStore;
import org.bukkit.Server;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class MultiServerSyncTest {

    @Test
    void preservesUnsavedDailyDeltaWhenReloadingRemoteRecord() {
        UUID uuid = UUID.randomUUID();
        LocalDate today = LocalDate.of(2026, 12, 15);

        PlayerRecord server2 = new PlayerRecord(uuid, "Alice");
        server2.loadDailySeconds(today, 100L);
        server2.addSeconds(today, 20L);

        PlayerRecord remote = new PlayerRecord(uuid, "Alice");
        remote.loadDailySeconds(today, 150L);
        remote.loadRewardFields("Alice", 5, 10, today.minusDays(1), today.minusDays(1), null, false, false, 2, 1);

        server2.applyRemoteSnapshot(remote);

        assertEquals(170L, server2.getSeconds(today));
        assertEquals(5, server2.getCurrentStreak());
        assertEquals(10, server2.getLongestStreak());
        assertEquals(20L, server2.snapshot().unsavedDailyDeltas().get(today));
    }

    @Test
    void localDirtyStreakAndRewardsSurviveRemoteSnapshotApplication() {
        UUID uuid = UUID.randomUUID();
        LocalDate yesterday = LocalDate.of(2026, 12, 15);
        LocalDate today = LocalDate.of(2026, 12, 16);

        PlayerRecord local = new PlayerRecord(uuid, "Alice");
        local.loadRewardFields("Alice", 5, 5, yesterday, yesterday, null, false, false, 0, 0);
        local.setRemoteVersion(10L);
        // Unsaved local streak and milestone modifications on Server A
        local.setCurrentStreak(6);
        local.setLongestStreak(6);
        local.markStreakMilestoneClaimed(3);
        local.setLastProcessedDate(today);

        // Remote snapshot loaded cleanly from DB with old streak=4 and old remoteVersion=9
        PlayerRecord remote = new PlayerRecord(uuid, "Alice");
        remote.loadRewardFields("Alice", 4, 5, yesterday, yesterday, "old_pending", true, false, 0, 0);
        remote.loadClaimedStreakMilestones(Set.of(1));
        remote.setRemoteVersion(9L);

        local.applyRemoteSnapshot(remote);

        // Local unsaved dirty streak & claimed milestone MUST survive, AND remain dirty for next save!
        assertEquals(6, local.getCurrentStreak());
        assertEquals(6, local.getLongestStreak());
        assertEquals(today, local.getLastProcessedDate());
        assertTrue(local.hasClaimedStreakMilestone(3));
        assertTrue(local.isDirty());

        // Newer remote snapshot with remoteVersion=12 updates CLEAN fields while preserving DIRTY streak!
        PlayerRecord newerRemote = new PlayerRecord(uuid, "Alice");
        newerRemote.loadRewardFields("Alice", 4, 8, today, today, null, false, true, 3, 2);
        newerRemote.loadTotals(12, 1, 5, 2);
        newerRemote.loadClaimedStreakMilestones(Set.of(1));
        newerRemote.setRemoteVersion(12L);

        local.applyRemoteSnapshot(newerRemote);
        assertEquals(6, local.getCurrentStreak()); // local dirty streak preserved
        assertEquals(8, local.getLongestStreak()); // clean field updated to remote 8
        assertEquals(3, local.getStreakSeasonalKeys()); // clean field updated to remote 3
        assertEquals(12, local.getTotalQualifiedDays()); // clean field updated
        assertTrue(local.hasClaimedStreakMilestone(1)); // unioned clean + local dirty
        assertTrue(local.hasClaimedStreakMilestone(3));
    }

    @Test
    void queuedRewardConsumeAndDailyDeltaAdditionsAreAtomicAcrossTwoConnections(@TempDir Path dir) throws Exception {
        Path dbFile = dir.resolve("daily_shared.db");
        String url = "jdbc:sqlite:" + dbFile.toAbsolutePath();

        try (Connection setup = DriverManager.getConnection(url);
             Statement stmt = setup.createStatement()) {
            stmt.execute("CREATE TABLE daily_seconds (uuid VARCHAR(36) NOT NULL, play_date VARCHAR(10) NOT NULL, seconds BIGINT NOT NULL, updated_at BIGINT NOT NULL, PRIMARY KEY (uuid, play_date))");
            stmt.execute("CREATE TABLE queued_rewards (claim_id VARCHAR(128) PRIMARY KEY, uuid VARCHAR(36) NOT NULL)");
            stmt.execute("CREATE TABLE claim_locks (lock_key VARCHAR(160) PRIMARY KEY, owner_server VARCHAR(64) NOT NULL, acquired_at BIGINT NOT NULL)");
            stmt.execute("INSERT INTO daily_seconds VALUES ('u1', '2026-12-15', 120, 1000)");
            stmt.execute("INSERT INTO queued_rewards VALUES ('u1:2026-12-14:day7', 'u1')");
        }

        try (Connection s1 = DriverManager.getConnection(url);
             Connection s2 = DriverManager.getConnection(url)) {
            // Only ONE server can win DELETE FROM queued_rewards
            int del1;
            int del2;
            try (PreparedStatement p1 = s1.prepareStatement("DELETE FROM queued_rewards WHERE claim_id = 'u1:2026-12-14:day7' AND uuid = 'u1'");
                 PreparedStatement p2 = s2.prepareStatement("DELETE FROM queued_rewards WHERE claim_id = 'u1:2026-12-14:day7' AND uuid = 'u1'")) {
                del1 = p1.executeUpdate();
                del2 = p2.executeUpdate();
            }
            assertEquals(1, del1 + del2);

            // Both servers flush separate playtime deltas -> both sum cleanly
            String sql = "INSERT INTO daily_seconds VALUES (?, ?, ?, ?) ON CONFLICT (uuid, play_date) DO UPDATE SET seconds = daily_seconds.seconds + ?, updated_at = excluded.updated_at";
            try (PreparedStatement u1 = s1.prepareStatement(sql);
                 PreparedStatement u2 = s2.prepareStatement(sql)) {
                u1.setString(1, "u1");
                u1.setString(2, "2026-12-15");
                u1.setLong(3, 150L);
                u1.setLong(4, 2000L);
                u1.setLong(5, 30L);
                u1.executeUpdate();

                u2.setString(1, "u1");
                u2.setString(2, "2026-12-15");
                u2.setLong(3, 165L);
                u2.setLong(4, 2001L);
                u2.setLong(5, 45L);
                u2.executeUpdate();
            }

            try (Statement check = s1.createStatement();
                 ResultSet rs = check.executeQuery("SELECT seconds FROM daily_seconds WHERE uuid = 'u1' AND play_date = '2026-12-15'")) {
                assertTrue(rs.next());
                assertEquals(195L, rs.getLong("seconds"));
            }
        }
    }

    @Test
    void getOrCreateBlankStubSaveBeforeReloadDoesNotWipeRemoteStreakOrMilestones(@TempDir Path dir) {
        Plugin pluginA = createPluginProxy(dir, "daily_multi.db", "srv-a");
        Plugin pluginB = createPluginProxy(dir, "daily_multi.db", "srv-b");

        DailyRewardsStore storeA = new DailyRewardsStore(pluginA);
        DailyRewardsStore storeB = new DailyRewardsStore(pluginB);
        try {
            assertTrue(storeA.load());
            assertTrue(storeB.load());

            UUID alice = UUID.randomUUID();
            LocalDate yesterday = LocalDate.of(2026, 12, 15);
            LocalDate today = LocalDate.of(2026, 12, 16);

            // Server A establishes Alice's 7-day streak + claimed milestones + 600s today
            PlayerRecord recA = storeA.getOrCreate(alice, "Alice");
            recA.setCurrentStreak(7);
            recA.setLongestStreak(12);
            for (int i = 0; i < 7; i++) recA.incrementTotalQualifiedDays();
            recA.setLastProcessedDate(yesterday);
            recA.setLastQualifiedDate(yesterday);
            recA.markStreakMilestoneClaimed(1);
            recA.markStreakMilestoneClaimed(3);
            recA.markStreakMilestoneClaimed(7);
            recA.addSeconds(today, 600L);
            assertTrue(storeA.savePlayerNow(alice));

            // Server B has never seen Alice before: creates stub via getOrCreate, adds 15s,
            // and saves BEFORE reloadPlayer runs (simulating autosave race on join)
            PlayerRecord stubB = storeB.getOrCreate(alice, "Alice");
            stubB.addSeconds(today, 15L);
            assertTrue(storeB.save());

            // Verify SQL retained Server A's streak/milestones AND added Server B's 15s delta
            PlayerRecord reloaded = storeB.reloadPlayer(alice);
            assertEquals(7, reloaded.getCurrentStreak());
            assertEquals(12, reloaded.getLongestStreak());
            assertEquals(7, reloaded.getTotalQualifiedDays());
            assertEquals(Set.of(1, 3, 7), reloaded.getClaimedStreakMilestones());
            assertEquals(615L, reloaded.getSeconds(today));
        } finally {
            storeA.close();
            storeB.close();
        }
    }

    @Test
    void midnightRolloverCannotDoubleIncrementAcrossTwoBackends(@TempDir Path dir) {
        Plugin pluginA = createPluginProxy(dir, "daily_rollover.db", "srv-a");
        Plugin pluginB = createPluginProxy(dir, "daily_rollover.db", "srv-b");

        DailyRewardsStore storeA = new DailyRewardsStore(pluginA);
        DailyRewardsStore storeB = new DailyRewardsStore(pluginB);
        try {
            assertTrue(storeA.load());
            assertTrue(storeB.load());

            UUID alice = UUID.randomUUID();
            LocalDate prevDate = LocalDate.of(2026, 12, 15);
            LocalDate targetDate = LocalDate.of(2026, 12, 16);

            // Seed shared DB: streak 4, totalQualifiedDays 4, qualified on 2026-12-16
            PlayerRecord seed = storeA.getOrCreate(alice, "Alice");
            seed.setCurrentStreak(4);
            seed.setLongestStreak(4);
            for (int i = 0; i < 4; i++) seed.incrementTotalQualifiedDays();
            seed.setLastProcessedDate(prevDate);
            seed.setLastQualifiedDate(prevDate);
            seed.addSeconds(targetDate, 600L);
            assertTrue(storeA.save());

            // Server B loads pre-rollover state into RAM (simulating lease expiration mid-run)
            PlayerRecord recB = storeB.reloadPlayer(alice);
            assertEquals(4, recB.getCurrentStreak());
            assertEquals(prevDate, recB.getLastProcessedDate());

            StreakProcessor procA = createStreakProcessor(pluginA, storeA);
            StreakProcessor procB = createStreakProcessor(pluginB, storeB);

            // Server A runs rollover for 2026-12-16 -> streak 5, totalQualifiedDays 5
            assertTrue(procA.processDate(targetDate));
            assertEquals(5, storeA.reloadPlayer(alice).getCurrentStreak());
            assertEquals(5, storeA.reloadPlayer(alice).getTotalQualifiedDays());

            // Even if stale Server B ALSO runs processDate(2026-12-16) and saves non-admin state
            // (and even if RAM somehow pushed higher on the same date), SQL rejects double-increment
            recB.incrementTotalQualifiedDays();
            assertTrue(procB.processDate(targetDate));

            PlayerRecord finalDb = storeA.reloadPlayer(alice);
            assertEquals(5, finalDb.getCurrentStreak());
            assertEquals(5, finalDb.getTotalQualifiedDays());
            assertEquals(targetDate, finalDb.getLastProcessedDate());
        } finally {
            storeA.close();
            storeB.close();
        }
    }

    private static StreakProcessor createStreakProcessor(Plugin plugin, DailyRewardsStore store) {
        PlayerSessionTracker tracker = new PlayerSessionTracker(plugin, store);
        RewardService rewardService = new RewardService(plugin, store, null, null, null, () -> null, () -> true);
        return new StreakProcessor(plugin, tracker, store, rewardService, () -> {
            try {
                var ctor = com.kzdailyrewards.config.RewardConfig.class.getDeclaredConstructors()[0];
                ctor.setAccessible(true);
                return (com.kzdailyrewards.config.RewardConfig) ctor.newInstance(
                        true,
                        30,
                        true,
                        10,
                        new java.util.TreeMap<>(),
                        new java.util.TreeMap<>(),
                        com.kzdailyrewards.config.GuildMultiplierSettings.disabled()
                );
            } catch (ReflectiveOperationException e) {
                throw new RuntimeException(e);
            }
        }, () -> true);
    }

    private static Plugin createPluginProxy(Path dataDir, String dbFileName, String serverId) {
        YamlConfiguration config = new YamlConfiguration();
        config.set("timezone", "UTC");
        config.set("required-daily-minutes", 10);
        config.set("database.active-db", "sqlite");
        config.set("database.sqlite.file", dbFileName);
        config.set("network.server-id", serverId);
        config.set("network.sync-on-join-quit", true);

        Server serverProxy = (Server) Proxy.newProxyInstance(
                Server.class.getClassLoader(),
                new Class<?>[]{Server.class},
                (proxy, method, args) -> false
        );

        Logger logger = Logger.getLogger("KzDailyRewardsTest-" + serverId);
        return (Plugin) Proxy.newProxyInstance(
                Plugin.class.getClassLoader(),
                new Class<?>[]{Plugin.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getDataFolder" -> dataDir.toFile();
                    case "getConfig" -> config;
                    case "getLogger" -> logger;
                    case "getServer" -> serverProxy;
                    case "isEnabled" -> true;
                    case "getName" -> "KzDailyRewards";
                    default -> method.getReturnType().isPrimitive() ? false : null;
                }
        );
    }
}
