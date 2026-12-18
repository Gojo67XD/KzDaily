package com.kzdailyrewards;

import com.kzdailyrewards.model.DeliveryStatus;
import com.kzdailyrewards.model.QueuedReward;
import com.kzdailyrewards.model.RewardDelivery;
import com.kzdailyrewards.storage.DailyRewardsStore;
import com.kzdailyrewards.storage.LeaseResult;
import com.kzdailyrewards.storage.LockingCapability;
import com.kzdailyrewards.storage.QueueResult;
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
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class StorageAndLockLifecycleTest {

    @Test
    void enqueueQueueResultReportsSuccessDuplicateAndStorageError(@TempDir Path dir) {
        Plugin plugin = TestHarness.createPluginProxy(dir, "queue_res.db", "srv-a");
        DailyRewardsStore store = new DailyRewardsStore(plugin);

        // Before load() -> STORAGE_ERROR, never false success!
        UUID alice = UUID.randomUUID();
        QueuedReward qr = new QueuedReward("c1", "streak", 7, "Weekly", List.of("say ok"), "msg", "", false, 1000L);
        QueueResult uninitializedErr = store.enqueueQueuedReward(alice, "Alice", qr);
        assertTrue(uninitializedErr.isError());
        assertEquals(QueueResult.Status.STORAGE_ERROR, uninitializedErr.status());
        assertTrue(store.getMetrics().getQueuePersistenceErrors() >= 1L);

        assertTrue(store.load());
        try {
            QueueResult ok = store.enqueueQueuedReward(alice, "Alice", qr);
            assertTrue(ok.isSuccess());
            assertEquals("c1", ok.deliveryId());

            QueueResult dup = store.enqueueQueuedReward(alice, "Alice", qr);
            assertTrue(dup.isAlreadyExists());
            assertEquals("c1", dup.deliveryId());
            assertEquals(DeliveryStatus.PENDING, dup.existingDelivery().status());
            assertTrue(store.getMetrics().getDuplicateEnqueueHits() >= 1L);
        } finally {
            store.close();
        }
    }

    @Test
    void claimLockRetentionCleanupAndLeaseRenewal(@TempDir Path dir) throws Exception {
        String dbName = "locks_cleanup.db";
        Plugin plugin = TestHarness.createPluginProxy(dir, dbName, "srv-a");
        DailyRewardsStore store = new DailyRewardsStore(plugin);
        assertTrue(store.load());

        try {
            // 1. Active lease with renewal succeeds for owner and blocks non-owner
            LeaseResult activeLease = store.tryAcquireLeaseResult("active:lease", 30_000L);
            assertTrue(activeLease.acquired());
            assertTrue(store.renewLease(activeLease, 60_000L));

            // 2. Old completed lock (> 7 days ago) + recent completed lock (now)
            assertTrue(store.tryClaimLock("completed:recent"));
            assertTrue(store.tryClaimLock("completed:old"));

            // 3. Old expired lease (> 3 days ago)
            long tenDaysAgo = System.currentTimeMillis() - (10L * 86_400_000L);
            try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dir.resolve(dbName).toAbsolutePath());
                 PreparedStatement updOldDone = conn.prepareStatement(
                         "UPDATE kzdailyrewards_claim_locks SET completed_at = ? WHERE lock_key = 'completed:old'");
                 PreparedStatement insOldExp = conn.prepareStatement(
                         "INSERT INTO kzdailyrewards_claim_locks VALUES ('expired:old', 'srv-dead', 'tok', 1, ?, ?, ?, 'EXPIRED', 0)")) {
                updOldDone.setLong(1, tenDaysAgo);
                updOldDone.executeUpdate();

                insOldExp.setLong(1, tenDaysAgo);
                insOldExp.setLong(2, tenDaysAgo);
                insOldExp.setLong(3, tenDaysAgo + 1000L);
                insOldExp.executeUpdate();
            }

            // Enqueue a reward delivery to verify cleanup NEVER deletes delivery records
            UUID alice = UUID.randomUUID();
            assertTrue(store.enqueueQueuedReward(alice, "Alice",
                    new QueuedReward("keep-me", "streak", 1, "Day 1", List.of("say ok"), "", "", false, tenDaysAgo)).isSuccess());

            long cleaned = store.cleanupClaimLocks(7, 3);
            assertEquals(2L, cleaned);

            // Active lease & recent completed lock & delivery MUST still exist!
            assertTrue(store.validateLease(activeLease));
            assertFalse(store.tryClaimLock("completed:recent"));
            assertTrue(store.loadDelivery("keep-me").isPresent());
        } finally {
            store.close();
        }
    }

    @Test
    void schemaMigrationV1ToV2PreservesQueuedRewardsAndClearsStuckRolloverLocks(@TempDir Path dir) throws Exception {
        String dbName = "legacy_v1.db";
        String url = "jdbc:sqlite:" + dir.resolve(dbName).toAbsolutePath();
        UUID alice = UUID.randomUUID();

        // Build exact pre-hardening v1 schema!
        try (Connection conn = DriverManager.getConnection(url);
             Statement s = conn.createStatement()) {
            s.execute("CREATE TABLE kzdailyrewards_metadata (meta_key VARCHAR(64) PRIMARY KEY, meta_value VARCHAR(255), updated_at BIGINT NOT NULL)");
            s.execute("CREATE TABLE kzdailyrewards_online_dates (online_date VARCHAR(10) PRIMARY KEY, updated_at BIGINT NOT NULL)");
            s.execute("CREATE TABLE kzdailyrewards_players ("
                    + "uuid VARCHAR(36) PRIMARY KEY, name VARCHAR(64) NOT NULL, "
                    + "current_streak INT NOT NULL, longest_streak INT NOT NULL, "
                    + "last_processed_date VARCHAR(10), last_qualified_date VARCHAR(10), "
                    + "pending_reward_id VARCHAR(128), reward_attempted BOOLEAN NOT NULL, "
                    + "referral_milestone_claimed BOOLEAN NOT NULL, streak_seasonal_keys INT NOT NULL, "
                    + "referral_seasonal_keys INT NOT NULL, claimed_streak_milestones TEXT NOT NULL, "
                    + "claimed_referral_milestones TEXT NOT NULL, updated_at BIGINT NOT NULL)");
            s.execute("CREATE TABLE kzdailyrewards_daily_seconds (uuid VARCHAR(36) NOT NULL, play_date VARCHAR(10) NOT NULL, seconds BIGINT NOT NULL, updated_at BIGINT NOT NULL, PRIMARY KEY (uuid, play_date))");
            s.execute("CREATE TABLE kzdailyrewards_notifications (uuid VARCHAR(36) NOT NULL, notify_date VARCHAR(10) NOT NULL, updated_at BIGINT NOT NULL, PRIMARY KEY (uuid, notify_date))");
            s.execute("CREATE TABLE kzdailyrewards_queued_rewards ("
                    + "claim_id VARCHAR(128) PRIMARY KEY, uuid VARCHAR(36) NOT NULL, kind VARCHAR(16) NOT NULL, "
                    + "milestone INT NOT NULL, reward_name VARCHAR(128) NOT NULL, commands TEXT NOT NULL, "
                    + "message TEXT NOT NULL, broadcast TEXT NOT NULL, count_as_key BOOLEAN NOT NULL, created_at BIGINT NOT NULL)");
            s.execute("CREATE TABLE kzdailyrewards_guilds ("
                    + "guild_id BIGINT PRIMARY KEY, name VARCHAR(128) NOT NULL, "
                    + "current_streak INT NOT NULL, longest_streak INT NOT NULL, "
                    + "last_processed_date VARCHAR(10), last_qualified_date VARCHAR(10), "
                    + "last_qualified_members INT NOT NULL, total_rewards_granted INT NOT NULL, "
                    + "claimed_streak_milestones TEXT NOT NULL, claimed_size_milestones TEXT NOT NULL, updated_at BIGINT NOT NULL)");
            s.execute("CREATE TABLE kzdailyrewards_claim_locks (lock_key VARCHAR(160) PRIMARY KEY, owner_server VARCHAR(64) NOT NULL, acquired_at BIGINT NOT NULL)");

            s.execute("INSERT INTO kzdailyrewards_players VALUES ('" + alice + "', 'Alice', 14, 20, '2026-12-15', '2026-12-15', NULL, 0, 0, 1, 0, '1,3,7,14', '', 1000)");
            s.execute("INSERT INTO kzdailyrewards_queued_rewards VALUES ('legacy-q-1', '" + alice + "', 'streak', 14, 'Two Weeks', 'give Alice diamond 1\ngive Alice emerald 1', 'hi', '', 0, 1000)");
            // Both a permanent streak lock and a crashed guild_rollover lock from v1:
            s.execute("INSERT INTO kzdailyrewards_claim_locks VALUES ('streak:" + alice + ":2026-12-15:day14', 'srv-old', 1000)");
            s.execute("INSERT INTO kzdailyrewards_claim_locks VALUES ('guild_rollover:42:2026-12-15', 'srv-crashed', 1000)");
        }

        Plugin plugin = TestHarness.createPluginProxy(dir, dbName, "srv-new");
        DailyRewardsStore store = new DailyRewardsStore(plugin);
        assertTrue(store.load());

        try {
            // Existing player streak preserved
            assertEquals(14, store.get(alice).getCurrentStreak());

            // Legacy queued_rewards row migrated to tracked RewardDelivery with 2 PENDING actions
            RewardDelivery migrated = store.loadDelivery("legacy-q-1").orElseThrow();
            assertEquals(DeliveryStatus.PENDING, migrated.status());
            assertEquals(2, migrated.actions().size());

            // Permanent v1 lock MUST stay claimed (COMPLETED)
            assertFalse(store.tryClaimLock("streak:" + alice + ":2026-12-15:day14"));

            // Crashed v1 guild_rollover lock MUST be recoverable!
            LeaseResult recoveredRollover = store.tryAcquireLeaseResult("guild_rollover:42:2026-12-15", 60_000L);
            assertTrue(recoveredRollover.acquired());
            assertEquals(2L, recoveredRollover.fencingToken());

            // Verify schema_version updated to 2
            try (Connection c = DriverManager.getConnection(url);
                 ResultSet rs = c.createStatement().executeQuery(
                         "SELECT meta_value FROM kzdailyrewards_metadata WHERE meta_key = 'schema_version'")) {
                assertTrue(rs.next());
                assertEquals("2", rs.getString("meta_value"));
            }
        } finally {
            store.close();
        }
    }

    @Test
    void unsupportedMultiServerConfigsAreRejectedOnClickHouseAndYaml(@TempDir Path dir) {
        Plugin yamlMulti = pluginWithBackend(dir, "yaml", true);
        DailyRewardsStore yamlStore = new DailyRewardsStore(yamlMulti);
        assertFalse(yamlStore.load());
        yamlStore.close();

        Plugin chMulti = pluginWithBackend(dir, "clickhouse", true);
        DailyRewardsStore chStore = new DailyRewardsStore(chMulti);
        assertFalse(chStore.load());
        assertEquals(LockingCapability.UNSUPPORTED_MULTI_SERVER, chStore.getLockingCapability());
        chStore.close();

        Plugin yamlSingle = pluginWithBackend(dir, "yaml", false);
        DailyRewardsStore singleYamlStore = new DailyRewardsStore(yamlSingle);
        assertTrue(singleYamlStore.load());
        assertEquals(LockingCapability.SINGLE_PROCESS_ONLY, singleYamlStore.getLockingCapability());
        singleYamlStore.close();
    }

    private static Plugin pluginWithBackend(Path dir, String activeDb, boolean multiServer) {
        YamlConfiguration cfg = new YamlConfiguration();
        cfg.set("database.active-db", activeDb);
        cfg.set("network.multi-server", multiServer);
        cfg.set("network.server-id", "test-node");
        var logger = TestHarness.loggerFor("BackendCapTest-" + activeDb);
        return (Plugin) Proxy.newProxyInstance(
                Plugin.class.getClassLoader(),
                new Class<?>[]{Plugin.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getDataFolder" -> dir.toFile();
                    case "getConfig" -> cfg;
                    case "getLogger" -> logger;
                    case "isEnabled" -> true;
                    case "getName" -> "KzDailyRewards";
                    default -> method.getReturnType().isPrimitive() ? false : null;
                }
        );
    }
}
