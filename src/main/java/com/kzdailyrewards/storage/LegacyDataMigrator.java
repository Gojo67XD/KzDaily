package com.kzdailyrewards.storage;

import com.kzdailyrewards.model.GuildRecord;
import com.kzdailyrewards.model.PlayerRecord;
import com.kzdailyrewards.model.PluginState;
import com.kzdailyrewards.model.QueuedReward;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/**
 * Automatically imports historical player and guild state from legacy KzDaily / KzRewards
 * folders and local YAML / SQLite files on first startup without modifying legacy folders.
 */
public final class LegacyDataMigrator {

    public static final String MARKER_FILE_NAME = ".legacy-migrated";

    private static final List<String> LEGACY_PLUGIN_FOLDERS = List.of(
            "KzDaily",
            "KzRewards",
            "KzDaily_Kibbles-fix"
    );

    private static final List<String> LEGACY_YAML_FILES = List.of(
            "data.yml",
            "streak-data.yml",
            "rewards-data.yml",
            "kzdailyrewards-data.yml",
            "players.yml"
    );

    private static final List<String> LEGACY_SQLITE_FILES = List.of(
            "kzdaily.db",
            "kzrewards.db",
            "kzdailyrewards.db",
            "data.db"
    );

    private LegacyDataMigrator() {
    }

    public record MigrationResult(int playersImported, int guildsImported, List<String> sourcesUsed) {
        public boolean migratedAny() {
            return !sourcesUsed.isEmpty();
        }
    }

    public static MigrationResult migrateIfNeeded(
            JavaPlugin plugin,
            File pluginDataFolder,
            StorageType activeStorageType,
            File activeDataFile,
            PluginState targetState
    ) throws Exception {
        if (pluginDataFolder == null) {
            return new MigrationResult(0, 0, List.of());
        }

        File marker = new File(pluginDataFolder, MARKER_FILE_NAME);
        if (marker.exists()) {
            return new MigrationResult(0, 0, List.of());
        }

        String activeCanonical = canonicalPath(activeDataFile);
        List<File> yamlCandidates = new ArrayList<>();
        List<File> sqliteCandidates = new ArrayList<>();

        collectFolderCandidates(pluginDataFolder, yamlCandidates, sqliteCandidates, activeStorageType, activeCanonical);

        File pluginsRoot = pluginDataFolder.getParentFile();
        if (pluginsRoot != null && pluginsRoot.isDirectory()) {
            for (String folderName : LEGACY_PLUGIN_FOLDERS) {
                File folder = new File(pluginsRoot, folderName);
                if (folder.isDirectory() && !canonicalPath(folder).equals(canonicalPath(pluginDataFolder))) {
                    collectFolderCandidates(folder, yamlCandidates, sqliteCandidates, null, activeCanonical);
                }
            }
        }

        PluginState staged = new PluginState();
        List<String> sourcesUsed = new ArrayList<>();
        YamlDailyRewardsStorage yamlHelper = new YamlDailyRewardsStorage(plugin, activeDataFile);

        for (File yamlFile : yamlCandidates) {
            PluginState partial = new PluginState();
            String content = Files.readString(yamlFile.toPath(), StandardCharsets.UTF_8);
            if (!content.isBlank()) {
                YamlConfiguration yaml = new YamlConfiguration();
                yaml.loadFromString(content);
                yamlHelper.mergeInto(yaml, partial);
                if (hasAnyData(partial)) {
                    mergePluginState(staged, partial);
                    sourcesUsed.add(describeSource(pluginsRoot, yamlFile));
                }
            }
        }

        for (File dbFile : sqliteCandidates) {
            PluginState partial = readSqliteFile(dbFile);
            if (hasAnyData(partial)) {
                mergePluginState(staged, partial);
                sourcesUsed.add(describeSource(pluginsRoot, dbFile));
            }
        }

        if (sourcesUsed.isEmpty()) {
            return new MigrationResult(0, 0, List.of());
        }

        int[] counts = mergePluginState(targetState, staged);
        return new MigrationResult(counts[0], counts[1], List.copyOf(sourcesUsed));
    }

    public static void writeMarker(File pluginDataFolder, MigrationResult result) throws IOException {
        if (pluginDataFolder == null || result == null || !result.migratedAny()) {
            return;
        }
        Files.createDirectories(pluginDataFolder.toPath());
        File marker = new File(pluginDataFolder, MARKER_FILE_NAME);
        StringBuilder sb = new StringBuilder();
        sb.append("migratedAt=").append(Instant.now()).append(System.lineSeparator());
        sb.append("playersImported=").append(result.playersImported()).append(System.lineSeparator());
        sb.append("guildsImported=").append(result.guildsImported()).append(System.lineSeparator());
        sb.append("sources=").append(String.join(", ", result.sourcesUsed())).append(System.lineSeparator());
        Files.writeString(marker.toPath(), sb.toString(), StandardCharsets.UTF_8);
    }

    private static void collectFolderCandidates(
            File folder,
            List<File> yamlCandidates,
            List<File> sqliteCandidates,
            StorageType sameFolderStorageType,
            String activeCanonical
    ) {
        if (!folder.isDirectory()) {
            return;
        }
        for (String name : LEGACY_YAML_FILES) {
            File f = new File(folder, name);
            if (!f.isFile()) {
                continue;
            }
            if (sameFolderStorageType == StorageType.YAML && canonicalPath(f).equals(activeCanonical)) {
                continue;
            }
            yamlCandidates.add(f);
        }
        for (String name : LEGACY_SQLITE_FILES) {
            File f = new File(folder, name);
            if (!f.isFile()) {
                continue;
            }
            if (sameFolderStorageType == StorageType.SQLITE && canonicalPath(f).equals(activeCanonical)) {
                continue;
            }
            sqliteCandidates.add(f);
        }
    }

    private static PluginState readSqliteFile(File dbFile) throws SQLException, ClassNotFoundException {
        Class.forName("org.sqlite.JDBC");
        PluginState state = new PluginState();
        String url = "jdbc:sqlite:" + dbFile.getAbsolutePath();

        try (Connection conn = DriverManager.getConnection(url);
             Statement tablesStmt = conn.createStatement();
             ResultSet tablesRs = tablesStmt.executeQuery(
                     "SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'")) {
            Set<String> tableNames = new LinkedHashSet<>();
            while (tablesRs.next()) {
                tableNames.add(tablesRs.getString("name"));
            }

            Set<String> prefixes = new LinkedHashSet<>();
            for (String table : tableNames) {
                String lower = table.toLowerCase(Locale.ROOT);
                if (lower.equals("players")) {
                    prefixes.add("");
                } else if (lower.endsWith("_players")) {
                    prefixes.add(table.substring(0, table.length() - "_players".length() + 1));
                }
            }
            if (prefixes.isEmpty()) {
                return state;
            }

            for (String prefix : prefixes) {
                readPrefixFromSqlite(conn, tableNames, prefix, state);
            }
        }
        return state;
    }

    private static void readPrefixFromSqlite(
            Connection conn,
            Set<String> tableNames,
            String prefix,
            PluginState state
    ) throws SQLException {
        String metaTable = prefix + "metadata";
        if (tableNames.contains(metaTable)) {
            try (Statement stmt = conn.createStatement();
                 ResultSet rs = stmt.executeQuery("SELECT meta_key, meta_value FROM " + quoteIdent(metaTable))) {
                while (rs.next()) {
                    String key = rs.getString("meta_key");
                    LocalDate date = parseDate(rs.getString("meta_value"));
                    if (date == null) {
                        continue;
                    }
                    if ("tracking_start_date".equals(key)) {
                        state.setTrackingStartDate(date);
                    } else if ("last_processed_date".equals(key)) {
                        state.setLastProcessedDate(date);
                    } else if ("last_guild_processed_date".equals(key)) {
                        state.setLastGuildProcessedDate(date);
                    }
                }
            }
        }

        String onlineDatesTable = prefix + "online_dates";
        if (tableNames.contains(onlineDatesTable)) {
            try (Statement stmt = conn.createStatement();
                 ResultSet rs = stmt.executeQuery("SELECT online_date FROM " + quoteIdent(onlineDatesTable))) {
                while (rs.next()) {
                    LocalDate date = parseDate(rs.getString("online_date"));
                    if (date != null) {
                        state.getOnlineDates().add(date);
                    }
                }
            }
        }

        String playersTable = prefix + "players";
        if (tableNames.contains(playersTable)) {
            try (Statement stmt = conn.createStatement();
                 ResultSet rs = stmt.executeQuery("SELECT * FROM " + quoteIdent(playersTable))) {
                Set<String> cols = columnSet(rs.getMetaData());
                while (rs.next()) {
                    UUID uuid = parseUuid(rs.getString("uuid"));
                    if (uuid == null) {
                        continue;
                    }
                    String name = cols.contains("name") ? rs.getString("name") : "Unknown";
                    PlayerRecord record = state.getPlayers().computeIfAbsent(uuid, k -> new PlayerRecord(k, name));
                    if (cols.contains("current_streak")) {
                        record.loadRewardFields(
                                name,
                                rs.getInt("current_streak"),
                                cols.contains("longest_streak") ? rs.getInt("longest_streak") : 0,
                                cols.contains("last_processed_date") ? parseDate(rs.getString("last_processed_date")) : null,
                                cols.contains("last_qualified_date") ? parseDate(rs.getString("last_qualified_date")) : null,
                                cols.contains("pending_reward_id") ? rs.getString("pending_reward_id") : null,
                                cols.contains("reward_attempted") && rs.getBoolean("reward_attempted"),
                                cols.contains("referral_milestone_claimed") && rs.getBoolean("referral_milestone_claimed"),
                                cols.contains("streak_seasonal_keys") ? rs.getInt("streak_seasonal_keys") : 0,
                                cols.contains("referral_seasonal_keys") ? rs.getInt("referral_seasonal_keys") : 0
                        );
                        record.loadTotals(
                                cols.contains("total_qualified_days") ? rs.getInt("total_qualified_days") : 0,
                                cols.contains("completed_streak_cycles") ? rs.getInt("completed_streak_cycles") : 0,
                                cols.contains("total_streak_rewards") ? rs.getInt("total_streak_rewards") : 0,
                                cols.contains("total_referral_rewards") ? rs.getInt("total_referral_rewards") : 0
                        );
                        if (cols.contains("claimed_streak_milestones")) {
                            record.loadClaimedStreakMilestones(parseIntSet(rs.getString("claimed_streak_milestones")));
                        }
                        if (cols.contains("claimed_referral_milestones")) {
                            record.loadClaimedReferralMilestones(parseIntSet(rs.getString("claimed_referral_milestones")));
                        }
                    }
                }
            }
        }

        String daysTable = prefix + "daily_seconds";
        if (tableNames.contains(daysTable)) {
            try (Statement stmt = conn.createStatement();
                 ResultSet rs = stmt.executeQuery("SELECT uuid, track_date, seconds FROM " + quoteIdent(daysTable))) {
                while (rs.next()) {
                    UUID uuid = parseUuid(rs.getString("uuid"));
                    LocalDate date = parseDate(rs.getString("track_date"));
                    long seconds = rs.getLong("seconds");
                    if (uuid != null && date != null && seconds >= 0L) {
                        PlayerRecord record = state.getPlayers().computeIfAbsent(uuid, k -> new PlayerRecord(k, "Unknown"));
                        record.loadDailySeconds(date, seconds);
                    }
                }
            }
        }

        String notificationsTable = prefix + "notifications";
        if (tableNames.contains(notificationsTable)) {
            try (Statement stmt = conn.createStatement();
                 ResultSet rs = stmt.executeQuery("SELECT uuid, notify_date FROM " + quoteIdent(notificationsTable))) {
                while (rs.next()) {
                    UUID uuid = parseUuid(rs.getString("uuid"));
                    LocalDate date = parseDate(rs.getString("notify_date"));
                    if (uuid != null && date != null) {
                        PlayerRecord record = state.getPlayers().computeIfAbsent(uuid, k -> new PlayerRecord(k, "Unknown"));
                        record.loadQualificationNotification(date);
                    }
                }
            }
        }

        String queuedTable = prefix + "queued_rewards";
        if (tableNames.contains(queuedTable)) {
            try (Statement stmt = conn.createStatement();
                 ResultSet rs = stmt.executeQuery("SELECT * FROM " + quoteIdent(queuedTable))) {
                while (rs.next()) {
                    UUID uuid = parseUuid(rs.getString("uuid"));
                    if (uuid == null) {
                        continue;
                    }
                    PlayerRecord record = state.getPlayers().computeIfAbsent(uuid, k -> new PlayerRecord(k, "Unknown"));
                    String cmdsRaw = rs.getString("commands_text");
                    List<String> cmds = (cmdsRaw == null || cmdsRaw.isEmpty())
                            ? List.of()
                            : Arrays.asList(cmdsRaw.split("\\R"));
                    record.addQueuedReward(new QueuedReward(
                            rs.getString("claim_id"),
                            rs.getString("kind"),
                            rs.getInt("milestone"),
                            rs.getString("reward_name"),
                            cmds,
                            rs.getString("message"),
                            rs.getString("broadcast"),
                            rs.getBoolean("count_as_seasonal_key"),
                            rs.getLong("created_at")
                    ));
                }
            }
        }

        String guildsTable = prefix + "guilds";
        if (tableNames.contains(guildsTable)) {
            try (Statement stmt = conn.createStatement();
                 ResultSet rs = stmt.executeQuery("SELECT * FROM " + quoteIdent(guildsTable))) {
                Set<String> cols = columnSet(rs.getMetaData());
                while (rs.next()) {
                    long guildId = rs.getLong("guild_id");
                    if (guildId <= 0L) {
                        continue;
                    }
                    String gName = cols.contains("name") ? rs.getString("name") : "Guild#" + guildId;
                    GuildRecord guild = state.getGuilds().computeIfAbsent(guildId, id -> new GuildRecord(id, gName));
                    guild.loadFields(
                            gName,
                            rs.getInt("current_streak"),
                            rs.getInt("longest_streak"),
                            parseDate(rs.getString("last_processed_date")),
                            parseDate(rs.getString("last_qualified_date")),
                            rs.getInt("last_qualified_members"),
                            rs.getInt("total_rewards_granted"),
                            parseIntSet(rs.getString("claimed_streak_milestones")),
                            parseIntSet(rs.getString("claimed_size_milestones"))
                    );
                    if (cols.contains("total_qualified_days")) {
                        guild.loadTotals(
                                rs.getInt("total_qualified_days"),
                                cols.contains("completed_streak_cycles") ? rs.getInt("completed_streak_cycles") : 0
                        );
                    }
                }
            }
        }
    }

    private static int[] mergePluginState(PluginState target, PluginState source) {
        if (source.getTrackingStartDate() != null
                && (target.getTrackingStartDate() == null || source.getTrackingStartDate().isBefore(target.getTrackingStartDate()))) {
            target.setTrackingStartDate(source.getTrackingStartDate());
        }
        if (source.getLastProcessedDate() != null
                && (target.getLastProcessedDate() == null || source.getLastProcessedDate().isAfter(target.getLastProcessedDate()))) {
            target.setLastProcessedDate(source.getLastProcessedDate());
        }
        if (source.getLastGuildProcessedDate() != null
                && (target.getLastGuildProcessedDate() == null || source.getLastGuildProcessedDate().isAfter(target.getLastGuildProcessedDate()))) {
            target.setLastGuildProcessedDate(source.getLastGuildProcessedDate());
        }
        target.getOnlineDates().addAll(source.getOnlineDates());

        int playersChanged = 0;
        for (Map.Entry<UUID, PlayerRecord> entry : source.getPlayers().entrySet()) {
            PlayerRecord legacy = entry.getValue();
            PlayerRecord existing = target.getPlayers().get(entry.getKey());
            if (existing == null) {
                legacy.markDirty();
                target.getPlayers().put(entry.getKey(), legacy);
                playersChanged++;
            } else if (existing.mergeFrom(legacy)) {
                playersChanged++;
            }
        }

        int guildsChanged = 0;
        for (Map.Entry<Long, GuildRecord> entry : source.getGuilds().entrySet()) {
            GuildRecord legacy = entry.getValue();
            GuildRecord existing = target.getGuilds().get(entry.getKey());
            if (existing == null) {
                legacy.markDirty();
                target.getGuilds().put(entry.getKey(), legacy);
                guildsChanged++;
            } else if (existing.mergeFrom(legacy)) {
                guildsChanged++;
            }
        }
        return new int[]{playersChanged, guildsChanged};
    }

    private static boolean hasAnyData(PluginState state) {
        return !state.getPlayers().isEmpty()
                || !state.getGuilds().isEmpty()
                || !state.getOnlineDates().isEmpty()
                || state.getTrackingStartDate() != null;
    }

    private static Set<String> columnSet(ResultSetMetaData meta) throws SQLException {
        Set<String> cols = new HashSet<>();
        for (int i = 1; i <= meta.getColumnCount(); i++) {
            cols.add(meta.getColumnName(i).toLowerCase(Locale.ROOT));
        }
        return cols;
    }

    private static String quoteIdent(String name) {
        return "\"" + name.replace("\"", "\"\"") + "\"";
    }

    private static Set<Integer> parseIntSet(String csv) {
        Set<Integer> result = new TreeSet<>();
        if (csv == null || csv.isBlank()) {
            return result;
        }
        for (String part : csv.split(",")) {
            try {
                result.add(Integer.parseInt(part.trim()));
            } catch (NumberFormatException ignored) {
            }
        }
        return result;
    }

    private static UUID parseUuid(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(value.trim());
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private static LocalDate parseDate(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(value.trim());
        } catch (DateTimeParseException ignored) {
            return null;
        }
    }

    private static String canonicalPath(File file) {
        if (file == null) {
            return "";
        }
        try {
            return file.getCanonicalPath();
        } catch (IOException ignored) {
            return file.getAbsolutePath();
        }
    }

    private static String describeSource(File pluginsRoot, File file) {
        if (pluginsRoot != null) {
            try {
                return pluginsRoot.toPath().relativize(file.toPath()).toString().replace('\\', '/');
            } catch (IllegalArgumentException ignored) {
            }
        }
        return file.getName();
    }
}
