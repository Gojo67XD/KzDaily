package com.kzdaily.storage;

import com.kzdaily.PlayerDailyData;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;
import java.util.Collection;
import java.util.Map;
import java.util.UUID;

public final class YamlDailyStorage implements DailyStorageBackend {

    private final JavaPlugin plugin;
    private final File dataFile;

    public YamlDailyStorage(JavaPlugin plugin, File dataFile) {
        this.plugin = plugin;
        this.dataFile = dataFile;
    }

    @Override
    public void init() {
    }

    public boolean exists() {
        return dataFile.exists();
    }

    @Override
    public void loadAll(Map<UUID, PlayerDailyData> players) {
        if (!dataFile.exists()) {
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
                PlayerDailyData playerData = new PlayerDailyData(uuid, name);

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
    }

    @Override
    public void save(Collection<PlayerDailyData> players) throws IOException {
        YamlConfiguration config = new YamlConfiguration();
        ConfigurationSection playerSection = config.createSection("players");

        for (PlayerDailyData playerData : players) {
            PlayerDailyData.Snapshot snapshot = playerData.snapshot();
            String uuidText = snapshot.uuid().toString();

            ConfigurationSection section =
                    playerSection.createSection(uuidText);

            section.set("name", snapshot.lastKnownName());

            ConfigurationSection days = section.createSection("days");
            for (Map.Entry<LocalDate, Long> entry :
                    snapshot.dailySeconds().entrySet()) {
                days.set(entry.getKey().toString(), entry.getValue());
            }

            ConfigurationSection notifications =
                    section.createSection("qualification-notifications");
            for (LocalDate date : snapshot.qualificationNotifications()) {
                notifications.set(date.toString(), true);
            }
        }

        File parent = dataFile.getParentFile();
        if (parent != null && !parent.exists()
                && !parent.mkdirs() && !parent.isDirectory()) {
            throw new IOException("Could not create plugin data directory.");
        }

        File tempFile = new File(dataFile.getPath() + ".tmp");
        config.save(tempFile);

        try {
            Files.move(
                    tempFile.toPath(),
                    dataFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE
            );
        } catch (AtomicMoveNotSupportedException exception) {
            Files.move(
                    tempFile.toPath(),
                    dataFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING
            );
        }

        for (PlayerDailyData playerData : players) {
            playerData.markSaved(playerData.snapshot().version());
        }
    }

    @Override
    public void close() {
    }
}
