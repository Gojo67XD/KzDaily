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
import com.mongodb.MongoWriteException;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.FindOneAndUpdateOptions;
import com.mongodb.client.model.Indexes;
import com.mongodb.client.model.ReplaceOneModel;
import com.mongodb.client.model.ReplaceOptions;
import com.mongodb.client.model.ReturnDocument;
import com.mongodb.client.model.Sorts;
import com.mongodb.client.model.UpdateOneModel;
import com.mongodb.client.model.UpdateOptions;
import com.mongodb.client.model.Updates;
import com.mongodb.client.model.WriteModel;
import com.mongodb.client.result.DeleteResult;
import com.mongodb.client.result.UpdateResult;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.bukkit.plugin.Plugin;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

public final class MongoDailyRewardsStorage implements DailyRewardsBackend {

    private final Plugin plugin;
    private final String prefix;
    private MongoClient client;
    private MongoCollection<Document> metaCollection;
    private MongoCollection<Document> playersCollection;
    private MongoCollection<Document> guildsCollection;
    private MongoCollection<Document> locksCollection;
    private MongoCollection<Document> deliveriesCollection;
    private MongoCollection<Document> guildDistCollection;
    private MongoCollection<Document> idempotencyCollection;

    public MongoDailyRewardsStorage(Plugin plugin) {
        this.plugin = plugin;
        String rawPrefix = plugin.getConfig().getString("database.mongodb.collection-prefix", "kzdailyrewards_");
        this.prefix = rawPrefix == null ? "kzdailyrewards_" : rawPrefix;
    }

    @Override
    public LockingCapability getLockingCapability() {
        return LockingCapability.DISTRIBUTED_ATOMIC;
    }

    @Override
    public void init() {
        ClassLoader cl = plugin.getClass().getClassLoader();
        try {
            Class.forName("com.mongodb.client.MongoClients", true, cl);
        } catch (ClassNotFoundException exception) {
            throw new IllegalStateException(
                    "Missing MongoDB driver 'org.mongodb:mongodb-driver-sync' for database.active-db=mongodb.",
                    exception
            );
        }

        ClassLoader previousCl = Thread.currentThread().getContextClassLoader();
        Thread.currentThread().setContextClassLoader(cl);
        try {
            String uri = buildUri();
            String databaseName = plugin.getConfig().getString("database.mongodb.database", "kzplugins");
            client = MongoClients.create(uri);
            MongoDatabase database = client.getDatabase(databaseName);
            metaCollection = database.getCollection(prefix + "metadata");
            playersCollection = database.getCollection(prefix + "players");
            guildsCollection = database.getCollection(prefix + "guilds");
            locksCollection = database.getCollection(prefix + "claim_locks");
            deliveriesCollection = database.getCollection(prefix + "deliveries");
            guildDistCollection = database.getCollection(prefix + "guild_distributions");
            idempotencyCollection = database.getCollection(prefix + "idempotency_keys");

            deliveriesCollection.createIndex(Indexes.ascending("player_uuid", "status"));
            deliveriesCollection.createIndex(Indexes.ascending("status", "lease_expires_at"));
            deliveriesCollection.createIndex(Indexes.ascending("status", "next_retry_at"));
            guildDistCollection.createIndex(Indexes.ascending("guild_id", "reward_date"));
            guildDistCollection.createIndex(Indexes.ascending("status", "updated_at"));
            locksCollection.createIndex(Indexes.ascending("status", "expires_at"));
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
        Long ver = doc.getLong("version");
        if (ver != null) {
            record.setRemoteVersion(ver);
        }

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

        List<QueuedReward> queued = new ArrayList<>();
        for (RewardDelivery del : findDeliveriesForPlayer(uuid, Set.of(
                DeliveryStatus.PENDING, DeliveryStatus.PARTIALLY_DELIVERED, DeliveryStatus.RETRY_PENDING))) {
            queued.add(del.toQueuedReward());
        }
        List<Document> queuedDocs = doc.getList("queued_rewards", Document.class);
        if (queuedDocs != null) {
            for (Document qDoc : queuedDocs) {
                String claimId = qDoc.getString("claim_id");
                if (claimId != null && queued.stream().noneMatch(q -> q.claimId().equals(claimId))) {
                    List<String> cmds = qDoc.getList("commands", String.class);
                    queued.add(new QueuedReward(
                            claimId,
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
            }
        }
        record.loadQueuedRewards(queued);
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
        Long ver = gDoc.getLong("version");
        if (ver != null) {
            gRecord.setRemoteVersion(ver);
        }
        Long fence = gDoc.getLong("last_fencing_token");
        if (fence != null) {
            gRecord.setLastFencingToken(fence);
        }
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

    @Override
    public boolean saveGuildWithFencing(GuildRecord record, LeaseResult lease) {
        if (record == null) {
            return false;
        }
        if (lease == null || !lease.acquired()) {
            saveGuild(record);
            return true;
        }
        if (!validateLease(lease)) {
            return false;
        }
        GuildRecord.Snapshot s = record.snapshot();
        long now = System.currentTimeMillis();
        Bson filter = Filters.and(
                Filters.eq("_id", s.guildId()),
                Filters.or(
                        Filters.exists("last_fencing_token", false),
                        Filters.lte("last_fencing_token", lease.fencingToken())
                )
        );
        UpdateResult res = guildsCollection.updateOne(
                filter,
                Updates.combine(
                        Updates.set("name", s.name() == null || s.name().isBlank() ? ("Guild#" + s.guildId()) : s.name()),
                        Updates.set("current_streak", s.currentStreak()),
                        Updates.set("longest_streak", s.longestStreak()),
                        Updates.set("total_qualified_days", s.totalQualifiedDays()),
                        Updates.set("completed_streak_cycles", s.completedStreakCycles()),
                        Updates.set("last_processed_date", dateString(s.lastProcessedDate())),
                        Updates.set("last_qualified_date", dateString(s.lastQualifiedDate())),
                        Updates.set("last_qualified_members", s.lastQualifiedMembers()),
                        Updates.set("claimed_streak_milestones", new ArrayList<>(s.claimedStreakMilestones())),
                        Updates.set("claimed_size_milestones", new ArrayList<>(s.claimedSizeMilestones())),
                        Updates.setOnInsert("total_rewards_granted", s.totalRewardsGranted()),
                        Updates.set("last_fencing_token", lease.fencingToken()),
                        Updates.inc("version", 1L),
                        Updates.set("updated_at", now)
                ),
                new UpdateOptions().upsert(false)
        );
        if (res.getMatchedCount() == 0L) {
            try {
                guildsCollection.insertOne(new Document("_id", s.guildId())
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
                        .append("version", 1L)
                        .append("last_fencing_token", lease.fencingToken())
                        .append("updated_at", now));
            } catch (MongoWriteException ex) {
                if (ex.getError().getCode() == 11000) {
                    return false;
                }
                throw ex;
            }
        }
        record.setLastFencingToken(lease.fencingToken());
        record.markSaved(s.version(), s.adminOverwrite());
        return true;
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
                        .append("version", Math.max(1L, s.remoteVersion() + 1L))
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
                ops.add(Updates.inc("version", 1L));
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
                ops.add(Updates.setOnInsert("version", 0L));
            }
            ops.add(Updates.set("updated_at", now));
            writes.add(new UpdateOneModel<>(Filters.eq("_id", uuidStr), Updates.combine(ops), updateUpsert));
        }

        if (!writes.isEmpty()) {
            playersCollection.bulkWrite(writes);
            for (int i = 0; i < dirty.size(); i++) {
                PlayerRecord.Snapshot snap = snapshots.get(i);
                for (QueuedReward qr : snap.queuedRewards()) {
                    if (snap.pendingEnqueueIds().contains(qr.claimId())) {
                        enqueueDelivery(RewardDelivery.fromQueuedReward(snap.uuid(), snap.name(), qr));
                    }
                }
                dirty.get(i).markSaved(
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
                    .append("version", Math.max(1L, s.remoteVersion() + 1L))
                    .append("last_fencing_token", s.lastFencingToken())
                    .append("updated_at", now);

            guildWrites.add(new ReplaceOneModel<>(Filters.eq("_id", s.guildId()), gDoc, upsert));
        }
        if (!guildWrites.isEmpty()) {
            guildsCollection.bulkWrite(guildWrites);
            for (int i = 0; i < dirtyGuilds.size(); i++) {
                dirtyGuilds.get(i).markSaved(guildSnapshots.get(i).version(), guildSnapshots.get(i).adminOverwrite());
            }
        }
    }

    @Override
    public boolean tryClaimLock(String lockKey, String ownerServer) {
        long now = System.currentTimeMillis();
        try {
            locksCollection.insertOne(new Document("_id", lockKey)
                    .append("owner_server", ownerServer)
                    .append("ownership_token", UUID.randomUUID().toString())
                    .append("fencing_token", 1L)
                    .append("acquired_at", now)
                    .append("heartbeat_at", now)
                    .append("expires_at", 0L)
                    .append("status", "COMPLETED")
                    .append("completed_at", now));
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
        return tryAcquireLeaseResult(leaseKey, ownerServer, ttlMillis).acquired();
    }

    @Override
    public LeaseResult tryAcquireLeaseResult(String leaseKey, String ownerServer, long ttlMillis) {
        if (leaseKey == null || leaseKey.isBlank() || ownerServer == null || ownerServer.isBlank()) {
            return LeaseResult.failed(leaseKey);
        }
        long now = System.currentTimeMillis();
        long exp = now + Math.max(1000L, ttlMillis);
        String token = UUID.randomUUID().toString();

        Document updated = locksCollection.findOneAndUpdate(
                Filters.and(
                        Filters.eq("_id", leaseKey),
                        Filters.ne("status", "COMPLETED"),
                        Filters.or(
                                Filters.in("status", "RELEASED", "EXPIRED"),
                                Filters.lt("expires_at", now)
                        )
                ),
                Updates.combine(
                        Updates.set("owner_server", ownerServer),
                        Updates.set("ownership_token", token),
                        Updates.inc("fencing_token", 1L),
                        Updates.set("acquired_at", now),
                        Updates.set("heartbeat_at", now),
                        Updates.set("expires_at", exp),
                        Updates.set("status", "ACTIVE"),
                        Updates.set("completed_at", 0L)
                ),
                new FindOneAndUpdateOptions().returnDocument(ReturnDocument.AFTER)
        );
        if (updated != null) {
            long fence = updated.getLong("fencing_token") == null ? 1L : updated.getLong("fencing_token");
            return new LeaseResult(true, leaseKey, ownerServer, token, fence, now, now, exp, "ACTIVE");
        }

        try {
            locksCollection.insertOne(new Document("_id", leaseKey)
                    .append("owner_server", ownerServer)
                    .append("ownership_token", token)
                    .append("fencing_token", 1L)
                    .append("acquired_at", now)
                    .append("heartbeat_at", now)
                    .append("expires_at", exp)
                    .append("status", "ACTIVE")
                    .append("completed_at", 0L));
            return new LeaseResult(true, leaseKey, ownerServer, token, 1L, now, now, exp, "ACTIVE");
        } catch (MongoWriteException exception) {
            if (exception.getError().getCode() == 11000) {
                return LeaseResult.failed(leaseKey);
            }
            throw exception;
        }
    }

    @Override
    public boolean renewLease(LeaseResult lease, long ttlMillis) {
        if (lease == null || !lease.acquired()) {
            return false;
        }
        long now = System.currentTimeMillis();
        long newExp = now + Math.max(1000L, ttlMillis);
        UpdateResult res = locksCollection.updateOne(
                Filters.and(
                        Filters.eq("_id", lease.lockKey()),
                        Filters.eq("owner_server", lease.ownerServer()),
                        Filters.eq("ownership_token", lease.ownershipToken()),
                        Filters.eq("status", "ACTIVE"),
                        Filters.gte("expires_at", now)
                ),
                Updates.combine(
                        Updates.set("heartbeat_at", now),
                        Updates.set("expires_at", newExp)
                )
        );
        return res.getModifiedCount() == 1L;
    }

    @Override
    public boolean validateLease(LeaseResult lease) {
        if (lease == null || !lease.acquired()) {
            return false;
        }
        long now = System.currentTimeMillis();
        return locksCollection.find(Filters.and(
                Filters.eq("_id", lease.lockKey()),
                Filters.eq("owner_server", lease.ownerServer()),
                Filters.eq("ownership_token", lease.ownershipToken()),
                Filters.eq("status", "ACTIVE"),
                Filters.gte("expires_at", now)
        )).first() != null;
    }

    @Override
    public boolean releaseLease(LeaseResult lease) {
        if (lease == null || !lease.acquired()) {
            return false;
        }
        UpdateResult res = locksCollection.updateOne(
                Filters.and(
                        Filters.eq("_id", lease.lockKey()),
                        Filters.eq("owner_server", lease.ownerServer()),
                        Filters.eq("ownership_token", lease.ownershipToken()),
                        Filters.eq("status", "ACTIVE")
                ),
                Updates.combine(Updates.set("status", "RELEASED"), Updates.set("expires_at", 0L))
        );
        return res.getModifiedCount() == 1L;
    }

    @Override
    public boolean completeLease(LeaseResult lease) {
        if (lease == null || !lease.acquired()) {
            return false;
        }
        long now = System.currentTimeMillis();
        UpdateResult res = locksCollection.updateOne(
                Filters.and(
                        Filters.eq("_id", lease.lockKey()),
                        Filters.eq("owner_server", lease.ownerServer()),
                        Filters.eq("ownership_token", lease.ownershipToken()),
                        Filters.eq("status", "ACTIVE")
                ),
                Updates.combine(
                        Updates.set("status", "COMPLETED"),
                        Updates.set("completed_at", now),
                        Updates.set("expires_at", 0L)
                )
        );
        return res.getModifiedCount() == 1L;
    }

    @Override
    public void releaseLease(String leaseKey, String ownerServer) {
        locksCollection.updateOne(
                Filters.and(Filters.eq("_id", leaseKey), Filters.eq("owner_server", ownerServer), Filters.eq("status", "ACTIVE")),
                Updates.combine(Updates.set("status", "RELEASED"), Updates.set("expires_at", 0L))
        );
    }

    @Override
    public void deleteClaimLock(String lockKey) {
        locksCollection.deleteOne(Filters.eq("_id", lockKey));
    }

    @Override
    public long cleanupClaimLocks(long completedBeforeMillis, long expiredBeforeMillis) {
        DeleteResult res = locksCollection.deleteMany(Filters.or(
                Filters.and(
                        Filters.eq("status", "COMPLETED"),
                        Filters.gt("completed_at", 0L),
                        Filters.lt("completed_at", completedBeforeMillis)
                ),
                Filters.and(
                        Filters.in("status", "RELEASED", "EXPIRED"),
                        Filters.lt("acquired_at", expiredBeforeMillis)
                ),
                Filters.and(
                        Filters.eq("status", "ACTIVE"),
                        Filters.gt("expires_at", 0L),
                        Filters.lt("expires_at", expiredBeforeMillis)
                )
        ));
        return res.getDeletedCount();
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
    public QueueResult enqueueQueuedReward(UUID uuid, String playerName, QueuedReward reward) {
        if (uuid == null || reward == null) {
            return QueueResult.storageError("", "Missing uuid or reward");
        }
        return enqueueDelivery(RewardDelivery.fromQueuedReward(uuid, playerName, reward));
    }

    @Override
    public QueueResult enqueueDelivery(RewardDelivery d) {
        if (d == null || d.deliveryId().isBlank() || d.playerUuid() == null) {
            return QueueResult.storageError("", "Invalid delivery payload");
        }
        try {
            deliveriesCollection.insertOne(deliveryToDoc(d));
            return QueueResult.success(d.deliveryId());
        } catch (MongoWriteException exception) {
            if (exception.getError().getCode() == 11000) {
                return QueueResult.alreadyExists(d.deliveryId(), loadDelivery(d.deliveryId()).orElse(null));
            }
            return QueueResult.storageError(d.deliveryId(), exception.getClass().getSimpleName());
        } catch (RuntimeException exception) {
            return QueueResult.storageError(d.deliveryId(), exception.getClass().getSimpleName());
        }
    }

    @Override
    public Optional<RewardDelivery> loadDelivery(String deliveryId) {
        if (deliveryId == null || deliveryId.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(deliveryFromDoc(deliveriesCollection.find(Filters.eq("_id", deliveryId)).first()));
    }

    @Override
    public List<RewardDelivery> findDeliveriesForPlayer(UUID playerUuid, Set<DeliveryStatus> statuses) {
        if (playerUuid == null) {
            return List.of();
        }
        List<RewardDelivery> out = new ArrayList<>();
        for (Document doc : deliveriesCollection.find(Filters.eq("player_uuid", playerUuid.toString()))
                .sort(Sorts.ascending("created_at"))) {
            RewardDelivery d = deliveryFromDoc(doc);
            if (d != null && (statuses == null || statuses.isEmpty() || statuses.contains(d.status()))) {
                out.add(d);
            }
        }
        return out;
    }

    @Override
    public List<RewardDelivery> findRecoverableDeliveries(long nowMillis, int limit) {
        Bson filter = Filters.or(
                Filters.eq("status", "PENDING"),
                Filters.and(Filters.in("status", "PARTIALLY_DELIVERED", "RETRY_PENDING"), Filters.lte("next_retry_at", nowMillis)),
                Filters.and(Filters.eq("status", "PROCESSING"), Filters.lt("lease_expires_at", nowMillis))
        );
        List<RewardDelivery> out = new ArrayList<>();
        for (Document doc : deliveriesCollection.find(filter).sort(Sorts.ascending("created_at")).limit(Math.max(1, limit))) {
            RewardDelivery d = deliveryFromDoc(doc);
            if (d != null) {
                out.add(d);
            }
        }
        return out;
    }

    @Override
    public Optional<RewardDelivery> tryClaimDelivery(String deliveryId, String serverId, long leaseDurationMillis) {
        long now = System.currentTimeMillis();
        long expiresAt = now + Math.max(5_000L, leaseDurationMillis);
        Bson filter = Filters.and(
                Filters.eq("_id", deliveryId),
                Filters.or(
                        Filters.eq("status", "PENDING"),
                        Filters.and(Filters.in("status", "PARTIALLY_DELIVERED", "RETRY_PENDING"), Filters.lte("next_retry_at", now)),
                        Filters.and(Filters.eq("status", "PROCESSING"), Filters.lt("lease_expires_at", now))
                )
        );
        Document claimed = deliveriesCollection.findOneAndUpdate(
                filter,
                Updates.combine(
                        Updates.set("status", DeliveryStatus.PROCESSING.name()),
                        Updates.set("processing_server", serverId),
                        Updates.set("lease_expires_at", expiresAt),
                        Updates.inc("fencing_token", 1L),
                        Updates.set("updated_at", now)
                ),
                new FindOneAndUpdateOptions().returnDocument(ReturnDocument.AFTER)
        );
        return Optional.ofNullable(deliveryFromDoc(claimed));
    }

    @Override
    public boolean updateDeliveryAction(String deliveryId, long expectedFencingToken, DeliveryAction action) {
        long now = System.currentTimeMillis();
        UpdateResult res = deliveriesCollection.updateOne(
                Filters.and(
                        Filters.eq("_id", deliveryId),
                        Filters.eq("status", DeliveryStatus.PROCESSING.name()),
                        Filters.eq("fencing_token", expectedFencingToken),
                        Filters.elemMatch("actions", Filters.and(
                                Filters.eq("action_id", action.actionId()),
                                Filters.ne("status", ActionStatus.COMPLETED.name())
                        ))
                ),
                Updates.combine(
                        Updates.set("actions.$.status", action.status().name()),
                        Updates.set("actions.$.attempt_count", action.attemptCount()),
                        Updates.set("actions.$.last_attempt_at", action.lastAttemptAt()),
                        Updates.set("actions.$.completed_at", action.completedAt()),
                        Updates.set("actions.$.last_error", action.lastError()),
                        Updates.set("updated_at", now)
                )
        );
        if (res.getModifiedCount() == 1L && action.status() == ActionStatus.COMPLETED) {
            tryRecordIdempotencyKey(action.idempotencyKey(), "ACTION");
        }
        return res.getModifiedCount() == 1L;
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
        long now = System.currentTimeMillis();
        UpdateResult res = deliveriesCollection.updateOne(
                Filters.and(
                        Filters.eq("_id", deliveryId),
                        Filters.eq("status", expectedCurrent.name()),
                        Filters.eq("fencing_token", expectedFencingToken)
                ),
                Updates.combine(
                        Updates.set("status", nextStatus.name()),
                        Updates.set("attempt_count", attemptCount),
                        Updates.set("next_retry_at", nextRetryAt),
                        Updates.set("processing_server", processingServer == null ? "" : processingServer),
                        Updates.set("lease_expires_at", leaseExpiresAt),
                        Updates.set("last_error", lastError == null ? "" : lastError),
                        Updates.set("completed_at", completedAt),
                        Updates.set("updated_at", now)
                )
        );
        return res.getModifiedCount() == 1L;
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
                deliveryId,
                expectedFencingToken,
                DeliveryStatus.PROCESSING,
                nextStatus,
                attemptCount,
                nextRetryAt,
                "",
                0L,
                lastError,
                nextStatus == DeliveryStatus.COMPLETED ? System.currentTimeMillis() : 0L
        );
    }

    @Override
    public boolean adminRecoverDelivery(String deliveryId, String operator) {
        Optional<RewardDelivery> opt = loadDelivery(deliveryId);
        if (opt.isEmpty() || opt.get().status() == DeliveryStatus.COMPLETED
                || !opt.get().status().canTransitionTo(DeliveryStatus.RETRY_PENDING, true)) {
            return false;
        }
        long now = System.currentTimeMillis();
        String auditNote = "Manual recovery queued by " + (operator == null ? "CONSOLE" : operator);
        List<Document> updatedActions = new ArrayList<>();
        for (DeliveryAction a : opt.get().actions()) {
            DeliveryAction next = a.status() == ActionStatus.FAILED
                    ? a.withOutcome(ActionStatus.RETRY_PENDING, a.attemptCount(), a.lastAttemptAt(), 0L, auditNote)
                    : a;
            updatedActions.add(actionToDoc(next));
        }
        UpdateResult res = deliveriesCollection.updateOne(
                Filters.and(Filters.eq("_id", deliveryId), Filters.ne("status", DeliveryStatus.COMPLETED.name())),
                Updates.combine(
                        Updates.set("status", DeliveryStatus.RETRY_PENDING.name()),
                        Updates.set("attempt_count", 0),
                        Updates.set("next_retry_at", now),
                        Updates.set("processing_server", ""),
                        Updates.set("lease_expires_at", 0L),
                        Updates.inc("fencing_token", 1L),
                        Updates.set("last_error", auditNote),
                        Updates.set("updated_at", now),
                        Updates.set("actions", updatedActions)
                )
        );
        return res.getModifiedCount() == 1L;
    }

    @Override
    public boolean adminCancelDelivery(String deliveryId, String operator, String reason) {
        Optional<RewardDelivery> opt = loadDelivery(deliveryId);
        if (opt.isEmpty() || opt.get().status().isTerminal()) {
            return false;
        }
        long now = System.currentTimeMillis();
        String auditNote = "CANCELLED by " + (operator == null ? "CONSOLE" : operator)
                + (reason == null || reason.isBlank() ? "" : ": " + reason);
        List<Document> updatedActions = new ArrayList<>();
        for (DeliveryAction a : opt.get().actions()) {
            DeliveryAction next = a.status() != ActionStatus.COMPLETED
                    ? a.withOutcome(ActionStatus.FAILED, a.attemptCount(), a.lastAttemptAt(), 0L, auditNote)
                    : a;
            updatedActions.add(actionToDoc(next));
        }
        UpdateResult res = deliveriesCollection.updateOne(
                Filters.and(
                        Filters.eq("_id", deliveryId),
                        Filters.nin("status", DeliveryStatus.COMPLETED.name(), DeliveryStatus.FAILED.name())
                ),
                Updates.combine(
                        Updates.set("status", DeliveryStatus.FAILED.name()),
                        Updates.set("processing_server", ""),
                        Updates.set("lease_expires_at", 0L),
                        Updates.inc("fencing_token", 1L),
                        Updates.set("last_error", auditNote),
                        Updates.set("updated_at", now),
                        Updates.set("actions", updatedActions)
                )
        );
        return res.getModifiedCount() == 1L;
    }

    @Override
    public Map<DeliveryStatus, Long> countDeliveriesByStatus() {
        Map<DeliveryStatus, Long> counts = new EnumMap<>(DeliveryStatus.class);
        for (DeliveryStatus s : DeliveryStatus.values()) {
            counts.put(s, deliveriesCollection.countDocuments(Filters.eq("status", s.name())));
        }
        return counts;
    }

    @Override
    public boolean hasIdempotencyKey(String key) {
        if (key == null || key.isBlank()) {
            return false;
        }
        return idempotencyCollection.find(Filters.eq("_id", key)).first() != null;
    }

    @Override
    public boolean tryRecordIdempotencyKey(String key, String category) {
        if (key == null || key.isBlank()) {
            return false;
        }
        try {
            idempotencyCollection.insertOne(new Document("_id", key)
                    .append("category", category == null ? "GENERAL" : category)
                    .append("created_at", System.currentTimeMillis()));
            return true;
        } catch (MongoWriteException exception) {
            if (exception.getError().getCode() == 11000) {
                return false;
            }
            throw exception;
        }
    }

    @Override
    public QueueResult createGuildDistribution(GuildDistribution dist) {
        if (dist == null || dist.distributionId().isBlank()) {
            return QueueResult.storageError("", "Invalid guild distribution");
        }
        try {
            guildDistCollection.insertOne(guildDistToDoc(dist));
            return QueueResult.success(dist.distributionId());
        } catch (MongoWriteException exception) {
            if (exception.getError().getCode() == 11000) {
                return QueueResult.alreadyExists(dist.distributionId(), null);
            }
            return QueueResult.storageError(dist.distributionId(), exception.getClass().getSimpleName());
        } catch (RuntimeException exception) {
            return QueueResult.storageError(dist.distributionId(), exception.getClass().getSimpleName());
        }
    }

    @Override
    public Optional<GuildDistribution> loadGuildDistribution(String distributionId) {
        if (distributionId == null || distributionId.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(guildDistFromDoc(guildDistCollection.find(Filters.eq("_id", distributionId)).first()));
    }

    @Override
    public List<GuildDistribution> findGuildDistributions(long guildId, Set<DistributionStatus> statuses) {
        List<GuildDistribution> out = new ArrayList<>();
        for (Document doc : guildDistCollection.find(Filters.eq("guild_id", guildId)).sort(Sorts.descending("created_at"))) {
            GuildDistribution d = guildDistFromDoc(doc);
            if (d != null && (statuses == null || statuses.isEmpty() || statuses.contains(d.status()))) {
                out.add(d);
            }
        }
        return out;
    }

    @Override
    public List<GuildDistribution> findIncompleteGuildDistributions(int limit) {
        List<GuildDistribution> out = new ArrayList<>();
        for (Document doc : guildDistCollection.find(Filters.in("status", "PENDING", "PROCESSING", "PARTIALLY_FAILED", "RETRY_PENDING"))
                .sort(Sorts.ascending("created_at")).limit(Math.max(1, limit))) {
            GuildDistribution d = guildDistFromDoc(doc);
            if (d != null) {
                out.add(d);
            }
        }
        return out;
    }

    @Override
    public boolean updateGuildRecipient(GuildRecipientDelivery r) {
        UpdateResult res = guildDistCollection.updateOne(
                Filters.and(
                        Filters.eq("_id", r.distributionId()),
                        Filters.elemMatch("recipients", Filters.and(
                                Filters.eq("recipient_id", r.recipientId()),
                                Filters.nin("status", "COMPLETED", "SKIPPED")
                        ))
                ),
                Updates.combine(
                        Updates.set("recipients.$.status", r.status().name()),
                        Updates.set("recipients.$.delivery_id", r.deliveryId()),
                        Updates.set("recipients.$.attempt_count", r.attemptCount()),
                        Updates.set("recipients.$.last_error", r.lastError()),
                        Updates.set("recipients.$.updated_at", r.updatedAt()),
                        Updates.set("recipients.$.completed_at", r.completedAt()),
                        Updates.set("updated_at", System.currentTimeMillis())
                )
        );
        return res.getModifiedCount() == 1L;
    }

    @Override
    public boolean updateGuildGlobalAction(GuildGlobalAction a) {
        UpdateResult res = guildDistCollection.updateOne(
                Filters.and(
                        Filters.eq("_id", a.distributionId()),
                        Filters.elemMatch("global_actions", Filters.and(
                                Filters.eq("action_id", a.actionId()),
                                Filters.ne("status", "COMPLETED")
                        ))
                ),
                Updates.combine(
                        Updates.set("global_actions.$.status", a.status().name()),
                        Updates.set("global_actions.$.attempt_count", a.attemptCount()),
                        Updates.set("global_actions.$.last_attempt_at", a.lastAttemptAt()),
                        Updates.set("global_actions.$.completed_at", a.completedAt()),
                        Updates.set("global_actions.$.last_error", a.lastError()),
                        Updates.set("updated_at", System.currentTimeMillis())
                )
        );
        return res.getModifiedCount() == 1L;
    }

    @Override
    public boolean finalizeGuildDistribution(GuildDistribution dist, GuildRecord guildRecord, boolean incrementRewardsGranted) {
        if (dist == null) {
            return false;
        }
        Optional<GuildDistribution> loadedOpt = loadGuildDistribution(dist.distributionId());
        if (loadedOpt.isEmpty()) {
            return false;
        }
        GuildDistribution persisted = loadedOpt.get();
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
        long now = System.currentTimeMillis();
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

        guildDistCollection.updateOne(
                Filters.eq("_id", dist.distributionId()),
                Updates.combine(
                        Updates.set("status", computed.name()),
                        Updates.set("total_recipients", total),
                        Updates.set("successful_recipients", succ),
                        Updates.set("failed_recipients", fail),
                        Updates.set("pending_recipients", pend),
                        Updates.set("global_command_status", globalStatus.name()),
                        Updates.set("broadcast_sent", dist.broadcastSent()),
                        Updates.set("webhook_sent", dist.webhookSent()),
                        Updates.set("last_error", dist.lastError()),
                        Updates.set("updated_at", now),
                        Updates.set("completed_at", completedAt)
                )
        );
        if (incrementRewardsGranted && computed == DistributionStatus.COMPLETED) {
            UpdateResult acctRes = guildDistCollection.updateOne(
                    Filters.and(Filters.eq("_id", dist.distributionId()), Filters.eq("rewards_granted_accounted", false)),
                    Updates.set("rewards_granted_accounted", true)
            );
            if (acctRes.getModifiedCount() == 1L) {
                guildsCollection.updateOne(
                        Filters.eq("_id", dist.guildId()),
                        Updates.combine(Updates.inc("total_rewards_granted", 1), Updates.set("updated_at", now))
                );
                if (guildRecord != null) {
                    guildRecord.incrementRewardsGranted();
                }
            }
        }
        return true;
    }

    private static Document deliveryToDoc(RewardDelivery d) {
        return new Document("_id", d.deliveryId())
                .append("player_uuid", d.playerUuid().toString())
                .append("player_name", d.playerName())
                .append("kind", d.kind())
                .append("milestone", d.milestone())
                .append("reward_id", d.rewardId())
                .append("reward_name", d.rewardName())
                .append("require_online", d.requireOnline())
                .append("count_as_key", d.countAsSeasonalKey())
                .append("message", d.message())
                .append("broadcast", d.broadcast())
                .append("created_at", d.createdAt())
                .append("updated_at", d.updatedAt())
                .append("attempt_count", d.attemptCount())
                .append("next_retry_at", d.nextRetryAt())
                .append("status", d.status().name())
                .append("processing_server", d.processingServer())
                .append("lease_expires_at", d.leaseExpiresAt())
                .append("fencing_token", d.fencingToken())
                .append("last_error", d.lastError())
                .append("completed_at", d.completedAt())
                .append("actions", d.actions().stream().map(MongoDailyRewardsStorage::actionToDoc).toList());
    }

    private static Document actionToDoc(DeliveryAction a) {
        return new Document("action_id", a.actionId())
                .append("action_index", a.actionIndex())
                .append("command_def", a.commandOrDefinition())
                .append("action_type", a.actionType().name())
                .append("idempotency_key", a.idempotencyKey())
                .append("status", a.status().name())
                .append("attempt_count", a.attemptCount())
                .append("last_attempt_at", a.lastAttemptAt())
                .append("completed_at", a.completedAt())
                .append("last_error", a.lastError());
    }

    private static RewardDelivery deliveryFromDoc(Document doc) {
        if (doc == null) {
            return null;
        }
        UUID uuid;
        try {
            uuid = UUID.fromString(doc.getString("player_uuid"));
        } catch (IllegalArgumentException ignored) {
            return null;
        }
        String delId = doc.getString("_id");
        List<DeliveryAction> actions = new ArrayList<>();
        List<Document> actionDocs = doc.getList("actions", Document.class);
        if (actionDocs != null) {
            for (Document ad : actionDocs) {
                DeliveryAction.ActionType aType;
                try {
                    aType = DeliveryAction.ActionType.valueOf(ad.getString("action_type"));
                } catch (RuntimeException ignored) {
                    aType = DeliveryAction.ActionType.classify(ad.getString("command_def"));
                }
                actions.add(new DeliveryAction(
                        ad.getString("action_id"),
                        delId,
                        ad.getInteger("action_index", 0),
                        ad.getString("command_def"),
                        aType,
                        ad.getString("idempotency_key"),
                        ActionStatus.fromString(ad.getString("status"), ActionStatus.PENDING),
                        ad.getInteger("attempt_count", 0),
                        longVal(ad, "last_attempt_at"),
                        longVal(ad, "completed_at"),
                        ad.getString("last_error")
                ));
            }
        }
        return new RewardDelivery(
                delId,
                uuid,
                doc.getString("player_name"),
                doc.getString("kind"),
                doc.getInteger("milestone", 0),
                doc.getString("reward_id"),
                doc.getString("reward_name"),
                Boolean.TRUE.equals(doc.getBoolean("require_online")),
                Boolean.TRUE.equals(doc.getBoolean("count_as_key")),
                doc.getString("message"),
                doc.getString("broadcast"),
                longVal(doc, "created_at"),
                longVal(doc, "updated_at"),
                doc.getInteger("attempt_count", 0),
                longVal(doc, "next_retry_at"),
                DeliveryStatus.fromString(doc.getString("status"), DeliveryStatus.PENDING),
                doc.getString("processing_server"),
                longVal(doc, "lease_expires_at"),
                longVal(doc, "fencing_token"),
                doc.getString("last_error"),
                longVal(doc, "completed_at"),
                actions
        );
    }

    private static Document guildDistToDoc(GuildDistribution d) {
        return new Document("_id", d.distributionId())
                .append("guild_id", d.guildId())
                .append("guild_name", d.guildName())
                .append("reward_id", d.rewardId())
                .append("reward_name", d.rewardName())
                .append("reward_date", dateString(d.rewardDate()))
                .append("milestone", d.milestone())
                .append("guild_streak", d.guildStreak())
                .append("guild_size", d.guildSize())
                .append("qualified_members", d.qualifiedMembersCount())
                .append("goal_count", d.goalCount())
                .append("leader_name", d.leaderName())
                .append("broadcast", d.broadcast())
                .append("webhook_event_key", d.webhookEventKey())
                .append("created_at", d.createdAt())
                .append("updated_at", d.updatedAt())
                .append("status", d.status().name())
                .append("total_recipients", d.totalRecipients())
                .append("successful_recipients", d.successfulRecipients())
                .append("failed_recipients", d.failedRecipients())
                .append("pending_recipients", d.pendingRecipients())
                .append("global_command_status", d.globalCommandStatus().name())
                .append("rewards_granted_accounted", d.rewardsGrantedAccounted())
                .append("broadcast_sent", d.broadcastSent())
                .append("webhook_sent", d.webhookSent())
                .append("last_error", d.lastError())
                .append("completed_at", d.completedAt())
                .append("recipients", d.recipients().stream().map(r -> new Document("recipient_id", r.recipientId())
                        .append("player_uuid", r.playerUuid().toString())
                        .append("player_name", r.playerName())
                        .append("role_name", r.roleName())
                        .append("status", r.status().name())
                        .append("delivery_id", r.deliveryId())
                        .append("actions", new ArrayList<>(r.actions()))
                        .append("message", r.message())
                        .append("require_online", r.requireOnline())
                        .append("count_as_key", r.countAsSeasonalKey())
                        .append("bonus_notice", r.bonusNotice())
                        .append("attempt_count", r.attemptCount())
                        .append("last_error", r.lastError())
                        .append("updated_at", r.updatedAt())
                        .append("completed_at", r.completedAt())).toList())
                .append("global_actions", d.globalActions().stream().map(a -> new Document("action_id", a.actionId())
                        .append("action_index", a.actionIndex())
                        .append("command_text", a.command())
                        .append("status", a.status().name())
                        .append("attempt_count", a.attemptCount())
                        .append("last_attempt_at", a.lastAttemptAt())
                        .append("completed_at", a.completedAt())
                        .append("last_error", a.lastError())).toList());
    }

    private static GuildDistribution guildDistFromDoc(Document doc) {
        if (doc == null) {
            return null;
        }
        String distId = doc.getString("_id");
        List<GuildRecipientDelivery> recipients = new ArrayList<>();
        List<Document> rDocs = doc.getList("recipients", Document.class);
        if (rDocs != null) {
            for (Document rd : rDocs) {
                UUID uuid;
                try {
                    uuid = UUID.fromString(rd.getString("player_uuid"));
                } catch (IllegalArgumentException ignored) {
                    continue;
                }
                List<String> acts = rd.getList("actions", String.class);
                recipients.add(new GuildRecipientDelivery(
                        rd.getString("recipient_id"),
                        distId,
                        uuid,
                        rd.getString("player_name"),
                        rd.getString("role_name"),
                        RecipientDeliveryStatus.fromString(rd.getString("status"), RecipientDeliveryStatus.PENDING),
                        rd.getString("delivery_id"),
                        acts == null ? List.of() : acts,
                        rd.getString("message"),
                        Boolean.TRUE.equals(rd.getBoolean("require_online")),
                        Boolean.TRUE.equals(rd.getBoolean("count_as_key")),
                        rd.getString("bonus_notice"),
                        rd.getInteger("attempt_count", 0),
                        rd.getString("last_error"),
                        longVal(rd, "updated_at"),
                        longVal(rd, "completed_at")
                ));
            }
        }
        List<GuildGlobalAction> globals = new ArrayList<>();
        List<Document> gDocs = doc.getList("global_actions", Document.class);
        if (gDocs != null) {
            for (Document gd : gDocs) {
                globals.add(new GuildGlobalAction(
                        gd.getString("action_id"),
                        distId,
                        gd.getInteger("action_index", 0),
                        gd.getString("command_text"),
                        ActionStatus.fromString(gd.getString("status"), ActionStatus.PENDING),
                        gd.getInteger("attempt_count", 0),
                        longVal(gd, "last_attempt_at"),
                        longVal(gd, "completed_at"),
                        gd.getString("last_error")
                ));
            }
        }
        return new GuildDistribution(
                distId,
                longVal(doc, "guild_id"),
                doc.getString("guild_name"),
                doc.getString("reward_id"),
                doc.getString("reward_name"),
                parseDate(doc.getString("reward_date")),
                doc.getInteger("milestone", 0),
                doc.getInteger("guild_streak", 0),
                doc.getInteger("guild_size", 0),
                doc.getInteger("qualified_members", 0),
                doc.getInteger("goal_count", 0),
                doc.getString("leader_name"),
                doc.getString("broadcast"),
                doc.getString("webhook_event_key"),
                longVal(doc, "created_at"),
                longVal(doc, "updated_at"),
                DistributionStatus.fromString(doc.getString("status"), DistributionStatus.PENDING),
                doc.getInteger("total_recipients", 0),
                doc.getInteger("successful_recipients", 0),
                doc.getInteger("failed_recipients", 0),
                doc.getInteger("pending_recipients", 0),
                ActionStatus.fromString(doc.getString("global_command_status"), ActionStatus.COMPLETED),
                Boolean.TRUE.equals(doc.getBoolean("rewards_granted_accounted")),
                Boolean.TRUE.equals(doc.getBoolean("broadcast_sent")),
                Boolean.TRUE.equals(doc.getBoolean("webhook_sent")),
                doc.getString("last_error"),
                longVal(doc, "completed_at"),
                recipients,
                globals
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

    private static long longVal(Document doc, String key) {
        Object val = doc.get(key);
        return val instanceof Number num ? num.longValue() : 0L;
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
