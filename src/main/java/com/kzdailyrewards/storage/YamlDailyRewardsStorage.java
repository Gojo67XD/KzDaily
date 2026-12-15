package com.kzdailyrewards.storage;

import com.kzdailyrewards.model.GuildRecord;
import com.kzdailyrewards.model.PlayerRecord;
import com.kzdailyrewards.model.PluginState;
import com.kzdailyrewards.model.QueuedReward;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Locale;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;

public final class YamlDailyRewardsStorage implements DailyRewardsBackend {

    private final JavaPlugin plugin;
    private final File dataFile;
    private final Set<String> localLocks = ConcurrentHashMap.newKeySet();
    private final Map<String, Long> localLeases = new ConcurrentHashMap<>();

    public YamlDailyRewardsStorage(JavaPlugin plugin, File dataFile) {
        this.plugin = plugin;
        this.dataFile = dataFile;
    }

    @Override
    public void init() {
    }

    @Override
    public PluginState load() throws IOException, InvalidConfigurationException {
        PluginState state = new PluginState();
        if (!dataFile.exists()) {
            return state;
        }

        YamlConfiguration yaml = new YamlConfiguration();
        yaml.loadFromString(Files.readString(dataFile.toPath(), StandardCharsets.UTF_8));
        mergeInto(yaml, state);
        return state;
    }

    public void mergeInto(YamlConfiguration yaml, PluginState state) throws InvalidConfigurationException {
        if (hasInvalidDate(yaml, "tracking-start-date")
                || hasInvalidDate(yaml, "last-processed-date")) {
            throw new InvalidConfigurationException("YAML data contains an invalid tracking date.");
        }

        LocalDate start = readDate(yaml, "tracking-start-date");
        if (start != null) {
            state.setTrackingStartDate(start);
        }

        LocalDate processed = readDate(yaml, "last-processed-date");
        if (processed != null) {
            state.setLastProcessedDate(processed);
        }

        LocalDate guildProcessed = readDate(yaml, "last-guild-processed-date");
        if (guildProcessed != null) {
            state.setLastGuildProcessedDate(guildProcessed);
        }

        ConfigurationSection dates = yaml.getConfigurationSection("online-dates");
        if (dates != null) {
            for (String dateText : dates.getKeys(false)) {
                LocalDate date = parseDate(dateText);
                if (date != null && dates.getBoolean(dateText)) {
                    state.getOnlineDates().add(date);
                }
            }
        }

        ConfigurationSection playersSection = yaml.getConfigurationSection("players");
        if (playersSection == null) {
            return;
        }

        for (String uuidText : playersSection.getKeys(false)) {
            UUID uuid;
            try {
                uuid = UUID.fromString(uuidText);
            } catch (IllegalArgumentException exception) {
                continue;
            }

            ConfigurationSection section = playersSection.getConfigurationSection(uuidText);
            if (section == null) {
                continue;
            }

            PlayerRecord record = state.getPlayers().computeIfAbsent(
                    uuid,
                    k -> new PlayerRecord(k, section.getString("name", "Unknown"))
            );

            String name = section.getString("name");
            if (name != null && !name.isBlank()) {
                record.setName(name);
            }

            ConfigurationSection days = section.getConfigurationSection("days");
            if (days != null) {
                for (String dateText : days.getKeys(false)) {
                    LocalDate date = parseDate(dateText);
                    long seconds = days.getLong(dateText, 0L);
                    if (date != null && seconds >= 0L) {
                        record.loadDailySeconds(date, seconds);
                    }
                }
            }

            ConfigurationSection notifications = section.getConfigurationSection("qualification-notifications");
            if (notifications != null) {
                for (String dateText : notifications.getKeys(false)) {
                    LocalDate date = parseDate(dateText);
                    if (date != null) {
                        record.loadQualificationNotification(date);
                    }
                }
            }

            if (section.contains("current-streak")
                    || section.contains("streak")
                    || section.contains("longest-streak")
                    || section.contains("last-processed-date")
                    || section.contains("pending-reward-id")
                    || section.contains("streak-seasonal-keys")
                    || section.contains("referral-milestone-claimed")) {
                int currentStreak = section.contains("current-streak")
                        ? section.getInt("current-streak", 0)
                        : section.getInt("streak", 0);
                record.loadRewardFields(
                        name,
                        currentStreak,
                        section.getInt("longest-streak", 0),
                        readDate(section, "last-processed-date"),
                        readDate(section, "last-qualified-date"),
                        section.getString("pending-reward-id"),
                        section.getBoolean("reward-attempted", false),
                        section.getBoolean("referral-milestone-claimed", false),
                        section.getInt("streak-seasonal-keys", 0),
                        section.getInt("referral-seasonal-keys", 0)
                );
                record.loadTotals(
                        section.getInt("total-qualified-days", 0),
                        section.getInt("completed-streak-cycles", 0),
                        section.getInt("total-streak-rewards", 0),
                        section.getInt("total-referral-rewards", 0)
                );

                Set<Integer> claimedStreak = new TreeSet<>(section.getIntegerList("claimed-streak-milestones"));
                if (!claimedStreak.isEmpty()) {
                    record.loadClaimedStreakMilestones(claimedStreak);
                }

                Set<Integer> claimedReferral = new TreeSet<>(section.getIntegerList("claimed-referral-milestones"));
                if (claimedReferral.isEmpty() && record.isReferralMilestoneClaimed()) {
                    int legacyReq = plugin != null
                            ? Math.max(1, plugin.getConfig().getInt("referrals.required-qualified-referrals", 10))
                            : 10;
                    claimedReferral.add(legacyReq);
                }
                if (!claimedReferral.isEmpty()) {
                    record.loadClaimedReferralMilestones(claimedReferral);
                }

                ConfigurationSection queuedSection = section.getConfigurationSection("queued-rewards");
                if (queuedSection != null) {
                    List<QueuedReward> queued = new ArrayList<>();
                    for (String claimId : queuedSection.getKeys(false)) {
                        ConfigurationSection entry = queuedSection.getConfigurationSection(claimId);
                        if (entry != null) {
                            queued.add(new QueuedReward(
                                    claimId,
                                    entry.getString("kind", "streak"),
                                    entry.getInt("milestone", 0),
                                    entry.getString("name", ""),
                                    entry.getStringList("commands"),
                                    entry.getString("message", ""),
                                    entry.getString("broadcast", ""),
                                    entry.getBoolean("count-as-seasonal-key", false),
                                    entry.getLong("created-at", 0L)
                            ));
                        }
                    }
                    record.loadQueuedRewards(queued);
                }
            }
        }

        ConfigurationSection guildsSection = yaml.getConfigurationSection("guilds");
        if (guildsSection != null) {
            for (String idText : guildsSection.getKeys(false)) {
                long guildId;
                try {
                    guildId = Long.parseLong(idText);
                } catch (NumberFormatException exception) {
                    continue;
                }
                if (guildId <= 0L) {
                    continue;
                }
                ConfigurationSection gSec = guildsSection.getConfigurationSection(idText);
                if (gSec == null) {
                    continue;
                }
                String gName = gSec.getString("name", "Guild#" + guildId);
                GuildRecord gRecord = state.getGuilds().computeIfAbsent(
                        guildId,
                        id -> new GuildRecord(id, gName)
                );
                gRecord.loadFields(
                        gName,
                        gSec.getInt("current-streak", 0),
                        gSec.getInt("longest-streak", 0),
                        readDate(gSec, "last-processed-date"),
                        readDate(gSec, "last-qualified-date"),
                        gSec.getInt("last-qualified-members", 0),
                        gSec.getInt("total-rewards-granted", 0),
                        new TreeSet<>(gSec.getIntegerList("claimed-streak-milestones")),
                        new TreeSet<>(gSec.getIntegerList("claimed-size-milestones"))
                );
                gRecord.loadTotals(
                        gSec.getInt("total-qualified-days", 0),
                        gSec.getInt("completed-streak-cycles", 0)
                );
            }
        }
    }

    @Override
    public void save(PluginState state) throws IOException {
        if (!plugin.getDataFolder().exists() && !plugin.getDataFolder().mkdirs()) {
            throw new IOException("Could not create the KzDailyRewards data folder.");
        }

        Map<UUID, PlayerRecord.Snapshot> snapshots = new HashMap<>();
        for (var entry : state.getPlayers().entrySet()) {
            snapshots.put(entry.getKey(), entry.getValue().snapshot());
        }

        Map<Long, GuildRecord.Snapshot> guildSnapshots = new HashMap<>();
        for (var entry : state.getGuilds().entrySet()) {
            guildSnapshots.put(entry.getKey(), entry.getValue().snapshot());
        }

        YamlConfiguration yaml = new YamlConfiguration();
        yaml.set("tracking-start-date", dateString(state.getTrackingStartDate()));
        yaml.set("last-processed-date", dateString(state.getLastProcessedDate()));
        yaml.set("last-guild-processed-date", dateString(state.getLastGuildProcessedDate()));

        for (LocalDate date : Set.copyOf(state.getOnlineDates())) {
            yaml.set("online-dates." + date, true);
        }

        for (var entry : snapshots.entrySet()) {
            String path = "players." + entry.getKey();
            PlayerRecord.Snapshot p = entry.getValue();

            yaml.set(path + ".name", p.name());
            for (Map.Entry<LocalDate, Long> dayEntry : p.dailySeconds().entrySet()) {
                yaml.set(path + ".days." + dayEntry.getKey(), dayEntry.getValue());
            }
            for (LocalDate notifyDate : p.qualificationNotifications()) {
                yaml.set(path + ".qualification-notifications." + notifyDate, true);
            }

            yaml.set(path + ".current-streak", p.currentStreak());
            yaml.set(path + ".longest-streak", p.longestStreak());
            yaml.set(path + ".total-qualified-days", p.totalQualifiedDays());
            yaml.set(path + ".completed-streak-cycles", p.completedStreakCycles());
            yaml.set(path + ".total-streak-rewards", p.totalStreakRewardsClaimed());
            yaml.set(path + ".total-referral-rewards", p.totalReferralRewardsClaimed());
            yaml.set(path + ".last-processed-date", dateString(p.lastProcessedDate()));
            yaml.set(path + ".last-qualified-date", dateString(p.lastQualifiedDate()));
            yaml.set(path + ".pending-reward-id", p.pendingRewardId());
            yaml.set(path + ".reward-attempted", p.rewardAttempted());
            yaml.set(path + ".referral-milestone-claimed", p.referralMilestoneClaimed());
            yaml.set(path + ".streak-seasonal-keys", p.streakSeasonalKeys());
            yaml.set(path + ".referral-seasonal-keys", p.referralSeasonalKeys());
            yaml.set(path + ".claimed-streak-milestones", new ArrayList<>(p.claimedStreakMilestones()));
            yaml.set(path + ".claimed-referral-milestones", new ArrayList<>(p.claimedReferralMilestones()));

            for (QueuedReward queued : p.queuedRewards()) {
                String qPath = path + ".queued-rewards." + queued.claimId();
                yaml.set(qPath + ".kind", queued.kind());
                yaml.set(qPath + ".milestone", queued.milestone());
                yaml.set(qPath + ".name", queued.rewardName());
                yaml.set(qPath + ".commands", new ArrayList<>(queued.commands()));
                yaml.set(qPath + ".message", queued.message());
                yaml.set(qPath + ".broadcast", queued.broadcast());
                yaml.set(qPath + ".count-as-seasonal-key", queued.countAsSeasonalKey());
                yaml.set(qPath + ".created-at", queued.createdAt());
            }
        }

        for (var entry : guildSnapshots.entrySet()) {
            String gPath = "guilds." + entry.getKey();
            GuildRecord.Snapshot g = entry.getValue();
            yaml.set(gPath + ".name", g.name());
            yaml.set(gPath + ".current-streak", g.currentStreak());
            yaml.set(gPath + ".longest-streak", g.longestStreak());
            yaml.set(gPath + ".total-qualified-days", g.totalQualifiedDays());
            yaml.set(gPath + ".completed-streak-cycles", g.completedStreakCycles());
            yaml.set(gPath + ".last-processed-date", dateString(g.lastProcessedDate()));
            yaml.set(gPath + ".last-qualified-date", dateString(g.lastQualifiedDate()));
            yaml.set(gPath + ".last-qualified-members", g.lastQualifiedMembers());
            yaml.set(gPath + ".total-rewards-granted", g.totalRewardsGranted());
            yaml.set(gPath + ".claimed-streak-milestones", new ArrayList<>(g.claimedStreakMilestones()));
            yaml.set(gPath + ".claimed-size-milestones", new ArrayList<>(g.claimedSizeMilestones()));
        }

        File tempFile = new File(dataFile.getPath() + ".tmp");
        boolean written = false;
        try {
            yaml.save(tempFile);
            written = true;
            try {
                Files.move(
                        tempFile.toPath(),
                        dataFile.toPath(),
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE
                );
            } catch (AtomicMoveNotSupportedException exception) {
                Files.move(tempFile.toPath(), dataFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException exception) {
            if (!written) {
                try {
                    Files.deleteIfExists(tempFile.toPath());
                } catch (IOException cleanupEx) {
                    plugin.getLogger().log(Level.WARNING, "Could not delete temp YAML file.", cleanupEx);
                }
            }
            throw exception;
        }

        for (var entry : snapshots.entrySet()) {
            PlayerRecord record = state.getPlayers().get(entry.getKey());
            if (record != null) {
                PlayerRecord.Snapshot snap = entry.getValue();
                record.markSaved(
                        snap.version(),
                        snap.unsavedDailyDeltas(),
                        snap.pendingEnqueueIds(),
                        snap.fullDaysSyncNeeded()
                );
            }
        }
        for (var entry : guildSnapshots.entrySet()) {
            GuildRecord gRecord = state.getGuilds().get(entry.getKey());
            if (gRecord != null) {
                gRecord.markSaved(entry.getValue().version());
            }
        }
    }

    @Override
    public Optional<PlayerRecord> loadPlayer(UUID uuid) throws IOException, InvalidConfigurationException {
        return Optional.ofNullable(load().getPlayers().get(uuid));
    }

    @Override
    public Optional<PlayerRecord> findPlayerByName(String name) throws IOException, InvalidConfigurationException {
        if (name == null || name.isBlank()) {
            return Optional.empty();
        }
        String trimmed = name.trim();
        for (PlayerRecord record : load().getPlayers().values()) {
            if (!record.getName().isBlank() && record.getName().equalsIgnoreCase(trimmed)) {
                return Optional.of(record);
            }
        }
        return Optional.empty();
    }

    @Override
    public Optional<GuildRecord> loadGuild(long guildId) throws IOException, InvalidConfigurationException {
        return Optional.ofNullable(load().getGuilds().get(guildId));
    }

    @Override
    public void savePlayer(PlayerRecord record, PluginState metaSource) throws IOException, InvalidConfigurationException {
        PluginState merged = load();
        merged.applyRemote(metaSource);
        merged.getPlayers().put(record.getUuid(), record);
        save(merged);
    }

    @Override
    public void saveGuild(GuildRecord record) throws IOException, InvalidConfigurationException {
        PluginState merged = load();
        merged.getGuilds().put(record.getGuildId(), record);
        save(merged);
    }

    @Override
    public boolean tryClaimLock(String lockKey, String ownerServer) {
        return localLocks.add(lockKey);
    }

    @Override
    public boolean tryAcquireLease(String leaseKey, String ownerServer, long ttlMillis) {
        long now = System.currentTimeMillis();
        final boolean[] won = {false};
        localLeases.compute(leaseKey, (k, expiresAt) -> {
            if (expiresAt == null || expiresAt < now) {
                won[0] = true;
                return now + ttlMillis;
            }
            return expiresAt;
        });
        return won[0];
    }

    @Override
    public void releaseLease(String leaseKey, String ownerServer) {
        localLeases.remove(leaseKey);
    }

    @Override
    public void deleteClaimLock(String lockKey) {
        localLocks.remove(lockKey);
    }

    @Override
    public boolean tryConsumeQueuedReward(UUID uuid, String claimId) throws IOException, InvalidConfigurationException {
        PluginState state = load();
        PlayerRecord record = state.getPlayers().get(uuid);
        if (record == null || !record.removeQueuedReward(claimId)) {
            return false;
        }
        save(state);
        return true;
    }

    @Override
    public void enqueueQueuedReward(UUID uuid, String playerName, QueuedReward reward)
            throws IOException, InvalidConfigurationException {
        PluginState state = load();
        PlayerRecord record = state.getPlayers().computeIfAbsent(uuid, k -> new PlayerRecord(k, playerName));
        record.addQueuedReward(reward);
        save(state);
    }

    @Override
    public void close() {
    }

    private boolean hasInvalidDate(ConfigurationSection section, String key) {
        if (!section.contains(key)) {
            return false;
        }
        Object raw = section.get(key);
        if (raw == null || raw instanceof java.util.Date) {
            return false;
        }
        String value = section.getString(key);
        return value != null && !value.isBlank() && parseDate(value) == null;
    }

    private LocalDate readDate(ConfigurationSection section, String key) {
        Object raw = section.get(key);
        if (raw instanceof java.util.Date date) {
            return Instant.ofEpochMilli(date.getTime()).atZone(ZoneOffset.UTC).toLocalDate();
        }
        return parseDate(section.getString(key));
    }

    private String dateString(LocalDate date) {
        return date == null ? null : date.toString();
    }

    private static final DateTimeFormatter YAML_DATE_TO_STRING =
            DateTimeFormatter.ofPattern("EEE MMM dd HH:mm:ss zzz yyyy", Locale.ENGLISH);

    private LocalDate parseDate(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String trimmed = value.trim();
        try {
            return LocalDate.parse(trimmed);
        } catch (DateTimeParseException exception) {
            try {
                return ZonedDateTime.parse(trimmed, YAML_DATE_TO_STRING)
                        .withZoneSameInstant(ZoneOffset.UTC)
                        .toLocalDate();
            } catch (DateTimeParseException ignored) {
                return null;
            }
        }
    }
}
