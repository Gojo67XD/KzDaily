package com.kzdailyrewards.storage;

import com.kzdailyrewards.model.GuildRecord;
import com.kzdailyrewards.model.PlayerRecord;
import com.kzdailyrewards.model.PluginState;
import com.kzdailyrewards.model.QueuedReward;
import com.mongodb.MongoWriteException;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.FindOneAndUpdateOptions;
import com.mongodb.client.model.ReplaceOneModel;
import com.mongodb.client.model.ReplaceOptions;
import com.mongodb.client.model.ReturnDocument;
import com.mongodb.client.model.UpdateOneModel;
import com.mongodb.client.model.UpdateOptions;
import com.mongodb.client.model.Updates;
import com.mongodb.client.model.WriteModel;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.bukkit.plugin.Plugin;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

public final class MongoDailyRewardsStorage implements DailyRewardsBackend {

    private final Plugin plugin;
    private final String metaCollectionName;
    private final String playersCollectionName;
    private final String guildsCollectionName;
    private final String locksCollectionName;
    private MongoClient client;
    private MongoCollection<Document> metaCollection;
    private MongoCollection<Document> playersCollection;
    private MongoCollection<Document> guildsCollection;
    private MongoCollection<Document> locksCollection;

    public MongoDailyRewardsStorage(Plugin plugin) {
        this.plugin = plugin;
        String prefix = plugin.getConfig().getString("database.mongodb.collection-prefix", "kzdailyrewards_");
        if (prefix == null) {
            prefix = "kzdailyrewards_";
        }
        this.metaCollectionName = prefix + "metadata";
        this.playersCollectionName = prefix + "players";
        this.guildsCollectionName = prefix + "guilds";
        this.locksCollectionName = prefix + "claim_locks";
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
            locksCollection = database.getCollection(locksCollectionName);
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
            PlayerRecord record = playerFromDoc(doc);
            if (record != null) {
                state.getPlayers().put(record.getUuid(), record);
            }
        }

        for (Document gDoc : guildsCollection.find()) {
            GuildRecord gRecord = guildFromDoc(gDoc);
            if (gRecord != null) {
                state.getGuilds().put(gRecord.getGuildId(), gRecord);
            }
        }

        return state;
    }

    private PlayerRecord playerFromDoc(Document doc) {
        if (doc == null) {
            return null;
        }
        String id = doc.getString("_id");
        if (id == null) {
            return null;
        }
        UUID uuid;
        try {
            uuid = UUID.fromString(id);
        } catch (IllegalArgumentException exception) {
            return null;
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
        return record;
    }

    private GuildRecord guildFromDoc(Document gDoc) {
        if (gDoc == null) {
            return null;
        }
        Number idNum = gDoc.get("_id", Number.class);
        if (idNum == null || idNum.longValue() <= 0L) {
            return null;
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
        return gRecord;
    }

    @Override
    public Optional<PlayerRecord> loadPlayer(UUID uuid) {
        if (uuid == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(playerFromDoc(playersCollection.find(Filters.eq("_id", uuid.toString())).first()));
    }

    @Override
    public Optional<PlayerRecord> findPlayerByName(String name) {
        if (name == null || name.isBlank()) {
            return Optional.empty();
        }
        String pattern = "^" + java.util.regex.Pattern.quote(name.trim()) + "$";
        return Optional.ofNullable(playerFromDoc(playersCollection.find(Filters.regex("name", pattern, "i")).first()));
    }

    @Override
    public Optional<GuildRecord> loadGuild(long guildId) {
        if (guildId <= 0L) {
            return Optional.empty();
        }
        return Optional.ofNullable(guildFromDoc(guildsCollection.find(Filters.eq("_id", guildId)).first()));
    }

    @Override
    public void save(PluginState state) {
        UpdateOptions upsertUpdate = new UpdateOptions().upsert(true);

        List<String> onlineDates = new ArrayList<>();
        for (LocalDate date : Set.copyOf(state.getOnlineDates())) {
            onlineDates.add(date.toString());
        }

        List<Bson> metaOps = new ArrayList<>();
        metaOps.add(Updates.set("tracking_start_date", dateString(state.getTrackingStartDate())));
        metaOps.add(Updates.set("last_processed_date", dateString(state.getLastProcessedDate())));
        if (!onlineDates.isEmpty()) {
            metaOps.add(Updates.addEachToSet("online_dates", onlineDates));
        }
        metaOps.add(Updates.set("updated_at", System.currentTimeMillis()));
        metaCollection.updateOne(Filters.eq("_id", "global"), Updates.combine(metaOps), upsertUpdate);

        List<PlayerRecord> dirty = new ArrayList<>();
        List<PlayerRecord.Snapshot> snapshots = new ArrayList<>();
        for (PlayerRecord record : state.getPlayers().values()) {
            if (record.isDirty()) {
                dirty.add(record);
                snapshots.add(record.snapshot());
            }
        }

        if (!snapshots.isEmpty()) {
            savePlayerSnapshots(dirty, snapshots, System.currentTimeMillis());
        }

        List<GuildRecord> dirtyGuilds = new ArrayList<>();
        List<GuildRecord.Snapshot> guildSnapshots = new ArrayList<>();
        for (GuildRecord record : state.getGuilds().values()) {
            if (record.isDirty()) {
                dirtyGuilds.add(record);
                guildSnapshots.add(record.snapshot());
            }
        }

        if (!guildSnapshots.isEmpty()) {
            saveGuildSnapshots(dirtyGuilds, guildSnapshots, System.currentTimeMillis());
        }
    }

    @Override
    public void savePlayer(PlayerRecord record, PluginState metaSource) {
        if (record == null) {
            return;
        }
        if (metaSource != null && !metaSource.getOnlineDates().isEmpty()) {
            List<String> onlineDates = metaSource.getOnlineDates().stream().map(LocalDate::toString).toList();
            metaCollection.updateOne(
                    Filters.eq("_id", "global"),
                    Updates.addEachToSet("online_dates", onlineDates),
                    new UpdateOptions().upsert(true)
            );
        }
        savePlayerSnapshots(List.of(record), List.of(record.snapshot()), System.currentTimeMillis());
    }

    @Override
    public void saveGuild(GuildRecord record) {
        if (record == null) {
            return;
        }
        saveGuildSnapshots(List.of(record), List.of(record.snapshot()), System.currentTimeMillis());
    }

    private void savePlayerSnapshots(List<PlayerRecord> dirty, List<PlayerRecord.Snapshot> snapshots, long now) {
        ReplaceOptions replaceUpsert = new ReplaceOptions().upsert(true);
        UpdateOptions updateUpsert = new UpdateOptions().upsert(true);
        List<WriteModel<Document>> writes = new ArrayList<>(snapshots.size());

        for (PlayerRecord.Snapshot s : snapshots) {
            String uuidStr = s.uuid().toString();
            if (s.fullDaysSyncNeeded()) {
                Document daysDoc = new Document();
                for (Map.Entry<LocalDate, Long> entry : s.dailySeconds().entrySet()) {
                    daysDoc.put(entry.getKey().toString(), entry.getValue());
                }
                List<String> notifications = s.qualificationNotifications().stream().map(LocalDate::toString).toList();
                List<Document> queuedDocs = s.queuedRewards().stream().map(MongoDailyRewardsStorage::queuedToDoc).toList();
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
                writes.add(new ReplaceOneModel<>(Filters.eq("_id", uuidStr), doc, replaceUpsert));
                continue;
            }

            List<Bson> ops = new ArrayList<>();
            ops.add(Updates.set("name", s.name() == null || s.name().isBlank() ? "Unknown" : s.name()));
            for (Map.Entry<LocalDate, Long> delta : s.unsavedDailyDeltas().entrySet()) {
                if (delta.getValue() > 0L) {
                    ops.add(Updates.inc("days." + delta.getKey(), delta.getValue()));
                }
            }
            if (!s.qualificationNotifications().isEmpty()) {
                List<String> notifications = s.qualificationNotifications().stream().map(LocalDate::toString).toList();
                ops.add(Updates.addEachToSet("qualification_notifications", notifications));
            }
            if (s.stateDirty() || s.adminOverwrite()) {
                ops.add(Updates.set("current_streak", s.currentStreak()));
                ops.add(Updates.set("longest_streak", s.longestStreak()));
                ops.add(Updates.set("total_qualified_days", s.totalQualifiedDays()));
                ops.add(Updates.set("completed_streak_cycles", s.completedStreakCycles()));
                ops.add(Updates.set("total_streak_rewards", s.totalStreakRewardsClaimed()));
                ops.add(Updates.set("total_referral_rewards", s.totalReferralRewardsClaimed()));
                ops.add(Updates.set("last_processed_date", dateString(s.lastProcessedDate())));
                ops.add(Updates.set("last_qualified_date", dateString(s.lastQualifiedDate())));
                ops.add(Updates.set("pending_reward_id", s.pendingRewardId()));
                ops.add(Updates.set("reward_attempted", s.rewardAttempted()));
                ops.add(Updates.set("referral_milestone_claimed", s.referralMilestoneClaimed()));
                ops.add(Updates.set("streak_seasonal_keys", s.streakSeasonalKeys()));
                ops.add(Updates.set("referral_seasonal_keys", s.referralSeasonalKeys()));
                ops.add(Updates.set("claimed_streak_milestones", new ArrayList<>(s.claimedStreakMilestones())));
                ops.add(Updates.set("claimed_referral_milestones", new ArrayList<>(s.claimedReferralMilestones())));
            } else {
                ops.add(Updates.setOnInsert("current_streak", 0));
                ops.add(Updates.setOnInsert("longest_streak", 0));
                ops.add(Updates.setOnInsert("total_qualified_days", 0));
                ops.add(Updates.setOnInsert("completed_streak_cycles", 0));
                ops.add(Updates.setOnInsert("total_streak_rewards", 0));
                ops.add(Updates.setOnInsert("total_referral_rewards", 0));
                ops.add(Updates.setOnInsert("last_processed_date", null));
                ops.add(Updates.setOnInsert("last_qualified_date", null));
                ops.add(Updates.setOnInsert("pending_reward_id", null));
                ops.add(Updates.setOnInsert("reward_attempted", false));
                ops.add(Updates.setOnInsert("referral_milestone_claimed", false));
                ops.add(Updates.setOnInsert("streak_seasonal_keys", 0));
                ops.add(Updates.setOnInsert("referral_seasonal_keys", 0));
                ops.add(Updates.setOnInsert("claimed_streak_milestones", List.of()));
                ops.add(Updates.setOnInsert("claimed_referral_milestones", List.of()));
            }
            if (!s.pendingEnqueueIds().isEmpty()) {
                List<Document> toAdd = s.queuedRewards().stream()
                        .filter(q -> s.pendingEnqueueIds().contains(q.claimId()))
                        .map(MongoDailyRewardsStorage::queuedToDoc)
                        .toList();
                if (!toAdd.isEmpty()) {
                    ops.add(Updates.pushEach("queued_rewards", toAdd));
                }
            }
            ops.add(Updates.set("updated_at", now));
            writes.add(new UpdateOneModel<>(Filters.eq("_id", uuidStr), Updates.combine(ops), updateUpsert));
        }

        if (!writes.isEmpty()) {
            playersCollection.bulkWrite(writes);
            for (int i = 0; i < dirty.size(); i++) {
                PlayerRecord.Snapshot snap = snapshots.get(i);
                dirty.get(i).markSaved(
                        snap.version(),
                        snap.unsavedDailyDeltas(),
                        snap.pendingEnqueueIds(),
                        snap.fullDaysSyncNeeded(),
                        snap.stateVersion(),
                        snap.adminOverwrite()
                );
            }
        }
    }

    private void saveGuildSnapshots(List<GuildRecord> dirtyGuilds, List<GuildRecord.Snapshot> guildSnapshots, long now) {
        ReplaceOptions upsert = new ReplaceOptions().upsert(true);
        List<WriteModel<Document>> guildWrites = new ArrayList<>(guildSnapshots.size());
        for (GuildRecord.Snapshot s : guildSnapshots) {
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
    public boolean tryClaimLock(String lockKey, String ownerServer) {
        try {
            locksCollection.insertOne(new Document("_id", lockKey)
                    .append("owner_server", ownerServer)
                    .append("acquired_at", System.currentTimeMillis()));
            return true;
        } catch (MongoWriteException exception) {
            if (exception.getError().getCode() == 11000) {
                return false;
            }
            throw exception;
        }
    }

    @Override
    public boolean tryAcquireLease(String leaseKey, String ownerServer, long ttlMillis) {
        long now = System.currentTimeMillis();
        locksCollection.deleteOne(Filters.and(
                Filters.eq("_id", leaseKey),
                Filters.lt("acquired_at", now - Math.max(1000L, ttlMillis))
        ));
        return tryClaimLock(leaseKey, ownerServer);
    }

    @Override
    public void releaseLease(String leaseKey, String ownerServer) {
        locksCollection.deleteOne(Filters.and(
                Filters.eq("_id", leaseKey),
                Filters.eq("owner_server", ownerServer)
        ));
    }

    @Override
    public void deleteClaimLock(String lockKey) {
        locksCollection.deleteOne(Filters.eq("_id", lockKey));
    }

    @Override
    public boolean tryConsumeQueuedReward(UUID uuid, String claimId) {
        if (uuid == null || claimId == null || claimId.isBlank()) {
            return false;
        }
        Document before = playersCollection.findOneAndUpdate(
                Filters.and(
                        Filters.eq("_id", uuid.toString()),
                        Filters.elemMatch("queued_rewards", Filters.eq("claim_id", claimId))
                ),
                Updates.pull("queued_rewards", Filters.eq("claim_id", claimId)),
                new FindOneAndUpdateOptions().returnDocument(ReturnDocument.BEFORE)
        );
        return before != null;
    }

    @Override
    public void enqueueQueuedReward(UUID uuid, String playerName, QueuedReward reward) {
        if (uuid == null || reward == null) {
            return;
        }
        String uuidStr = uuid.toString();
        String safeName = (playerName == null || playerName.isBlank()) ? "Unknown" : playerName;
        playersCollection.updateOne(
                Filters.and(
                        Filters.eq("_id", uuidStr),
                        Filters.ne("queued_rewards.claim_id", reward.claimId())
                ),
                Updates.combine(
                        Updates.setOnInsert("name", safeName),
                        Updates.push("queued_rewards", queuedToDoc(reward)),
                        Updates.set("updated_at", System.currentTimeMillis())
                ),
                new UpdateOptions().upsert(true)
        );
    }

    private static Document queuedToDoc(QueuedReward qr) {
        return new Document("claim_id", qr.claimId())
                .append("kind", qr.kind())
                .append("milestone", qr.milestone())
                .append("reward_name", qr.rewardName())
                .append("commands", new ArrayList<>(qr.commands()))
                .append("message", qr.message())
                .append("broadcast", qr.broadcast())
                .append("count_as_key", qr.countAsSeasonalKey())
                .append("created_at", qr.createdAt());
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
