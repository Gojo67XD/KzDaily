package com.kzdailyrewards;

import com.kzdailyrewards.model.PlayerRecord;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.UUID;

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
}
