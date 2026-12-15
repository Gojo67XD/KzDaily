package com.kzdailyrewards;

import com.kzdailyrewards.model.PlayerRecord;
import com.kzdailyrewards.model.PluginState;
import com.kzdailyrewards.storage.LegacyDataMigrator;
import com.kzdailyrewards.storage.StorageType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class LegacyDataMigratorTest {

    @Test
    void mergesLegacyKzDailyAndKzRewardsDataOnceAndWritesMarker(@TempDir Path pluginsRoot) throws Exception {
        Path newFolder = Files.createDirectories(pluginsRoot.resolve("KzDailyRewards"));
        Path oldDailyFolder = Files.createDirectories(pluginsRoot.resolve("KzDaily"));
        Path oldRewardsFolder = Files.createDirectories(pluginsRoot.resolve("KzRewards"));

        UUID aliceId = UUID.randomUUID();
        UUID bobId = UUID.randomUUID();

        Files.writeString(oldDailyFolder.resolve("data.yml"), """
                players:
                  %s:
                    name: Alice
                    days:
                      2026-12-10: 620
                      2026-12-11: 450
                    qualification-notifications:
                      2026-12-10: true
                """.formatted(aliceId));

        Files.writeString(oldRewardsFolder.resolve("streak-data.yml"), """
                tracking-start-date: 2026-12-01
                last-processed-date: 2026-12-11
                online-dates:
                  2026-12-10: true
                  2026-12-11: true
                players:
                  %s:
                    name: Alice
                    current-streak: 6
                    longest-streak: 12
                    last-processed-date: 2026-12-11
                    last-qualified-date: 2026-12-11
                    streak-seasonal-keys: 2
                    referral-milestone-claimed: true
                    claimed-streak-milestones: [1, 3]
                """.formatted(aliceId));

        Path oldSqlite = oldDailyFolder.resolve("kzdaily.db");
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + oldSqlite.toAbsolutePath());
             Statement stmt = conn.createStatement()) {
            stmt.executeUpdate("CREATE TABLE kzdaily_players (uuid VARCHAR(36) PRIMARY KEY, name VARCHAR(32))");
            stmt.executeUpdate("CREATE TABLE kzdaily_daily_seconds (uuid VARCHAR(36), track_date VARCHAR(10), seconds BIGINT)");
            stmt.executeUpdate("INSERT INTO kzdaily_players VALUES ('" + bobId + "', 'Bob')");
            stmt.executeUpdate("INSERT INTO kzdaily_daily_seconds VALUES ('" + bobId + "', '2026-12-12', 780)");
        }

        PluginState state = new PluginState();
        LegacyDataMigrator.MigrationResult result = LegacyDataMigrator.migrateIfNeeded(
                null,
                newFolder.toFile(),
                StorageType.SQLITE,
                newFolder.resolve("kzdailyrewards.db").toFile(),
                state
        );

        assertTrue(result.migratedAny());
        assertEquals(2, result.playersImported());
        assertEquals(LocalDate.of(2026, 12, 1), state.getTrackingStartDate());
        assertEquals(LocalDate.of(2026, 12, 11), state.getLastProcessedDate());
        assertTrue(state.getOnlineDates().contains(LocalDate.of(2026, 12, 10)));

        PlayerRecord alice = state.getPlayers().get(aliceId);
        assertEquals("Alice", alice.getName());
        assertEquals(620L, alice.getSeconds(LocalDate.of(2026, 12, 10)));
        assertEquals(450L, alice.getSeconds(LocalDate.of(2026, 12, 11)));
        assertEquals(6, alice.getCurrentStreak());
        assertEquals(12, alice.getLongestStreak());
        assertEquals(2, alice.getStreakSeasonalKeys());
        assertTrue(alice.hasClaimedStreakMilestone(3));
        assertTrue(alice.hasClaimedReferralMilestone(10));

        PlayerRecord bob = state.getPlayers().get(bobId);
        assertEquals("Bob", bob.getName());
        assertEquals(780L, bob.getSeconds(LocalDate.of(2026, 12, 12)));

        LegacyDataMigrator.writeMarker(newFolder.toFile(), result);
        assertTrue(Files.exists(newFolder.resolve(LegacyDataMigrator.MARKER_FILE_NAME)));

        PluginState secondBoot = new PluginState();
        LegacyDataMigrator.MigrationResult repeat = LegacyDataMigrator.migrateIfNeeded(
                null,
                newFolder.toFile(),
                StorageType.SQLITE,
                newFolder.resolve("kzdailyrewards.db").toFile(),
                secondBoot
        );
        assertFalse(repeat.migratedAny());
        assertTrue(secondBoot.getPlayers().isEmpty());
    }
}
