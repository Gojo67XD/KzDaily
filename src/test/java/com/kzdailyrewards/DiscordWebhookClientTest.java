package com.kzdailyrewards;

import com.kzdailyrewards.integration.DiscordWebhookClient;
import com.kzdailyrewards.rewards.DeliveryMetrics;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.http.HttpTimeoutException;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.LogRecord;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class DiscordWebhookClientTest {

    @Test
    void rejectsHttpUrlsAndNeverLogsSecrets(@TempDir Path dir) throws Exception {
        var logger = TestHarness.loggerFor("WebhookSecTest");
        var logs = TestHarness.attachMemoryHandler(logger);
        Plugin plugin = TestHarness.createPluginProxy(dir, "wh_sec.db", "srv-a", logger);
        YamlConfiguration cfg = (YamlConfiguration) plugin.getConfig();

        String secretHttp = "http://discord.com/api/webhooks/123456/SUPER_SECRET_TOKEN_XYZ";
        cfg.set("discord.webhook.enabled", true);
        cfg.set("discord.webhook.url", secretHttp);
        cfg.set("discord.webhook.retry-delay-seconds", 1);

        AtomicInteger calls = new AtomicInteger();
        DiscordWebhookClient client = new DiscordWebhookClient(plugin, new DeliveryMetrics(), (uri, payload, timeout) -> {
            calls.incrementAndGet();
            return new DiscordWebhookClient.HttpSendResult(204, 0L);
        });

        try {
            assertFalse(client.isEnabled());
            assertNull(DiscordWebhookClient.validateHttpsUrl(secretHttp));
            assertNotNull(DiscordWebhookClient.validateHttpsUrl("https://discord.com/api/webhooks/123/TOKEN"));

            assertFalse(client.sendEvent("daily-streak", Map.of("player", "Alice")).get(2, TimeUnit.SECONDS));
            assertEquals(0, calls.get());

            for (LogRecord rec : logs) {
                assertFalse(rec.getMessage().contains("SUPER_SECRET_TOKEN_XYZ"));
            }
            assertEquals("Failed [REDACTED_WEBHOOK]",
                    DiscordWebhookClient.redactSecrets("Failed https://discord.com/api/webhooks/999/MY_TOKEN"));
        } finally {
            client.shutdown();
        }
    }

    @Test
    void retriesTransientErrorsAndSkipsRetryOnPermanent4xx(@TempDir Path dir) throws Exception {
        var logger = TestHarness.loggerFor("WebhookRetryTest");
        var logs = TestHarness.attachMemoryHandler(logger);
        Plugin plugin = TestHarness.createPluginProxy(dir, "wh_retry.db", "srv-a", logger);
        YamlConfiguration cfg = (YamlConfiguration) plugin.getConfig();

        String secretToken = "SECRET_TOKEN_ABC_987";
        cfg.set("discord.webhook.enabled", true);
        cfg.set("discord.webhook.url", "https://discord.com/api/webhooks/555/" + secretToken);
        cfg.set("discord.webhook.timeout-seconds", 2);
        cfg.set("discord.webhook.max-retries", 2);
        cfg.set("discord.webhook.retry-delay-seconds", 1);

        AtomicInteger attempts = new AtomicInteger();
        DeliveryMetrics metrics = new DeliveryMetrics();
        DiscordWebhookClient retryingClient = new DiscordWebhookClient(plugin, metrics, (uri, payload, timeout) -> {
            assertTrue(payload.contains("\"allowed_mentions\":{\"parse\":[]}"));
            int n = attempts.incrementAndGet();
            if (n == 1) {
                throw new HttpTimeoutException("timed out calling https://discord.com/api/webhooks/555/" + secretToken);
            }
            if (n == 2) {
                return new DiscordWebhookClient.HttpSendResult(503, 10L);
            }
            return new DiscordWebhookClient.HttpSendResult(204, 0L);
        });

        try {
            assertTrue(retryingClient.isEnabled());
            boolean delivered = retryingClient.sendEvent("daily-streak", Map.of(
                    "player", "@everyone",
                    "day", "7",
                    "reward", "Weekly",
                    "streak", "7"
            )).get(10, TimeUnit.SECONDS);
            assertTrue(delivered);
            assertEquals(3, attempts.get());
        } finally {
            retryingClient.shutdown();
        }

        // Permanent 400 error MUST NOT retry
        AtomicInteger permCalls = new AtomicInteger();
        DiscordWebhookClient permClient = new DiscordWebhookClient(plugin, metrics, (uri, payload, timeout) -> {
            permCalls.incrementAndGet();
            return new DiscordWebhookClient.HttpSendResult(400, 0L);
        });
        try {
            boolean ok = permClient.sendEvent("daily-streak", Map.of("player", "Bob")).get(5, TimeUnit.SECONDS);
            assertFalse(ok);
            assertEquals(1, permCalls.get());
            assertEquals(1L, metrics.getWebhookFailures());
            for (LogRecord rec : logs) {
                assertFalse(rec.getMessage().contains(secretToken));
            }
        } finally {
            permClient.shutdown();
        }
    }
}
