package com.kzdailyrewards.daily;

import com.kzdailyrewards.model.PlayerRecord;
import com.kzdailyrewards.storage.DailyRewardsStore;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.GameMode;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;

public final class PlayerSessionTracker {

    public static final String AFK_BYPASS_PERMISSION = "kzdailyrewards.bypass.afk";

    private final JavaPlugin plugin;
    private final DailyRewardsStore store;
    private volatile ZoneId zone;
    private volatile long afkTimeoutSeconds;
    private volatile long requiredDailySeconds;
    private volatile long tickIntervalTicks = 20L;
    private volatile Set<String> excludedWorlds = Set.of();
    private volatile Set<GameMode> excludedGamemodes = Set.of();
    private volatile boolean notificationEnabled;
    private volatile String notificationMessage;

    private final ConcurrentMap<UUID, Session> sessions = new ConcurrentHashMap<>();

    private static final class Session {
        private final Player player;
        private final PlayerRecord record;
        private long lastAccountedSecond;
        private volatile long lastActivitySecond;
        private volatile boolean excluded;
        private volatile boolean afkBypass;
        private long totalActiveSeconds;
        private long scheduledTicks;
        private ScheduledTask task;

        private Session(
                Player player,
                PlayerRecord record,
                long now,
                boolean excluded,
                boolean afkBypass,
                long scheduledTicks
        ) {
            this.player = player;
            this.record = record;
            this.lastAccountedSecond = now;
            this.lastActivitySecond = now;
            this.excluded = excluded;
            this.afkBypass = afkBypass;
            this.scheduledTicks = scheduledTicks;
        }
    }

    public PlayerSessionTracker(JavaPlugin plugin, DailyRewardsStore store) {
        this.plugin = plugin;
        this.store = store;
        reloadSettings();
    }

    public void reloadSettings() {
        String configuredZone = plugin.getConfig().getString("timezone", "system");
        if (configuredZone == null || configuredZone.equalsIgnoreCase("system")) {
            this.zone = ZoneId.systemDefault();
        } else {
            try {
                this.zone = ZoneId.of(configuredZone);
            } catch (RuntimeException exception) {
                plugin.getLogger().warning(
                        "Invalid timezone '" + configuredZone + "'. Using the system timezone."
                );
                this.zone = ZoneId.systemDefault();
            }
        }

        long configuredSeconds = plugin.getConfig().getLong("required-daily-seconds", 0L);
        if (configuredSeconds > 0L) {
            this.requiredDailySeconds = Math.max(1L, configuredSeconds);
        } else {
            long requiredMinutes = Math.max(1L, plugin.getConfig().getLong("required-daily-minutes", 10L));
            this.requiredDailySeconds = requiredMinutes * 60L;
        }

        this.afkTimeoutSeconds = Math.max(0L, plugin.getConfig().getLong("afk-timeout-seconds", 300L));
        long tickSeconds = Math.max(1L, plugin.getConfig().getLong("tracking.tick-interval-seconds", 1L));
        this.tickIntervalTicks = tickSeconds * 20L;

        Set<String> worlds = new HashSet<>();
        for (String worldName : plugin.getConfig().getStringList("tracking.excluded-worlds")) {
            if (worldName != null && !worldName.isBlank()) {
                worlds.add(worldName.trim());
            }
        }
        this.excludedWorlds = Set.copyOf(worlds);

        EnumSet<GameMode> modes = EnumSet.noneOf(GameMode.class);
        for (String modeName : plugin.getConfig().getStringList("tracking.excluded-gamemodes")) {
            if (modeName == null || modeName.isBlank()) {
                continue;
            }
            try {
                modes.add(GameMode.valueOf(modeName.trim().toUpperCase(Locale.ROOT)));
            } catch (IllegalArgumentException exception) {
                plugin.getLogger().warning("Unknown gamemode in tracking.excluded-gamemodes: '" + modeName + "'");
            }
        }
        this.excludedGamemodes = modes.isEmpty() ? Set.of() : Set.copyOf(modes);

        this.notificationEnabled = plugin.getConfig().getBoolean("notifications.daily-qualification.enabled", true);
        this.notificationMessage = plugin.getConfig().getString(
                "notifications.daily-qualification.message",
                "&a&lDaily Qualification! &7You've completed today's playtime requirement."
        );

        refreshActiveSessions();
    }

    private void refreshActiveSessions() {
        long targetTicks = this.tickIntervalTicks;
        for (Map.Entry<UUID, Session> entry : sessions.entrySet()) {
            UUID uuid = entry.getKey();
            Session session = entry.getValue();
            Player player = session.player;
            if (!player.isOnline()) {
                continue;
            }
            player.getScheduler().run(plugin, t -> {
                synchronized (session) {
                    if (sessions.get(uuid) != session || !player.isOnline()) {
                        return;
                    }
                    long now = currentSecond();
                    accountUntil(session, now);
                    session.excluded = isPlayerExcludedOnEntityThread(player, player.getGameMode());
                    session.afkBypass = player.hasPermission(AFK_BYPASS_PERMISSION);
                    if (session.scheduledTicks != targetTicks) {
                        if (session.task != null) {
                            session.task.cancel();
                        }
                        session.scheduledTicks = targetTicks;
                        session.task = player.getScheduler().runAtFixedRate(
                                plugin,
                                task -> tick(uuid, session),
                                () -> endSession(uuid, session),
                                targetTicks,
                                targetTicks
                        );
                    }
                }
            }, () -> {});
        }
    }

    public void startSession(Player player) {
        UUID uuid = player.getUniqueId();
        long now = currentSecond();
        PlayerRecord record = store.getOrCreate(uuid, player.getName());
        boolean initiallyExcluded = isPlayerExcludedOnEntityThread(player, player.getGameMode());
        boolean bypassAfk = player.hasPermission(AFK_BYPASS_PERMISSION);
        long ticks = this.tickIntervalTicks;

        Session newSession = new Session(player, record, now, initiallyExcluded, bypassAfk, ticks);
        Session oldSession = sessions.put(uuid, newSession);
        if (oldSession != null && oldSession.task != null) {
            oldSession.task.cancel();
        }

        newSession.task = player.getScheduler().runAtFixedRate(
                plugin,
                task -> tick(uuid, newSession),
                () -> endSession(uuid, newSession),
                ticks,
                ticks
        );

        if (newSession.task == null) {
            sessions.remove(uuid, newSession);
        }
    }

    public void markActivity(UUID uuid) {
        Session session = sessions.get(uuid);
        if (session == null) {
            return;
        }

        long now = currentSecond();
        if (session.lastActivitySecond == now && !session.excluded) {
            return;
        }

        synchronized (session) {
            if (sessions.get(uuid) != session) {
                return;
            }
            now = currentSecond();
            accountUntil(session, now);
            session.lastActivitySecond = now;
        }
    }

    public void handleEnvironmentChange(Player player, GameMode effectiveGameMode) {
        UUID uuid = player.getUniqueId();
        Session session = sessions.get(uuid);
        if (session == null) {
            return;
        }

        synchronized (session) {
            if (sessions.get(uuid) != session) {
                return;
            }
            long now = currentSecond();
            accountUntil(session, now);
            session.excluded = isPlayerExcludedOnEntityThread(player, effectiveGameMode);
            session.afkBypass = player.hasPermission(AFK_BYPASS_PERMISSION);
            session.lastActivitySecond = now;
        }
    }

    private void tick(UUID uuid, Session session) {
        synchronized (session) {
            if (sessions.get(uuid) != session) {
                return;
            }
            session.excluded = isPlayerExcludedOnEntityThread(session.player, session.player.getGameMode());
            session.afkBypass = session.player.hasPermission(AFK_BYPASS_PERMISSION);
            accountUntil(session, currentSecond());
            checkQualificationNotification(session);
        }
    }

    private boolean isPlayerExcludedOnEntityThread(Player player, GameMode gameMode) {
        if (player == null) {
            return false;
        }
        Set<GameMode> blockedModes = this.excludedGamemodes;
        if (!blockedModes.isEmpty() && gameMode != null && blockedModes.contains(gameMode)) {
            return true;
        }
        Set<String> blockedWorlds = this.excludedWorlds;
        if (!blockedWorlds.isEmpty() && player.getWorld() != null) {
            return blockedWorlds.contains(player.getWorld().getName());
        }
        return false;
    }

    private void accountUntil(Session session, long now) {
        if (session.excluded) {
            session.lastAccountedSecond = Math.max(session.lastAccountedSecond, now);
            session.lastActivitySecond = Math.max(session.lastActivitySecond, now);
            return;
        }

        long effectiveAfkTimeout = session.afkBypass ? 0L : afkTimeoutSeconds;
        Map<LocalDate, Long> credited = EligibleTimeCalculator.splitEligibleSeconds(
                session.lastAccountedSecond,
                now,
                session.lastActivitySecond,
                effectiveAfkTimeout,
                zone
        );

        for (Map.Entry<LocalDate, Long> entry : credited.entrySet()) {
            long seconds = entry.getValue();
            session.record.addSeconds(entry.getKey(), seconds);
            session.totalActiveSeconds += seconds;
            store.getState().getOnlineDates().add(entry.getKey());
        }
        if (credited.size() > 1) {
            store.saveAsync();
        }

        session.lastAccountedSecond = Math.max(session.lastAccountedSecond, now);
    }

    private void checkQualificationNotification(Session session) {
        if (!notificationEnabled
                || notificationMessage == null
                || notificationMessage.isBlank()
                || !session.player.isOnline()) {
            return;
        }

        LocalDate today = LocalDate.now(zone);
        if (session.record.hasQualificationNotificationSent(today)) {
            return;
        }

        long todaySeconds = session.record.getSeconds(today);
        if (todaySeconds < requiredDailySeconds) {
            return;
        }

        if (!session.record.markQualificationNotificationSent(today)) {
            return;
        }

        store.saveAsync();

        Component formatted = LegacyComponentSerializer.legacyAmpersand().deserialize(notificationMessage);
        session.player.sendMessage(formatted);
    }

    public void addSeconds(UUID uuid, LocalDate date, long seconds) {
        PlayerRecord record = store.get(uuid);
        if (record == null) {
            return;
        }
        record.addSeconds(date, seconds);
        store.saveAsync();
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
        if (store.isSyncOnJoinQuit()) {
            store.savePlayerAsync(uuid);
        }
    }

    public long getTodaySeconds(UUID uuid) {
        return getSeconds(uuid, LocalDate.now(zone));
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

        return store.getSeconds(uuid, date);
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
        if (afkTimeoutSeconds <= 0L) {
            return false;
        }
        Session session = sessions.get(uuid);
        if (session == null) {
            return false;
        }

        synchronized (session) {
            return !session.excluded
                    && !session.afkBypass
                    && currentSecond() >= session.lastActivitySecond + afkTimeoutSeconds;
        }
    }

    public boolean hasAfkBypass(UUID uuid) {
        Session session = sessions.get(uuid);
        return session != null && session.afkBypass;
    }

    public boolean isExcluded(UUID uuid) {
        Session session = sessions.get(uuid);
        return session != null && session.excluded;
    }

    public long getAfkTimeoutSeconds() {
        return afkTimeoutSeconds;
    }

    public long getTickIntervalSeconds() {
        return Math.max(1L, tickIntervalTicks / 20L);
    }

    public Set<String> getExcludedWorlds() {
        return excludedWorlds;
    }

    public Set<GameMode> getExcludedGamemodes() {
        return excludedGamemodes;
    }

    public boolean isQualifiedToday(UUID uuid) {
        return getTodaySeconds(uuid) >= requiredDailySeconds;
    }

    public long getRequiredDailySeconds() {
        return requiredDailySeconds;
    }

    public ZoneId getZoneId() {
        return zone;
    }

    public void shutdown() {
        for (UUID uuid : sessions.keySet()) {
            endSession(uuid);
        }
    }

    private long currentSecond() {
        return TimeUnit.MILLISECONDS.toSeconds(System.currentTimeMillis());
    }
}
