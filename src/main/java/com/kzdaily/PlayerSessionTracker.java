
package com.kzdaily;

import org.bukkit.ChatColor;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.UUID;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;

public final class PlayerSessionTracker {

    private static final long AFK_TIMEOUT_SECONDS = 5 * 60L;

    private final JavaPlugin plugin;
    private final DailyDataStore dataStore;
    private final ZoneId zone;

    private final ConcurrentMap<UUID, Session> sessions =
            new ConcurrentHashMap<>();

    private static final class Session {
        private final Player player;
        private final PlayerDailyData playerData;
        private long lastAccountedSecond;
        private long lastActivitySecond;
        private long totalActiveSeconds;
        private ScheduledTask task;

        private Session(
                Player player,
                PlayerDailyData playerData,
                long now
        ) {
            this.player = player;
            this.playerData = playerData;
            this.lastAccountedSecond = now;
            this.lastActivitySecond = now;
        }
    }

    public PlayerSessionTracker(
            JavaPlugin plugin,
            DailyDataStore dataStore
    ) {
        this.plugin = plugin;
        this.dataStore = dataStore;

        String configuredZone = plugin.getConfig().getString(
                "timezone", "system"
        );

        if (configuredZone == null
                || configuredZone.equalsIgnoreCase("system")) {
            this.zone = ZoneId.systemDefault();
        } else {
            ZoneId resolved;

            try {
                resolved = ZoneId.of(configuredZone);
            } catch (RuntimeException exception) {
                plugin.getLogger().warning(
                        "Invalid timezone '" + configuredZone
                                + "'. Using the system timezone."
                );
                resolved = ZoneId.systemDefault();
            }

            this.zone = resolved;
        }
    }

    public void startSession(Player player) {
        UUID uuid = player.getUniqueId();
        long now = currentSecond();

        PlayerDailyData playerData =
                dataStore.getOrCreate(uuid, player.getName());

        Session newSession = new Session(player, playerData, now);
        Session oldSession = sessions.put(uuid, newSession);

        if (oldSession != null && oldSession.task != null) {
            oldSession.task.cancel();
        }

        /*
         * Schedule on the player's entity scheduler.
         * This is important for Folia-derived servers such as Canvas.
         */

        newSession.task = player.getScheduler().runAtFixedRate(
                plugin,
                task -> tick(uuid, newSession),
                () -> endSession(uuid, newSession),
                20L,
                20L
        );
    }

    public void markActivity(UUID uuid) {
        Session session = sessions.get(uuid);

        if (session == null) {
            return;
        }

        synchronized (session) {
            if (sessions.get(uuid) != session) {
                return;
            }

            long now = currentSecond();

            // Account using the OLD activity time first.
            // This prevents an AFK interval from being credited
            // when the player becomes active again.
            accountUntil(session, now);

            session.lastActivitySecond = now;
        }
    }

    private void tick(UUID uuid, Session session) {
        synchronized (session) {
            if (sessions.get(uuid) != session) {
                return;
            }

            accountUntil(session, currentSecond());

            // Check qualification after accounting eligible seconds.
            checkQualificationNotification(session);
        }
    }

    private void accountUntil(Session session, long now) {
        Map<LocalDate, Long> credited =
                EligibleTimeCalculator.splitEligibleSeconds(
                        session.lastAccountedSecond,
                        now,
                        session.lastActivitySecond,
                        AFK_TIMEOUT_SECONDS,
                        zone
                );

        for (Map.Entry<LocalDate, Long> entry : credited.entrySet()) {
            long seconds = entry.getValue();

            session.playerData.addSeconds(entry.getKey(), seconds);
            session.totalActiveSeconds += seconds;
        }

        // Move past any uncredited AFK interval.
        session.lastAccountedSecond = Math.max(
                session.lastAccountedSecond,
                now
        );
    }

    private void checkQualificationNotification(Session session) {
        if (!session.player.isOnline()) {
            return;
        }

        // Read the configured daily requirement.
        long requiredMinutes = Math.max(
                1L,
                plugin.getConfig().getLong(
                        "required-daily-minutes", 10L
                )
        );

        long requiredSeconds = requiredMinutes * 60L;

        // Get today's date using the configured timezone.
        LocalDate today = Instant.now()
                .atZone(zone)
                .toLocalDate();

        // Check whether the player has reached today's requirement.
        long todaySeconds = session.playerData.getSeconds(today);

        if (todaySeconds < requiredSeconds) {
            return;
        }

        // Check whether the notification has already been sent today.
        if (session.playerData.hasQualificationNotificationSent(today)) {
            return;
        }

        // Check whether notifications are enabled.
        if (!plugin.getConfig().getBoolean(
                "notifications.daily-qualification.enabled", true
        )) {
            return;
        }

        String message = plugin.getConfig().getString(
                "notifications.daily-qualification.message",
                "&a&lDaily Qualification! &7You've completed today's playtime requirement."
        );

        if (message == null || message.isBlank()) {
            return;
        }

        // Mark the notification before sending it to prevent duplicates.
        if (!session.playerData.markQualificationNotificationSent(today)) {
            return;
        }

        // Persist the notification date.
        dataStore.save();

        // Send the message on the player's entity scheduler.
        session.player.sendMessage(
                ChatColor.translateAlternateColorCodes('&', message)
        );
    }

    public void endSession(UUID uuid) {
        Session session = sessions.get(uuid);

        if (session != null) {
            endSession(uuid, session);
        }
    }

    private void endSession(UUID uuid, Session session) {
        synchronized (session) {
            if (!sessions.remove(uuid, session)) {
                return;
            }

            accountUntil(session, currentSecond());

            if (session.task != null) {
                session.task.cancel();
                session.task = null;
            }
        }
    }

    public long getTodaySeconds(UUID uuid) {
        Session session = sessions.get(uuid);

        if (session != null) {
            synchronized (session) {
                if (sessions.get(uuid) == session) {
                    accountUntil(session, currentSecond());
                }
            }
        }

        LocalDate today = Instant.now()
                .atZone(zone)
                .toLocalDate();

        return dataStore.getSeconds(uuid, today);
    }

    public long getSessionSeconds(UUID uuid) {
        Session session = sessions.get(uuid);

        if (session == null) {
            return 0L;
        }

        synchronized (session) {
            if (sessions.get(uuid) != session) {
                return 0L;
            }

            accountUntil(session, currentSecond());
            return session.totalActiveSeconds;
        }
    }

    public boolean isAfk(UUID uuid) {
        Session session = sessions.get(uuid);

        if (session == null) {
            return false;
        }

        synchronized (session) {
            return currentSecond()
                    >= session.lastActivitySecond + AFK_TIMEOUT_SECONDS;
        }
    }

    private long currentSecond() {
        return TimeUnit.MILLISECONDS.toSeconds(
                System.currentTimeMillis()
        );
    }

    public void shutdown() {
        for (UUID uuid : sessions.keySet()) {
            endSession(uuid);
        }
    }

    public long getSeconds(UUID uuid, LocalDate date) {
        if (uuid == null || date == null) {
            return 0L;
        }

        Session session = sessions.get(uuid);

        if (session != null) {
            synchronized (session) {
                if (sessions.get(uuid) == session) {
                    accountUntil(session, currentSecond());
                }
            }
        }

        return dataStore.getSeconds(uuid, date);
    }

    public ZoneId getZoneId() {
        return zone;
    }
}
