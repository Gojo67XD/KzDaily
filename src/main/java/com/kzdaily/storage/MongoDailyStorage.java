package com.kzdaily.storage;

import com.kzdaily.PlayerDailyData;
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
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public final class MongoDailyStorage implements DailyStorageBackend {

    private final JavaPlugin plugin;
    private final String collectionName;
    private MongoClient client;
    private MongoCollection<Document> playersCollection;

    public MongoDailyStorage(JavaPlugin plugin) {
        this.plugin = plugin;
        String prefix = plugin.getConfig().getString(
                "database.mongodb.collection-prefix",
                "kzdaily_"
        );
        if (prefix == null) {
            prefix = "kzdaily_";
        }
        this.collectionName = prefix + "players";
    }

    @Override
    public void init() {
        ClassLoader previousCl = Thread.currentThread().getContextClassLoader();
        Thread.currentThread().setContextClassLoader(plugin.getClass().getClassLoader());
        try {
            String uri = buildUri();
            String databaseName = plugin.getConfig().getString(
                    "database.mongodb.database",
                    "kzplugins"
            );
            client = MongoClients.create(uri);
            MongoDatabase database = client.getDatabase(databaseName);
            playersCollection = database.getCollection(collectionName);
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
    public void loadAll(Map<UUID, PlayerDailyData> players) {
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
            PlayerDailyData playerData = new PlayerDailyData(
                    uuid,
                    name == null ? "Unknown" : name
            );

            Document daysDoc = doc.get("days", Document.class);
            if (daysDoc != null) {
                for (Map.Entry<String, Object> entry : daysDoc.entrySet()) {
                    try {
                        LocalDate date = LocalDate.parse(entry.getKey());
                        if (entry.getValue() instanceof Number num) {
                            long seconds = num.longValue();
                            if (seconds >= 0) {
                                playerData.loadDailySeconds(date, seconds);
                            }
                        }
                    } catch (RuntimeException ignored) {
                    }
                }
            }

            List<String> notifications = doc.getList("qualification_notifications", String.class);
            if (notifications != null) {
                for (String dateText : notifications) {
                    try {
                        playerData.loadQualificationNotification(LocalDate.parse(dateText));
                    } catch (RuntimeException ignored) {
                    }
                }
            }

            players.put(uuid, playerData);
        }
    }

    @Override
    public void save(Collection<PlayerDailyData> players) {
        List<PlayerDailyData> dirtyPlayers = new ArrayList<>();
        List<PlayerDailyData.Snapshot> snapshots = new ArrayList<>();

        for (PlayerDailyData player : players) {
            if (player.isDirty()) {
                dirtyPlayers.add(player);
                snapshots.add(player.snapshot());
            }
        }

        if (snapshots.isEmpty()) {
            return;
        }

        ReplaceOptions upsert = new ReplaceOptions().upsert(true);
        List<WriteModel<Document>> writes = new ArrayList<>(snapshots.size());
        long now = System.currentTimeMillis();

        for (PlayerDailyData.Snapshot snapshot : snapshots) {
            String uuidStr = snapshot.uuid().toString();
            Document daysDoc = new Document();
            for (Map.Entry<LocalDate, Long> entry : snapshot.dailySeconds().entrySet()) {
                daysDoc.put(entry.getKey().toString(), entry.getValue());
            }

            List<String> notifications = new ArrayList<>();
            for (LocalDate date : snapshot.qualificationNotifications()) {
                notifications.add(date.toString());
            }

            Document doc = new Document("_id", uuidStr)
                    .append("name", snapshot.lastKnownName() == null ? "Unknown" : snapshot.lastKnownName())
                    .append("days", daysDoc)
                    .append("qualification_notifications", notifications)
                    .append("updated_at", now);

            writes.add(new ReplaceOneModel<>(Filters.eq("_id", uuidStr), doc, upsert));
        }

        playersCollection.bulkWrite(writes);

        for (int i = 0; i < dirtyPlayers.size(); i++) {
            dirtyPlayers.get(i).markSaved(snapshots.get(i).version());
        }
    }

    @Override
    public void close() {
        if (client != null) {
            client.close();
            client = null;
        }
    }
}
