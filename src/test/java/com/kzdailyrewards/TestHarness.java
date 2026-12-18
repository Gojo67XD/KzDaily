package com.kzdailyrewards;

import com.kzdailyrewards.model.DeliveryAction;
import com.kzdailyrewards.rewards.RewardService;
import com.kzdailyrewards.storage.DailyRewardsStore;
import org.bukkit.Server;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.Plugin;

import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

final class TestHarness {

    private TestHarness() {
    }

    static Plugin createPluginProxy(Path dataDir, String dbFileName, String serverId) {
        return createPluginProxy(dataDir, dbFileName, serverId, loggerFor("KzDailyRewardsTest-" + serverId));
    }

    static Plugin createPluginProxy(Path dataDir, String dbFileName, String serverId, Logger logger) {
        YamlConfiguration config = new YamlConfiguration();
        config.set("timezone", "UTC");
        config.set("required-daily-minutes", 10);
        config.set("database.active-db", "sqlite");
        config.set("database.sqlite.file", dbFileName);
        config.set("network.server-id", serverId);
        config.set("network.sync-on-join-quit", true);
        config.set("processing.delivery.lease-seconds", 10);
        config.set("processing.delivery.max-retry-attempts", 3);
        config.set("processing.delivery.initial-retry-delay-seconds", 1);
        config.set("processing.delivery.max-retry-delay-seconds", 5);
        config.set("processing.delivery.recovery-batch-size", 25);

        Server serverProxy = (Server) Proxy.newProxyInstance(
                Server.class.getClassLoader(),
                new Class<?>[]{Server.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getOnlinePlayers" -> List.of();
                    case "isGlobalTickThread" -> true;
                    default -> method.getReturnType().isPrimitive() ? false : null;
                }
        );

        return (Plugin) Proxy.newProxyInstance(
                Plugin.class.getClassLoader(),
                new Class<?>[]{Plugin.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getDataFolder" -> dataDir.toFile();
                    case "getConfig" -> config;
                    case "getLogger" -> logger;
                    case "getServer" -> serverProxy;
                    case "isEnabled" -> true;
                    case "getName" -> "KzDailyRewards";
                    default -> method.getReturnType().isPrimitive() ? false : null;
                }
        );
    }

    static Logger loggerFor(String name) {
        Logger logger = Logger.getLogger(name);
        logger.setUseParentHandlers(false);
        return logger;
    }

    static List<LogRecord> attachMemoryHandler(Logger logger) {
        List<LogRecord> records = Collections.synchronizedList(new java.util.ArrayList<>());
        logger.addHandler(new Handler() {
            @Override
            public void publish(LogRecord record) {
                records.add(record);
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        });
        return records;
    }

    static RewardService newRewardService(Plugin plugin, DailyRewardsStore store, RewardService.ActionExecutor executor) {
        return new RewardService(plugin, store, null, null, null, () -> null, () -> true, executor);
    }

    static final class RecordingActionExecutor implements RewardService.ActionExecutor {
        final Set<UUID> onlinePlayers = ConcurrentHashMap.newKeySet();
        final Map<String, AtomicInteger> commandInvocations = new ConcurrentHashMap<>();
        final Map<String, RewardService.ActionExecutionResult> overrides = new ConcurrentHashMap<>();
        final List<String> notifications = Collections.synchronizedList(new java.util.ArrayList<>());
        final List<String> broadcasts = Collections.synchronizedList(new java.util.ArrayList<>());

        void failNextOrAlways(String commandSubstring, RewardService.ActionOutcomeStatus status, String err) {
            overrides.put(commandSubstring, new RewardService.ActionExecutionResult(status, err));
        }

        void heal(String commandSubstring) {
            overrides.remove(commandSubstring);
        }

        int countInvocations(String keySubstring) {
            int sum = 0;
            for (Map.Entry<String, AtomicInteger> e : commandInvocations.entrySet()) {
                if (e.getKey().contains(keySubstring)) {
                    sum += e.getValue().get();
                }
            }
            return sum;
        }

        @Override
        public RewardService.ActionExecutionResult execute(
                UUID playerUuid,
                String resolvedPlayerName,
                DeliveryAction action,
                String renderedCommand
        ) {
            String key = playerUuid + ":" + action.actionIndex() + ":" + renderedCommand;
            commandInvocations.computeIfAbsent(key, k -> new AtomicInteger()).incrementAndGet();

            for (Map.Entry<String, RewardService.ActionExecutionResult> ov : overrides.entrySet()) {
                if (renderedCommand.contains(ov.getKey())
                        || (playerUuid != null && playerUuid.toString().contains(ov.getKey()))) {
                    return ov.getValue();
                }
            }
            return RewardService.ActionExecutionResult.ok();
        }

        @Override
        public boolean isPlayerOnline(UUID playerUuid) {
            return onlinePlayers.contains(playerUuid);
        }

        @Override
        public String resolveOnlineName(UUID playerUuid) {
            return onlinePlayers.contains(playerUuid) ? ("Player_" + playerUuid.toString().substring(0, 4)) : null;
        }

        @Override
        public void notifyPlayer(UUID playerUuid, String configEnabledPath, String message) {
            notifications.add(playerUuid + ":" + message);
        }

        @Override
        public void broadcastMessage(String broadcast) {
            if (broadcast != null && !broadcast.isBlank()) {
                broadcasts.add(broadcast);
            }
        }
    }
}
