package com.kzdailyrewards.storage;

import com.kzdailyrewards.model.ActionStatus;
import com.kzdailyrewards.model.DeliveryAction;
import com.kzdailyrewards.model.DeliveryStatus;
import com.kzdailyrewards.model.DistributionStatus;
import com.kzdailyrewards.model.GuildDistribution;
import com.kzdailyrewards.model.GuildGlobalAction;
import com.kzdailyrewards.model.GuildRecipientDelivery;
import com.kzdailyrewards.model.GuildRecord;
import com.kzdailyrewards.model.PlayerRecord;
import com.kzdailyrewards.model.PluginState;
import com.kzdailyrewards.model.QueuedReward;
import com.kzdailyrewards.model.RecipientDeliveryStatus;
import com.kzdailyrewards.model.RewardDelivery;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.Plugin;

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
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;

/**
 * Single-JVM YAML storage backend.
 * Does NOT support multi-server sharing or distributed atomic transactions across separate processes.
 */
public final class YamlDailyRewardsStorage implements DailyRewardsBackend {

    private final Plugin plugin;
    private final File dataFile;
    private final Map<String, RewardDelivery> deliveries = new ConcurrentHashMap<>();
    private final Map<String, GuildDistribution> guildDistributions = new ConcurrentHashMap<>();
    private final Map<String, LeaseEntry> locks = new ConcurrentHashMap<>();
    private final Set<String> idempotencyKeys = ConcurrentHashMap.newKeySet();

    private record LeaseEntry(
            String ownerServer,
            String ownershipToken,
            long fencingToken,
            long acquiredAt,
            long heartbeatAt,
            long expiresAt,
            String status,
            long completedAt
    ) {
    }

    public YamlDailyRewardsStorage(Plugin plugin, File dataFile) {
        this.plugin = plugin;
        this.dataFile = dataFile;
    }

    @Override
    public LockingCapability getLockingCapability() {
        return LockingCapability.SINGLE_PROCESS_ONLY;
    }

    @Override
    public void init() {
        if (plugin != null && plugin.getConfig().getBoolean("network.multi-server", false)) {
            throw new IllegalStateException(
                    "Invalid configuration: database.active-db=yaml cannot be used with network.multi-server=true. "
                            + "YAML is single-process only and provides no distributed locking."
            );
        }
        if (plugin != null) {
            plugin.getLogger().info("[Storage] YAML backend active (single-process mode only; not multi-server safe).");
        }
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
        loadExtraSections(yaml, state);
        return state;
    }

    private void loadExtraSections(YamlConfiguration yaml, PluginState state) {
        deliveries.clear();
        guildDistributions.clear();
        locks.clear();
        idempotencyKeys.clear();

        ConfigurationSection locksSec = yaml.getConfigurationSection("claim-locks");
        if (locksSec != null) {
            for (String key : locksSec.getKeys(false)) {
                ConfigurationSection s = locksSec.getConfigurationSection(key);
                if (s != null) {
                    String origKey = s.getString("key", key);
                    locks.put(origKey, new LeaseEntry(
                            s.getString("owner-server", ""),
                            s.getString("ownership-token", ""),
                            s.getLong("fencing-token", 1L),
                            s.getLong("acquired-at", 0L),
                            s.getLong("heartbeat-at", 0L),
                            s.getLong("expires-at", 0L),
                            s.getString("status", "COMPLETED"),
                            s.getLong("completed-at", 0L)
                    ));
                }
            }
        }

        for (String idem : yaml.getStringList("idempotency-keys")) {
            if (idem != null && !idem.isBlank()) {
                idempotencyKeys.add(idem);
            }
        }

        ConfigurationSection delSec = yaml.getConfigurationSection("deliveries");
        if (delSec != null) {
            for (String key : delSec.getKeys(false)) {
                ConfigurationSection s = delSec.getConfigurationSection(key);
                if (s == null) continue;
                String id = s.getString("delivery-id", key);
                UUID uuid;
                try {
                    uuid = UUID.fromString(s.getString("player-uuid", ""));
                } catch (IllegalArgumentException ignored) {
                    continue;
                }
                List<DeliveryAction> actions = new ArrayList<>();
                ConfigurationSection actSec = s.getConfigurationSection("actions");
                if (actSec != null) {
                    for (String aKey : actSec.getKeys(false)) {
                        ConfigurationSection as = actSec.getConfigurationSection(aKey);
                        if (as == null) continue;
                        DeliveryAction.ActionType aType;
                        try {
                            aType = DeliveryAction.ActionType.valueOf(as.getString("type", "CONSOLE_COMMAND"));
                        } catch (IllegalArgumentException ignored) {
                            aType = DeliveryAction.ActionType.CONSOLE_COMMAND;
                        }
                        actions.add(new DeliveryAction(
                                as.getString("action-id", id + "#a" + aKey),
                                id,
                                as.getInt("index", 0),
                                as.getString("definition", ""),
                                aType,
                                as.getString("idempotency-key", id + "#a" + aKey),
                                ActionStatus.fromString(as.getString("status"), ActionStatus.PENDING),
                                as.getInt("attempt-count", 0),
                                as.getLong("last-attempt-at", 0L),
                                as.getLong("completed-at", 0L),
                                as.getString("last-error", "")
                        ));
                    }
                }
                actions.sort(java.util.Comparator.comparingInt(DeliveryAction::actionIndex));
                RewardDelivery del = new RewardDelivery(
                        id,
                        uuid,
                        s.getString("player-name", "Unknown"),
                        s.getString("kind", "streak"),
                        s.getInt("milestone", 0),
                        s.getString("reward-id", ""),
                        s.getString("reward-name", ""),
                        s.getBoolean("require-online", true),
                        s.getBoolean("count-as-key", false),
                        s.getString("message", ""),
                        s.getString("broadcast", ""),
                        s.getLong("created-at", 0L),
                        s.getLong("updated-at", 0L),
                        s.getInt("attempt-count", 0),
                        s.getLong("next-retry-at", 0L),
                        DeliveryStatus.fromString(s.getString("status"), DeliveryStatus.PENDING),
                        s.getString("processing-server", ""),
                        s.getLong("lease-expires-at", 0L),
                        s.getLong("fencing-token", 0L),
                        s.getString("last-error", ""),
                        s.getLong("completed-at", 0L),
                        actions
                );
                deliveries.put(id, del);
            }
        }

        // Convert any legacy queued rewards from PlayerRecord not already tracked in deliveries
        for (PlayerRecord pr : state.getPlayers().values()) {
            for (QueuedReward qr : pr.getQueuedRewards()) {
                deliveries.putIfAbsent(qr.claimId(), RewardDelivery.fromQueuedReward(pr.getUuid(), pr.getName(), qr));
            }
        }

        ConfigurationSection distSec = yaml.getConfigurationSection("guild-distributions");
        if (distSec != null) {
            for (String key : distSec.getKeys(false)) {
                ConfigurationSection s = distSec.getConfigurationSection(key);
                if (s == null) continue;
                String distId = s.getString("distribution-id", key);
                List<GuildRecipientDelivery> recipients = new ArrayList<>();
                ConfigurationSection rSec = s.getConfigurationSection("recipients");
                if (rSec != null) {
                    for (String rk : rSec.getKeys(false)) {
                        ConfigurationSection rs = rSec.getConfigurationSection(rk);
                        if (rs == null) continue;
                        UUID pUuid;
                        try {
                            pUuid = UUID.fromString(rs.getString("player-uuid", ""));
                        } catch (IllegalArgumentException ignored) {
                            continue;
                        }
                        recipients.add(new GuildRecipientDelivery(
                                rs.getString("recipient-id", rk),
                                distId,
                                pUuid,
                                rs.getString("player-name", "Unknown"),
                                rs.getString("role-name", "MEMBER"),
                                RecipientDeliveryStatus.fromString(rs.getString("status"), RecipientDeliveryStatus.PENDING),
                                rs.getString("delivery-id", ""),
                                rs.getStringList("actions"),
                                rs.getString("message", ""),
                                rs.getBoolean("require-online", true),
                                rs.getBoolean("count-as-key", false),
                                rs.getString("bonus-notice", ""),
                                rs.getInt("attempt-count", 0),
                                rs.getString("last-error", ""),
                                rs.getLong("updated-at", 0L),
                                rs.getLong("completed-at", 0L)
                        ));
                    }
                }
                List<GuildGlobalAction> globals = new ArrayList<>();
                ConfigurationSection gSec = s.getConfigurationSection("global-actions");
                if (gSec != null) {
                    for (String gk : gSec.getKeys(false)) {
                        ConfigurationSection gs = gSec.getConfigurationSection(gk);
                        if (gs == null) continue;
                        globals.add(new GuildGlobalAction(
                                gs.getString("action-id", gk),
                                distId,
                                gs.getInt("index", 0),
                                gs.getString("command", ""),
                                ActionStatus.fromString(gs.getString("status"), ActionStatus.PENDING),
                                gs.getInt("attempt-count", 0),
                                gs.getLong("last-attempt-at", 0L),
                                gs.getLong("completed-at", 0L),
                                gs.getString("last-error", "")
                        ));
                    }
                }
                guildDistributions.put(distId, new GuildDistribution(
                        distId,
                        s.getLong("guild-id", 0L),
                        s.getString("guild-name", ""),
                        s.getString("reward-id", ""),
                        s.getString("reward-name", ""),
                        readDate(s, "reward-date"),
                        s.getInt("milestone", 0),
                        s.getInt("guild-streak", 0),
                        s.getInt("guild-size", 0),
                        s.getInt("qualified-members", 0),
                        s.getInt("goal-count", 0),
                        s.getString("leader-name", "Unknown"),
                        s.getString("broadcast", ""),
                        s.getString("webhook-event-key", ""),
                        s.getLong("created-at", 0L),
                        s.getLong("updated-at", 0L),
                        DistributionStatus.fromString(s.getString("status"), DistributionStatus.PENDING),
                        s.getInt("total-recipients", 0),
                        s.getInt("successful-recipients", 0),
                        s.getInt("failed-recipients", 0),
                        s.getInt("pending-recipients", 0),
                        ActionStatus.fromString(s.getString("global-command-status"), ActionStatus.COMPLETED),
                        s.getBoolean("rewards-granted-accounted", false),
                        s.getBoolean("broadcast-sent", false),
                        s.getBoolean("webhook-sent", false),
                        s.getString("last-error", ""),
                        s.getLong("completed-at", 0L),
                        recipients,
                        globals
                ));
            }
        }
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
        if (playersSection != null) {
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
    public synchronized void save(PluginState state) throws IOException {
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

        int lockIdx = 0;
        for (Map.Entry<String, LeaseEntry> entry : locks.entrySet()) {
            String lPath = "claim-locks.k" + (lockIdx++);
            LeaseEntry l = entry.getValue();
            yaml.set(lPath + ".key", entry.getKey());
            yaml.set(lPath + ".owner-server", l.ownerServer());
            yaml.set(lPath + ".ownership-token", l.ownershipToken());
            yaml.set(lPath + ".fencing-token", l.fencingToken());
            yaml.set(lPath + ".acquired-at", l.acquiredAt());
            yaml.set(lPath + ".heartbeat-at", l.heartbeatAt());
            yaml.set(lPath + ".expires-at", l.expiresAt());
            yaml.set(lPath + ".status", l.status());
            yaml.set(lPath + ".completed-at", l.completedAt());
        }

        if (!idempotencyKeys.isEmpty()) {
            yaml.set("idempotency-keys", new ArrayList<>(idempotencyKeys));
        }

        int dIdx = 0;
        for (RewardDelivery d : deliveries.values()) {
            String dPath = "deliveries.d" + (dIdx++);
            yaml.set(dPath + ".delivery-id", d.deliveryId());
            yaml.set(dPath + ".player-uuid", d.playerUuid().toString());
            yaml.set(dPath + ".player-name", d.playerName());
            yaml.set(dPath + ".kind", d.kind());
            yaml.set(dPath + ".milestone", d.milestone());
            yaml.set(dPath + ".reward-id", d.rewardId());
            yaml.set(dPath + ".reward-name", d.rewardName());
            yaml.set(dPath + ".require-online", d.requireOnline());
            yaml.set(dPath + ".count-as-key", d.countAsSeasonalKey());
            yaml.set(dPath + ".message", d.message());
            yaml.set(dPath + ".broadcast", d.broadcast());
            yaml.set(dPath + ".created-at", d.createdAt());
            yaml.set(dPath + ".updated-at", d.updatedAt());
            yaml.set(dPath + ".attempt-count", d.attemptCount());
            yaml.set(dPath + ".next-retry-at", d.nextRetryAt());
            yaml.set(dPath + ".status", d.status().name());
            yaml.set(dPath + ".processing-server", d.processingServer());
            yaml.set(dPath + ".lease-expires-at", d.leaseExpiresAt());
            yaml.set(dPath + ".fencing-token", d.fencingToken());
            yaml.set(dPath + ".last-error", d.lastError());
            yaml.set(dPath + ".completed-at", d.completedAt());
            for (DeliveryAction a : d.actions()) {
                String aPath = dPath + ".actions.a" + a.actionIndex();
                yaml.set(aPath + ".action-id", a.actionId());
                yaml.set(aPath + ".index", a.actionIndex());
                yaml.set(aPath + ".definition", a.commandOrDefinition());
                yaml.set(aPath + ".type", a.actionType().name());
                yaml.set(aPath + ".idempotency-key", a.idempotencyKey());
                yaml.set(aPath + ".status", a.status().name());
                yaml.set(aPath + ".attempt-count", a.attemptCount());
                yaml.set(aPath + ".last-attempt-at", a.lastAttemptAt());
                yaml.set(aPath + ".completed-at", a.completedAt());
                yaml.set(aPath + ".last-error", a.lastError());
            }
        }

        int gdIdx = 0;
        for (GuildDistribution gd : guildDistributions.values()) {
            String gdPath = "guild-distributions.g" + (gdIdx++);
            yaml.set(gdPath + ".distribution-id", gd.distributionId());
            yaml.set(gdPath + ".guild-id", gd.guildId());
            yaml.set(gdPath + ".guild-name", gd.guildName());
            yaml.set(gdPath + ".reward-id", gd.rewardId());
            yaml.set(gdPath + ".reward-name", gd.rewardName());
            yaml.set(gdPath + ".reward-date", dateString(gd.rewardDate()));
            yaml.set(gdPath + ".milestone", gd.milestone());
            yaml.set(gdPath + ".guild-streak", gd.guildStreak());
            yaml.set(gdPath + ".guild-size", gd.guildSize());
            yaml.set(gdPath + ".qualified-members", gd.qualifiedMembersCount());
            yaml.set(gdPath + ".goal-count", gd.goalCount());
            yaml.set(gdPath + ".leader-name", gd.leaderName());
            yaml.set(gdPath + ".broadcast", gd.broadcast());
            yaml.set(gdPath + ".webhook-event-key", gd.webhookEventKey());
            yaml.set(gdPath + ".created-at", gd.createdAt());
            yaml.set(gdPath + ".updated-at", gd.updatedAt());
            yaml.set(gdPath + ".status", gd.status().name());
            yaml.set(gdPath + ".total-recipients", gd.totalRecipients());
            yaml.set(gdPath + ".successful-recipients", gd.successfulRecipients());
            yaml.set(gdPath + ".failed-recipients", gd.failedRecipients());
            yaml.set(gdPath + ".pending-recipients", gd.pendingRecipients());
            yaml.set(gdPath + ".global-command-status", gd.globalCommandStatus().name());
            yaml.set(gdPath + ".rewards-granted-accounted", gd.rewardsGrantedAccounted());
            yaml.set(gdPath + ".broadcast-sent", gd.broadcastSent());
            yaml.set(gdPath + ".webhook-sent", gd.webhookSent());
            yaml.set(gdPath + ".last-error", gd.lastError());
            yaml.set(gdPath + ".completed-at", gd.completedAt());
            int rIdx = 0;
            for (GuildRecipientDelivery r : gd.recipients()) {
                String rPath = gdPath + ".recipients.r" + (rIdx++);
                yaml.set(rPath + ".recipient-id", r.recipientId());
                yaml.set(rPath + ".player-uuid", r.playerUuid().toString());
                yaml.set(rPath + ".player-name", r.playerName());
                yaml.set(rPath + ".role-name", r.roleName());
                yaml.set(rPath + ".status", r.status().name());
                yaml.set(rPath + ".delivery-id", r.deliveryId());
                yaml.set(rPath + ".actions", new ArrayList<>(r.actions()));
                yaml.set(rPath + ".message", r.message());
                yaml.set(rPath + ".require-online", r.requireOnline());
                yaml.set(rPath + ".count-as-key", r.countAsSeasonalKey());
                yaml.set(rPath + ".bonus-notice", r.bonusNotice());
                yaml.set(rPath + ".attempt-count", r.attemptCount());
                yaml.set(rPath + ".last-error", r.lastError());
                yaml.set(rPath + ".updated-at", r.updatedAt());
                yaml.set(rPath + ".completed-at", r.completedAt());
            }
            for (GuildGlobalAction ga : gd.globalActions()) {
                String gaPath = gdPath + ".global-actions.ga" + ga.actionIndex();
                yaml.set(gaPath + ".action-id", ga.actionId());
                yaml.set(gaPath + ".index", ga.actionIndex());
                yaml.set(gaPath + ".command", ga.command());
                yaml.set(gaPath + ".status", ga.status().name());
                yaml.set(gaPath + ".attempt-count", ga.attemptCount());
                yaml.set(gaPath + ".last-attempt-at", ga.lastAttemptAt());
                yaml.set(gaPath + ".completed-at", ga.completedAt());
                yaml.set(gaPath + ".last-error", ga.lastError());
            }
        }

        writeYamlAtomically(yaml);

        for (var entry : snapshots.entrySet()) {
            PlayerRecord record = state.getPlayers().get(entry.getKey());
            if (record != null) {
                PlayerRecord.Snapshot snap = entry.getValue();
                record.markSaved(
                        snap.version(),
                        snap.unsavedDailyDeltas(),
                        snap.pendingEnqueueIds(),
                        snap.fullDaysSyncNeeded(),
                        snap.stateVersion(),
                        snap.adminOverwrite(),
                        snap.dirtyFields()
                );
            }
        }
        for (var entry : guildSnapshots.entrySet()) {
            GuildRecord gRecord = state.getGuilds().get(entry.getKey());
            if (gRecord != null) {
                gRecord.markSaved(entry.getValue().version(), entry.getValue().adminOverwrite());
            }
        }
    }

    private void writeYamlAtomically(YamlConfiguration yaml) throws IOException {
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
    public boolean saveGuildWithFencing(GuildRecord record, LeaseResult lease) throws IOException, InvalidConfigurationException {
        if (lease != null && lease.acquired() && !validateLease(lease)) {
            return false;
        }
        saveGuild(record);
        return true;
    }

    @Override
    public boolean tryClaimLock(String lockKey, String ownerServer) {
        long now = System.currentTimeMillis();
        return locks.putIfAbsent(lockKey, new LeaseEntry(
                ownerServer, UUID.randomUUID().toString(), 1L, now, now, 0L, "COMPLETED", now)) == null;
    }

    @Override
    public boolean tryAcquireLease(String leaseKey, String ownerServer, long ttlMillis) {
        return tryAcquireLeaseResult(leaseKey, ownerServer, ttlMillis).acquired();
    }

    @Override
    public LeaseResult tryAcquireLeaseResult(String leaseKey, String ownerServer, long ttlMillis) {
        long now = System.currentTimeMillis();
        long exp = now + Math.max(1000L, ttlMillis);
        String token = UUID.randomUUID().toString();
        final LeaseEntry[] acquired = {null};
        locks.compute(leaseKey, (k, cur) -> {
            if (cur == null || (!"COMPLETED".equals(cur.status())
                    && ("RELEASED".equals(cur.status()) || "EXPIRED".equals(cur.status()) || cur.expiresAt() < now))) {
                long nextFence = cur == null ? 1L : (cur.fencingToken() + 1L);
                LeaseEntry entry = new LeaseEntry(ownerServer, token, nextFence, now, now, exp, "ACTIVE", 0L);
                acquired[0] = entry;
                return entry;
            }
            return cur;
        });
        if (acquired[0] == null) {
            return LeaseResult.failed(leaseKey);
        }
        LeaseEntry e = acquired[0];
        return new LeaseResult(true, leaseKey, ownerServer, token, e.fencingToken(), now, now, exp, "ACTIVE");
    }

    @Override
    public boolean renewLease(LeaseResult lease, long ttlMillis) {
        if (lease == null || !lease.acquired()) return false;
        long now = System.currentTimeMillis();
        long exp = now + Math.max(1000L, ttlMillis);
        final boolean[] ok = {false};
        locks.computeIfPresent(lease.lockKey(), (k, cur) -> {
            if ("ACTIVE".equals(cur.status()) && cur.ownershipToken().equals(lease.ownershipToken()) && cur.expiresAt() >= now) {
                ok[0] = true;
                return new LeaseEntry(cur.ownerServer(), cur.ownershipToken(), cur.fencingToken(), cur.acquiredAt(), now, exp, "ACTIVE", 0L);
            }
            return cur;
        });
        return ok[0];
    }

    @Override
    public boolean validateLease(LeaseResult lease) {
        if (lease == null || !lease.acquired()) return false;
        LeaseEntry cur = locks.get(lease.lockKey());
        return cur != null && "ACTIVE".equals(cur.status())
                && cur.ownershipToken().equals(lease.ownershipToken())
                && cur.expiresAt() >= System.currentTimeMillis();
    }

    @Override
    public boolean releaseLease(LeaseResult lease) {
        if (lease == null || !lease.acquired()) return false;
        final boolean[] ok = {false};
        locks.computeIfPresent(lease.lockKey(), (k, cur) -> {
            if ("ACTIVE".equals(cur.status()) && cur.ownershipToken().equals(lease.ownershipToken())) {
                ok[0] = true;
                return new LeaseEntry(cur.ownerServer(), cur.ownershipToken(), cur.fencingToken(), cur.acquiredAt(), cur.heartbeatAt(), 0L, "RELEASED", 0L);
            }
            return cur;
        });
        return ok[0];
    }

    @Override
    public boolean completeLease(LeaseResult lease) {
        if (lease == null || !lease.acquired()) return false;
        long now = System.currentTimeMillis();
        final boolean[] ok = {false};
        locks.computeIfPresent(lease.lockKey(), (k, cur) -> {
            if ("ACTIVE".equals(cur.status()) && cur.ownershipToken().equals(lease.ownershipToken())) {
                ok[0] = true;
                return new LeaseEntry(cur.ownerServer(), cur.ownershipToken(), cur.fencingToken(), cur.acquiredAt(), now, 0L, "COMPLETED", now);
            }
            return cur;
        });
        return ok[0];
    }

    @Override
    public void releaseLease(String leaseKey, String ownerServer) {
        locks.computeIfPresent(leaseKey, (k, cur) -> "ACTIVE".equals(cur.status()) && cur.ownerServer().equals(ownerServer)
                ? new LeaseEntry(cur.ownerServer(), cur.ownershipToken(), cur.fencingToken(), cur.acquiredAt(), cur.heartbeatAt(), 0L, "RELEASED", 0L)
                : cur);
    }

    @Override
    public void deleteClaimLock(String lockKey) {
        locks.remove(lockKey);
    }

    @Override
    public long cleanupClaimLocks(long completedBeforeMillis, long expiredBeforeMillis) {
        int removed = 0;
        var it = locks.entrySet().iterator();
        while (it.hasNext()) {
            LeaseEntry e = it.next().getValue();
            boolean shouldRemove = ("COMPLETED".equals(e.status()) && e.completedAt() > 0L && e.completedAt() < completedBeforeMillis)
                    || (("RELEASED".equals(e.status()) || "EXPIRED".equals(e.status())) && e.acquiredAt() < expiredBeforeMillis)
                    || ("ACTIVE".equals(e.status()) && e.expiresAt() > 0L && e.expiresAt() < expiredBeforeMillis);
            if (shouldRemove) {
                it.remove();
                removed++;
            }
        }
        return removed;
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
    public QueueResult enqueueQueuedReward(UUID uuid, String playerName, QueuedReward reward)
            throws IOException, InvalidConfigurationException {
        if (uuid == null || reward == null) {
            return QueueResult.storageError("", "Missing uuid or reward");
        }
        return enqueueDelivery(RewardDelivery.fromQueuedReward(uuid, playerName, reward));
    }

    @Override
    public QueueResult enqueueDelivery(RewardDelivery delivery) {
        if (delivery == null || delivery.deliveryId().isBlank()) {
            return QueueResult.storageError("", "Invalid delivery");
        }
        RewardDelivery existing = deliveries.putIfAbsent(delivery.deliveryId(), delivery);
        return existing == null
                ? QueueResult.success(delivery.deliveryId())
                : QueueResult.alreadyExists(delivery.deliveryId(), existing);
    }

    @Override
    public Optional<RewardDelivery> loadDelivery(String deliveryId) {
        return Optional.ofNullable(deliveries.get(deliveryId));
    }

    @Override
    public List<RewardDelivery> findDeliveriesForPlayer(UUID playerUuid, Set<DeliveryStatus> statuses) {
        return deliveries.values().stream()
                .filter(d -> playerUuid.equals(d.playerUuid()))
                .filter(d -> statuses == null || statuses.isEmpty() || statuses.contains(d.status()))
                .sorted(java.util.Comparator.comparingLong(RewardDelivery::createdAt))
                .toList();
    }

    @Override
    public List<RewardDelivery> findRecoverableDeliveries(long nowMillis, int limit) {
        return deliveries.values().stream()
                .filter(d -> d.status() == DeliveryStatus.PENDING
                        || ((d.status() == DeliveryStatus.PARTIALLY_DELIVERED || d.status() == DeliveryStatus.RETRY_PENDING)
                                && d.nextRetryAt() <= nowMillis)
                        || (d.status() == DeliveryStatus.PROCESSING && d.leaseExpiresAt() < nowMillis))
                .sorted(java.util.Comparator.comparingLong(RewardDelivery::createdAt))
                .limit(Math.max(1, limit))
                .toList();
    }

    @Override
    public Optional<RewardDelivery> tryClaimDelivery(String deliveryId, String serverId, long leaseDurationMillis) {
        long now = System.currentTimeMillis();
        long exp = now + Math.max(5_000L, leaseDurationMillis);
        final RewardDelivery[] claimed = {null};
        deliveries.computeIfPresent(deliveryId, (k, d) -> {
            boolean eligible = d.status() == DeliveryStatus.PENDING
                    || ((d.status() == DeliveryStatus.PARTIALLY_DELIVERED || d.status() == DeliveryStatus.RETRY_PENDING)
                            && d.nextRetryAt() <= now)
                    || (d.status() == DeliveryStatus.PROCESSING && d.leaseExpiresAt() < now);
            if (!eligible) return d;
            RewardDelivery next = new RewardDelivery(
                    d.deliveryId(), d.playerUuid(), d.playerName(), d.kind(), d.milestone(),
                    d.rewardId(), d.rewardName(), d.requireOnline(), d.countAsSeasonalKey(),
                    d.message(), d.broadcast(), d.createdAt(), now, d.attemptCount(),
                    d.nextRetryAt(), DeliveryStatus.PROCESSING, serverId, exp, d.fencingToken() + 1L,
                    d.lastError(), d.completedAt(), d.actions()
            );
            claimed[0] = next;
            return next;
        });
        return Optional.ofNullable(claimed[0]);
    }

    @Override
    public boolean updateDeliveryAction(String deliveryId, long expectedFencingToken, DeliveryAction action) {
        final boolean[] ok = {false};
        deliveries.computeIfPresent(deliveryId, (k, d) -> {
            if (d.status() != DeliveryStatus.PROCESSING || d.fencingToken() != expectedFencingToken) {
                return d;
            }
            List<DeliveryAction> nextActions = new ArrayList<>(d.actions().size());
            boolean replaced = false;
            for (DeliveryAction existing : d.actions()) {
                if (existing.actionId().equals(action.actionId()) && existing.status() != ActionStatus.COMPLETED) {
                    nextActions.add(action);
                    replaced = true;
                } else {
                    nextActions.add(existing);
                }
            }
            if (!replaced) return d;
            ok[0] = true;
            if (action.status() == ActionStatus.COMPLETED) {
                idempotencyKeys.add(action.idempotencyKey());
            }
            return new RewardDelivery(
                    d.deliveryId(), d.playerUuid(), d.playerName(), d.kind(), d.milestone(),
                    d.rewardId(), d.rewardName(), d.requireOnline(), d.countAsSeasonalKey(),
                    d.message(), d.broadcast(), d.createdAt(), System.currentTimeMillis(), d.attemptCount(),
                    d.nextRetryAt(), d.status(), d.processingServer(), d.leaseExpiresAt(), d.fencingToken(),
                    d.lastError(), d.completedAt(), nextActions
            );
        });
        return ok[0];
    }

    @Override
    public boolean updateDeliveryState(
            String deliveryId,
            long expectedFencingToken,
            DeliveryStatus expectedCurrent,
            DeliveryStatus nextStatus,
            int attemptCount,
            long nextRetryAt,
            String processingServer,
            long leaseExpiresAt,
            String lastError,
            long completedAt
    ) {
        if (expectedCurrent == null || nextStatus == null || !expectedCurrent.canTransitionTo(nextStatus, false)) {
            return false;
        }
        final boolean[] ok = {false};
        deliveries.computeIfPresent(deliveryId, (k, d) -> {
            if (d.status() != expectedCurrent || d.fencingToken() != expectedFencingToken) {
                return d;
            }
            ok[0] = true;
            return new RewardDelivery(
                    d.deliveryId(), d.playerUuid(), d.playerName(), d.kind(), d.milestone(),
                    d.rewardId(), d.rewardName(), d.requireOnline(), d.countAsSeasonalKey(),
                    d.message(), d.broadcast(), d.createdAt(), System.currentTimeMillis(), attemptCount,
                    nextRetryAt, nextStatus, processingServer, leaseExpiresAt, d.fencingToken(),
                    lastError, completedAt, d.actions()
            );
        });
        return ok[0];
    }

    @Override
    public boolean releaseDeliveryLease(
            String deliveryId,
            String serverId,
            long expectedFencingToken,
            DeliveryStatus nextStatus,
            int attemptCount,
            long nextRetryAt,
            String lastError
    ) {
        return updateDeliveryState(
                deliveryId, expectedFencingToken, DeliveryStatus.PROCESSING, nextStatus,
                attemptCount, nextRetryAt, "", 0L, lastError,
                nextStatus == DeliveryStatus.COMPLETED ? System.currentTimeMillis() : 0L
        );
    }

    @Override
    public boolean adminRecoverDelivery(String deliveryId, String operator) {
        final boolean[] ok = {false};
        long now = System.currentTimeMillis();
        String auditNote = "Manual recovery queued by " + (operator == null ? "CONSOLE" : operator);
        deliveries.computeIfPresent(deliveryId, (k, d) -> {
            if (d.status() == DeliveryStatus.COMPLETED || !d.status().canTransitionTo(DeliveryStatus.RETRY_PENDING, true)) {
                return d;
            }
            List<DeliveryAction> reset = new ArrayList<>(d.actions().size());
            for (DeliveryAction a : d.actions()) {
                reset.add(a.status() == ActionStatus.FAILED
                        ? a.withOutcome(ActionStatus.RETRY_PENDING, a.attemptCount(), a.lastAttemptAt(), 0L, auditNote)
                        : a);
            }
            ok[0] = true;
            return new RewardDelivery(
                    d.deliveryId(), d.playerUuid(), d.playerName(), d.kind(), d.milestone(),
                    d.rewardId(), d.rewardName(), d.requireOnline(), d.countAsSeasonalKey(),
                    d.message(), d.broadcast(), d.createdAt(), now, 0, now,
                    DeliveryStatus.RETRY_PENDING, "", 0L, d.fencingToken() + 1L, auditNote, 0L, reset
            );
        });
        return ok[0];
    }

    @Override
    public boolean adminCancelDelivery(String deliveryId, String operator, String reason) {
        final boolean[] ok = {false};
        long now = System.currentTimeMillis();
        String auditNote = "CANCELLED by " + (operator == null ? "CONSOLE" : operator)
                + (reason == null || reason.isBlank() ? "" : ": " + reason);
        deliveries.computeIfPresent(deliveryId, (k, d) -> {
            if (d.status().isTerminal()) return d;
            List<DeliveryAction> updated = new ArrayList<>(d.actions().size());
            for (DeliveryAction a : d.actions()) {
                updated.add(a.status() != ActionStatus.COMPLETED
                        ? a.withOutcome(ActionStatus.FAILED, a.attemptCount(), a.lastAttemptAt(), 0L, auditNote)
                        : a);
            }
            ok[0] = true;
            return new RewardDelivery(
                    d.deliveryId(), d.playerUuid(), d.playerName(), d.kind(), d.milestone(),
                    d.rewardId(), d.rewardName(), d.requireOnline(), d.countAsSeasonalKey(),
                    d.message(), d.broadcast(), d.createdAt(), now, d.attemptCount(), 0L,
                    DeliveryStatus.FAILED, "", 0L, d.fencingToken() + 1L, auditNote, 0L, updated
            );
        });
        return ok[0];
    }

    @Override
    public Map<DeliveryStatus, Long> countDeliveriesByStatus() {
        Map<DeliveryStatus, Long> counts = new EnumMap<>(DeliveryStatus.class);
        for (DeliveryStatus s : DeliveryStatus.values()) {
            counts.put(s, 0L);
        }
        for (RewardDelivery d : deliveries.values()) {
            counts.merge(d.status(), 1L, Long::sum);
        }
        return counts;
    }

    @Override
    public boolean hasIdempotencyKey(String key) {
        return key != null && idempotencyKeys.contains(key);
    }

    @Override
    public boolean tryRecordIdempotencyKey(String key, String category) {
        return key != null && !key.isBlank() && idempotencyKeys.add(key);
    }

    @Override
    public QueueResult createGuildDistribution(GuildDistribution dist) {
        if (dist == null || dist.distributionId().isBlank()) {
            return QueueResult.storageError("", "Invalid distribution");
        }
        GuildDistribution existing = guildDistributions.putIfAbsent(dist.distributionId(), dist);
        return existing == null ? QueueResult.success(dist.distributionId()) : QueueResult.alreadyExists(dist.distributionId(), null);
    }

    @Override
    public Optional<GuildDistribution> loadGuildDistribution(String distributionId) {
        return Optional.ofNullable(guildDistributions.get(distributionId));
    }

    @Override
    public List<GuildDistribution> findGuildDistributions(long guildId, Set<DistributionStatus> statuses) {
        return guildDistributions.values().stream()
                .filter(d -> d.guildId() == guildId)
                .filter(d -> statuses == null || statuses.isEmpty() || statuses.contains(d.status()))
                .sorted(java.util.Comparator.comparingLong(GuildDistribution::createdAt).reversed())
                .toList();
    }

    @Override
    public List<GuildDistribution> findIncompleteGuildDistributions(int limit) {
        return guildDistributions.values().stream()
                .filter(d -> !d.status().isTerminal())
                .sorted(java.util.Comparator.comparingLong(GuildDistribution::createdAt))
                .limit(Math.max(1, limit))
                .toList();
    }

    @Override
    public boolean updateGuildRecipient(GuildRecipientDelivery recipient) {
        final boolean[] ok = {false};
        guildDistributions.computeIfPresent(recipient.distributionId(), (k, d) -> {
            List<GuildRecipientDelivery> next = new ArrayList<>(d.recipients().size());
            for (GuildRecipientDelivery cur : d.recipients()) {
                if (cur.recipientId().equals(recipient.recipientId()) && !cur.status().isFinished()) {
                    next.add(recipient);
                    ok[0] = true;
                } else {
                    next.add(cur);
                }
            }
            return ok[0] ? d.withChildren(next, d.globalActions()) : d;
        });
        return ok[0];
    }

    @Override
    public boolean updateGuildGlobalAction(GuildGlobalAction action) {
        final boolean[] ok = {false};
        guildDistributions.computeIfPresent(action.distributionId(), (k, d) -> {
            List<GuildGlobalAction> next = new ArrayList<>(d.globalActions().size());
            for (GuildGlobalAction cur : d.globalActions()) {
                if (cur.actionId().equals(action.actionId()) && cur.status() != ActionStatus.COMPLETED) {
                    next.add(action);
                    ok[0] = true;
                } else {
                    next.add(cur);
                }
            }
            return ok[0] ? d.withChildren(d.recipients(), next) : d;
        });
        return ok[0];
    }

    @Override
    public boolean finalizeGuildDistribution(GuildDistribution dist, GuildRecord guildRecord, boolean incrementRewardsGranted) {
        long now = System.currentTimeMillis();
        guildDistributions.computeIfPresent(dist.distributionId(), (k, persisted) -> {
            int total = persisted.recipients().size();
            int succ = 0;
            int fail = 0;
            int pend = 0;
            for (GuildRecipientDelivery r : persisted.recipients()) {
                switch (r.status()) {
                    case COMPLETED, SKIPPED -> succ++;
                    case FAILED -> fail++;
                    case PENDING, PROCESSING, RETRY_PENDING -> pend++;
                }
            }
            ActionStatus globalStatus = ActionStatus.COMPLETED;
            for (GuildGlobalAction ga : persisted.globalActions()) {
                if (ga.status() == ActionStatus.FAILED) {
                    globalStatus = ActionStatus.FAILED;
                    break;
                }
                if (ga.status() == ActionStatus.RETRY_PENDING || ga.status() == ActionStatus.PENDING) {
                    globalStatus = ActionStatus.RETRY_PENDING;
                }
            }
            DistributionStatus computed;
            long completedAt = 0L;
            if (globalStatus == ActionStatus.COMPLETED && fail == 0 && pend == 0) {
                computed = DistributionStatus.COMPLETED;
                completedAt = now;
            } else if (fail > 0 || globalStatus == ActionStatus.FAILED) {
                computed = (succ > 0 || pend > 0) ? DistributionStatus.PARTIALLY_FAILED : DistributionStatus.FAILED;
            } else {
                computed = DistributionStatus.RETRY_PENDING;
            }
            boolean accounted = persisted.rewardsGrantedAccounted();
            if (incrementRewardsGranted && computed == DistributionStatus.COMPLETED && !accounted) {
                accounted = true;
                if (guildRecord != null) {
                    guildRecord.incrementRewardsGranted();
                }
            }
            return new GuildDistribution(
                    persisted.distributionId(), persisted.guildId(), persisted.guildName(), persisted.rewardId(),
                    persisted.rewardName(), persisted.rewardDate(), persisted.milestone(), persisted.guildStreak(),
                    persisted.guildSize(), persisted.qualifiedMembersCount(), persisted.goalCount(),
                    persisted.leaderName(), persisted.broadcast(), persisted.webhookEventKey(),
                    persisted.createdAt(), now, computed, total, succ, fail, pend, globalStatus,
                    accounted, dist.broadcastSent(), dist.webhookSent(), dist.lastError(), completedAt,
                    persisted.recipients(), persisted.globalActions()
            );
        });
        return true;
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
