package com.kzdailyrewards.storage;

import com.kzdailyrewards.model.GuildRecord;
import com.kzdailyrewards.model.PlayerRecord;
import com.kzdailyrewards.model.PluginState;
import com.kzdailyrewards.model.QueuedReward;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.ReplaceOneModel;
import com.mongodb.client.model.ReplaceOptions;
import com.mongodb.client.model.WriteModel;
import org.bson.Document;
import org.bukkit.plugin.java.JavaPlugin;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

public final class MongoDailyRewardsStorage implements DailyRewardsBackend {

    private final JavaPlugin plugin;
    private final String metaCollectionName;
    private final String playersCollectionName;
    private final String guildsCollectionName;
    private MongoClient client;
    private MongoCollection<Document> metaCollection;
    private MongoCollection<Document> playersCollection;
    private MongoCollection<Document> guildsCollection;

    public MongoDailyRewardsStorage(JavaPlugin plugin) {
        this.plugin = plugin;
        String prefix = plugin.getConfig().getString("database.mongodb.collection-prefix", "kzdailyrewards_");
        if (prefix == null) {
            prefix = "kzdailyrewards_";
        }
        this.metaCollectionName = prefix + "metadata";
        this.playersCollectionName = prefix + "players";
        this.guildsCollectionName = prefix + "guilds";
    }

    @Override
    public void init() {
        ClassLoader previousCl = Thread.currentThread().getContextClassLoader();
        Thread.currentThread().setContextClassLoader(plugin.getClass().getClassLoader());
        try {
            String uri = buildUri();
            String databaseName = plugin.getConfig().getString("database.mongodb.database", "kzplugins");
            client = MongoClients.create(uri);
            MongoDatabase database = client.getDatabase(databaseName);
            metaCollection = database.getCollection(metaCollectionName);
            playersCollection = database.getCollection(playersCollectionName);
            guildsCollection = database.getCollection(guildsCollectionName);
        } finally {
            Thread.currentThread().setContextClassLoader(previousCl);
        }
    }

    private String buildUri() {
        String configuredUri = plugin.getConfig().getString("database.mongodb.uri", "");
        if (configuredUri != null && !configuredUri.isBlank()) {
            return configuredUri.trim();
        }

        String host = plugin.getConfig().getString("database.mongodb.host", "127.0.0.1");
        int port = plugin.getConfig().getInt("database.mongodb.port", 27017);
        String username = plugin.getConfig().getString("database.mongodb.username", "");
        String password = plugin.getConfig().getString("database.mongodb.password", "");
        String authSource = plugin.getConfig().getString("database.mongodb.auth-source", "admin");

        if (username != null && !username.isBlank()) {
            String encodedUser = URLEncoder.encode(username, StandardCharsets.UTF_8);
            String encodedPass = URLEncoder.encode(password == null ? "" : password, StandardCharsets.UTF_8);
            return "mongodb://" + encodedUser + ":" + encodedPass
                    + "@" + host + ":" + port + "/?authSource="
                    + URLEncoder.encode(authSource, StandardCharsets.UTF_8);
        }

        return "mongodb://" + host + ":" + port;
    }

    @Override
    public PluginState load() {
        PluginState state = new PluginState();

        Document metaDoc = metaCollection.find(Filters.eq("_id", "global")).first();
        if (metaDoc != null) {
            state.setTrackingStartDate(parseDate(metaDoc.getString("tracking_start_date")));
            state.setLastProcessedDate(parseDate(metaDoc.getString("last_processed_date")));
            state.setLastGuildProcessedDate(parseDate(metaDoc.getString("last_guild_processed_date")));
            List<String> dates = metaDoc.getList("online_dates", String.class);
            if (dates != null) {
                for (String d : dates) {
                    LocalDate parsed = parseDate(d);
                    if (parsed != null) {
                        state.getOnlineDates().add(parsed);
                    }
                }
            }
        }

        for (Document doc : playersCollection.find()) {
            String id = doc.getString("_id");
            if (id == null) {
                continue;
            }
            UUID uuid;
            try {
                uuid = UUID.fromString(id);
            } catch (IllegalArgumentException exception) {
                continue;
            }

            String name = doc.getString("name");
            PlayerRecord record = new PlayerRecord(uuid, name == null ? "Unknown" : name);

            Document daysDoc = doc.get("days", Document.class);
            if (daysDoc != null) {
                for (Map.Entry<String, Object> entry : daysDoc.entrySet()) {
                    LocalDate date = parseDate(entry.getKey());
                    if (date != null && entry.getValue() instanceof Number num) {
                        record.loadDailySeconds(date, num.longValue());
                    }
                }
            }

            List<String> notifications = doc.getList("qualification_notifications", String.class);
            if (notifications != null) {
                for (String d : notifications) {
                    LocalDate parsed = parseDate(d);
                    if (parsed != null) {
                        record.loadQualificationNotification(parsed);
                    }
                }
            }

            record.loadRewardFields(
                    name,
                    doc.getInteger("current_streak", 0),
                    doc.getInteger("longest_streak", 0),
                    parseDate(doc.getString("last_processed_date")),
                    parseDate(doc.getString("last_qualified_date")),
                    doc.getString("pending_reward_id"),
                    Boolean.TRUE.equals(doc.getBoolean("reward_attempted")),
                    Boolean.TRUE.equals(doc.getBoolean("referral_milestone_claimed")),
                    doc.getInteger("streak_seasonal_keys", 0),
                    doc.getInteger("referral_seasonal_keys", 0)
            );
            record.loadTotals(
                    doc.getInteger("total_qualified_days", 0),
                    doc.getInteger("completed_streak_cycles", 0),
                    doc.getInteger("total_streak_rewards", 0),
                    doc.getInteger("total_referral_rewards", 0)
            );

            List<Integer> streakMilestones = doc.getList("claimed_streak_milestones", Integer.class);
            if (streakMilestones != null) {
                record.loadClaimedStreakMilestones(new TreeSet<>(streakMilestones));
            }

            List<Integer> referralMilestones = doc.getList("claimed_referral_milestones", Integer.class);
            Set<Integer> referralSet = referralMilestones == null ? new TreeSet<>() : new TreeSet<>(referralMilestones);
            if (referralSet.isEmpty() && record.isReferralMilestoneClaimed()) {
                int legacyReq = Math.max(1, plugin.getConfig().getInt("referrals.required-qualified-referrals", 10));
                referralSet.add(legacyReq);
            }
            record.loadClaimedReferralMilestones(referralSet);

            List<Document> queuedDocs = doc.getList("queued_rewards", Document.class);
            if (queuedDocs != null) {
                List<QueuedReward> queued = new ArrayList<>();
                for (Document qDoc : queuedDocs) {
                    List<String> cmds = qDoc.getList("commands", String.class);
                    queued.add(new QueuedReward(
                            qDoc.getString("claim_id"),
                            qDoc.getString("kind"),
                            qDoc.getInteger("milestone", 0),
                            qDoc.getString("reward_name"),
                            cmds == null ? List.of() : cmds,
                            qDoc.getString("message"),
                            qDoc.getString("broadcast"),
                            Boolean.TRUE.equals(qDoc.getBoolean("count_as_key")),
                            qDoc.getLong("created_at") == null ? 0L : qDoc.getLong("created_at")
                    ));
                }
                record.loadQueuedRewards(queued);
            }

            state.getPlayers().put(uuid, record);
        }

        for (Document gDoc : guildsCollection.find()) {
            Number idNum = gDoc.get("_id", Number.class);
            if (idNum == null || idNum.longValue() <= 0L) {
                continue;
            }
            long guildId = idNum.longValue();
            String gName = gDoc.getString("name");
            GuildRecord gRecord = new GuildRecord(guildId, gName == null ? ("Guild#" + guildId) : gName);
            List<Integer> streakMilestones = gDoc.getList("claimed_streak_milestones", Integer.class);
            List<Integer> sizeMilestones = gDoc.getList("claimed_size_milestones", Integer.class);
            gRecord.loadFields(
                    gName,
                    gDoc.getInteger("current_streak", 0),
                    gDoc.getInteger("longest_streak", 0),
                    parseDate(gDoc.getString("last_processed_date")),
                    parseDate(gDoc.getString("last_qualified_date")),
                    gDoc.getInteger("last_qualified_members", 0),
                    gDoc.getInteger("total_rewards_granted", 0),
                    streakMilestones == null ? Set.of() : new TreeSet<>(streakMilestones),
                    sizeMilestones == null ? Set.of() : new TreeSet<>(sizeMilestones)
            );
            gRecord.loadTotals(
                    gDoc.getInteger("total_qualified_days", 0),
                    gDoc.getInteger("completed_streak_cycles", 0)
            );
            state.getGuilds().put(guildId, gRecord);
        }

        return state;
    }

    @Override
    public void save(PluginState state) {
        ReplaceOptions upsert = new ReplaceOptions().upsert(true);

        List<String> onlineDates = new ArrayList<>();
        for (LocalDate date : Set.copyOf(state.getOnlineDates())) {
            onlineDates.add(date.toString());
        }

        Document metaDoc = new Document("_id", "global")
                .append("tracking_start_date", dateString(state.getTrackingStartDate()))
                .append("last_processed_date", dateString(state.getLastProcessedDate()))
                .append("last_guild_processed_date", dateString(state.getLastGuildProcessedDate()))
                .append("online_dates", onlineDates)
                .append("updated_at", System.currentTimeMillis());

        metaCollection.replaceOne(Filters.eq("_id", "global"), metaDoc, upsert);

        List<PlayerRecord> dirty = new ArrayList<>();
        List<PlayerRecord.Snapshot> snapshots = new ArrayList<>();
        List<WriteModel<Document>> writes = new ArrayList<>();
        long now = System.currentTimeMillis();

        for (PlayerRecord record : state.getPlayers().values()) {
            if (!record.isDirty()) {
                continue;
            }
            PlayerRecord.Snapshot s = record.snapshot();
            dirty.add(record);
            snapshots.add(s);

            Document daysDoc = new Document();
            for (Map.Entry<LocalDate, Long> entry : s.dailySeconds().entrySet()) {
                daysDoc.put(entry.getKey().toString(), entry.getValue());
            }

            List<String> notifications = new ArrayList<>();
            for (LocalDate date : s.qualificationNotifications()) {
                notifications.add(date.toString());
            }

            List<Document> queuedDocs = new ArrayList<>(s.queuedRewards().size());
            for (QueuedReward qr : s.queuedRewards()) {
                queuedDocs.add(new Document("claim_id", qr.claimId())
                        .append("kind", qr.kind())
                        .append("milestone", qr.milestone())
                        .append("reward_name", qr.rewardName())
                        .append("commands", new ArrayList<>(qr.commands()))
                        .append("message", qr.message())
                        .append("broadcast", qr.broadcast())
                        .append("count_as_key", qr.countAsSeasonalKey())
                        .append("created_at", qr.createdAt()));
            }

            String uuidStr = s.uuid().toString();
            Document doc = new Document("_id", uuidStr)
                    .append("name", s.name() == null || s.name().isBlank() ? "Unknown" : s.name())
                    .append("days", daysDoc)
                    .append("qualification_notifications", notifications)
                    .append("current_streak", s.currentStreak())
                    .append("longest_streak", s.longestStreak())
                    .append("total_qualified_days", s.totalQualifiedDays())
                    .append("completed_streak_cycles", s.completedStreakCycles())
                    .append("total_streak_rewards", s.totalStreakRewardsClaimed())
                    .append("total_referral_rewards", s.totalReferralRewardsClaimed())
                    .append("last_processed_date", dateString(s.lastProcessedDate()))
                    .append("last_qualified_date", dateString(s.lastQualifiedDate()))
                    .append("pending_reward_id", s.pendingRewardId())
                    .append("reward_attempted", s.rewardAttempted())
                    .append("referral_milestone_claimed", s.referralMilestoneClaimed())
                    .append("streak_seasonal_keys", s.streakSeasonalKeys())
                    .append("referral_seasonal_keys", s.referralSeasonalKeys())
                    .append("claimed_streak_milestones", new ArrayList<>(s.claimedStreakMilestones()))
                    .append("claimed_referral_milestones", new ArrayList<>(s.claimedReferralMilestones()))
                    .append("queued_rewards", queuedDocs)
                    .append("updated_at", now);

            writes.add(new ReplaceOneModel<>(Filters.eq("_id", uuidStr), doc, upsert));
        }

        if (!writes.isEmpty()) {
            playersCollection.bulkWrite(writes);
            for (int i = 0; i < dirty.size(); i++) {
                dirty.get(i).markSaved(snapshots.get(i).version());
            }
        }

        List<GuildRecord> dirtyGuilds = new ArrayList<>();
        List<GuildRecord.Snapshot> guildSnapshots = new ArrayList<>();
        List<WriteModel<Document>> guildWrites = new ArrayList<>();
        for (GuildRecord record : state.getGuilds().values()) {
            if (!record.isDirty()) {
                continue;
            }
            GuildRecord.Snapshot s = record.snapshot();
            dirtyGuilds.add(record);
            guildSnapshots.add(s);

            Document gDoc = new Document("_id", s.guildId())
                    .append("name", s.name() == null || s.name().isBlank() ? ("Guild#" + s.guildId()) : s.name())
                    .append("current_streak", s.currentStreak())
                    .append("longest_streak", s.longestStreak())
                    .append("total_qualified_days", s.totalQualifiedDays())
                    .append("completed_streak_cycles", s.completedStreakCycles())
                    .append("last_processed_date", dateString(s.lastProcessedDate()))
                    .append("last_qualified_date", dateString(s.lastQualifiedDate()))
                    .append("last_qualified_members", s.lastQualifiedMembers())
                    .append("total_rewards_granted", s.totalRewardsGranted())
                    .append("claimed_streak_milestones", new ArrayList<>(s.claimedStreakMilestones()))
                    .append("claimed_size_milestones", new ArrayList<>(s.claimedSizeMilestones()))
                    .append("updated_at", now);

            guildWrites.add(new ReplaceOneModel<>(Filters.eq("_id", s.guildId()), gDoc, upsert));
        }

        if (!guildWrites.isEmpty()) {
            guildsCollection.bulkWrite(guildWrites);
            for (int i = 0; i < dirtyGuilds.size(); i++) {
                dirtyGuilds.get(i).markSaved(guildSnapshots.get(i).version());
            }
        }
    }

    @Override
    public void close() {
        if (client != null) {
            client.close();
            client = null;
        }
    }

    private static String dateString(LocalDate date) {
        return date == null ? null : date.toString();
    }

    private static LocalDate parseDate(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(value);
        } catch (RuntimeException exception) {
            return null;
        }
    }
}
