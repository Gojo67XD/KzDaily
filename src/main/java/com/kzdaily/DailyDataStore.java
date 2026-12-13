
package com.kzdaily;

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;
import java.io.IOException;
import java.time.LocalDate;
import java.util.Map;
import java.util.UUID;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;

public final class DailyDataStore {

    private final KzDailyPlugin plugin;
    private final File dataFile;

    private final Map<UUID, PlayerDailyData> players =
            new ConcurrentHashMap<>();

    public DailyDataStore(KzDailyPlugin plugin) {
        this.plugin = plugin;
        this.dataFile = new File(plugin.getDataFolder(), "data.yml");
    }

    public void load() {
        players.clear();

        if (!dataFile.exists()) {
            plugin.getLogger().info(
                    "No existing player data found. Starting fresh."
            );
            return;
        }

        YamlConfiguration config =
                YamlConfiguration.loadConfiguration(dataFile);

        ConfigurationSection playerSection =
                config.getConfigurationSection("players");

        if (playerSection == null) {
            return;
        }

        for (String uuidText : playerSection.getKeys(false)) {
            try {
                UUID uuid = UUID.fromString(uuidText);

                ConfigurationSection section =
                        playerSection.getConfigurationSection(uuidText);

                if (section == null) {
                    continue;
                }

                String name = section.getString("name", "Unknown");
                PlayerDailyData playerData =
                        new PlayerDailyData(uuid, name);

                // Load daily eligible seconds.
                ConfigurationSection days =
                        section.getConfigurationSection("days");

                if (days != null) {
                    for (String dateText : days.getKeys(false)) {
                        try {
                            LocalDate date = LocalDate.parse(dateText);
                            long seconds = days.getLong(dateText, 0L);

                            if (seconds >= 0) {
                                playerData.loadDailySeconds(date, seconds);
                            }

                        } catch (RuntimeException exception) {
                            plugin.getLogger().warning(
                                    "Skipping invalid date '" + dateText
                                            + "' for player " + uuid
                            );
                        }
                    }
                }

                // Load dates when qualification notifications were sent.
                ConfigurationSection notifications =
                        section.getConfigurationSection(
                                "qualification-notifications"
                        );

                if (notifications != null) {
                    for (String dateText : notifications.getKeys(false)) {
                        try {
                            LocalDate date = LocalDate.parse(dateText);

                            playerData.loadQualificationNotification(date);

                        } catch (RuntimeException exception) {
                            plugin.getLogger().warning(
                                    "Skipping invalid qualification notification "
                                            + "date '" + dateText
                                            + "' for player " + uuid
                            );
                        }
                    }
                }

                players.put(uuid, playerData);

            } catch (IllegalArgumentException exception) {
                plugin.getLogger().warning(
                        "Skipping invalid player UUID: " + uuidText
                );
            }
        }

        plugin.getLogger().info(
                "Loaded data for " + players.size() + " player(s)."
        );
    }

    public PlayerDailyData getOrCreate(UUID uuid, String playerName) {
        PlayerDailyData playerData = players.computeIfAbsent(
                uuid,
                key -> new PlayerDailyData(key, playerName)
        );

        playerData.setLastKnownName(playerName);
        return playerData;
    }

    public PlayerDailyData get(UUID uuid) {
        return players.get(uuid);
    }

    public long getSeconds(UUID uuid, LocalDate date) {
        PlayerDailyData playerData = players.get(uuid);

        if (playerData == null) {
            return 0L;
        }

        return playerData.getSeconds(date);
    }

    public synchronized void save() {
        YamlConfiguration config = new YamlConfiguration();

        ConfigurationSection playerSection =
                config.createSection("players");

        for (PlayerDailyData playerData : players.values()) {
            String uuidText = playerData.getUuid().toString();

            ConfigurationSection section =
                    playerSection.createSection(uuidText);

            section.set("name", playerData.getLastKnownName());

            // Save daily eligible seconds.
            ConfigurationSection days =
                    section.createSection("days");

            for (Map.Entry<LocalDate, Long> entry :
                    playerData.getDailySecondsSnapshot().entrySet()) {

                days.set(entry.getKey().toString(), entry.getValue());
            }

            // Save qualification notification dates.
            ConfigurationSection notifications =
                    section.createSection(
                            "qualification-notifications"
                    );

            for (LocalDate date :
                    playerData.getQualificationNotificationsSnapshot()) {

                notifications.set(date.toString(), true);
            }
        }

        try {
            File parent = dataFile.getParentFile();

            if (parent != null && !parent.exists()
                    && !parent.mkdirs() && !parent.isDirectory()) {
                throw new IOException(
                        "Could not create plugin data directory."
                );
            }

            config.save(dataFile);

        } catch (IOException exception) {
            plugin.getLogger().log(
                    Level.SEVERE,
                    "Could not save daily player data.",
                    exception
            );
        }
    }

    public Set<UUID> getTrackedPlayerIds() {
        return Set.copyOf(players.keySet());
    }

    public String getLastKnownName(UUID uuid) {
        PlayerDailyData playerData = players.get(uuid);

        if (playerData == null) {
            return null;
        }

        return playerData.getLastKnownName();
    }

    public Set<LocalDate> getTrackedDates(UUID uuid) {
        PlayerDailyData playerData = players.get(uuid);

        if (playerData == null) {
            return Set.of();
        }

        return Set.copyOf(
                playerData.getDailySecondsSnapshot().keySet()
        );
    }
}
