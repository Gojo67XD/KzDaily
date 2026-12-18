package com.kzdailyrewards.integration;

import com.kzdailyrewards.rewards.DeliveryMetrics;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.plugin.Plugin;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * Hardened asynchronous Discord webhook dispatcher.
 *
 * <p>Security & reliability guarantees:
 * <ul>
 *   <li>Strictly accepts HTTPS URLs only (rejects HTTP and non-HTTPS schemes).</li>
 *   <li>Never logs webhook URLs, tokens, or unredacted HTTP exception messages.</li>
 *   <li>Uses bounded asynchronous execution with timeouts and exponential backoff retries.</li>
 *   <li>Never retries permanent HTTP 4xx errors (except 408/429).</li>
 *   <li>Tracks in-flight webhook tasks and cancels/drains cleanly on shutdown.</li>
 * </ul>
 */
public final class DiscordWebhookClient {

    private static final String ENV_WEBHOOK_URL = "KZ_DISCORD_WEBHOOK";
    private static final Pattern WEBHOOK_SECRET_PATTERN =
            Pattern.compile("https?://[^\\s\"']*/api/webhooks/\\S+|webhooks/[0-9]+/[A-Za-z0-9._-]+");

    @FunctionalInterface
    public interface Transport {
        HttpSendResult send(URI targetUri, String payloadJson, Duration timeout) throws Exception;
    }

    public record HttpSendResult(int statusCode, long retryAfterMillis) {
    }

    private final Plugin plugin;
    private final Transport transport;
    private final ScheduledExecutorService scheduler;
    private final Set<CompletableFuture<Boolean>> inFlight = ConcurrentHashMap.newKeySet();
    private final Set<ScheduledFuture<?>> pendingRetries = ConcurrentHashMap.newKeySet();
    private final DeliveryMetrics metrics;

    private volatile boolean closed;
    private volatile boolean enabled;
    private volatile URI webhookUri;
    private volatile String username;
    private volatile String avatarUrl;
    private volatile Duration timeout = Duration.ofSeconds(10);
    private volatile int maxRetries = 3;
    private volatile long retryDelayMillis = 5_000L;
    private volatile Map<String, EventTemplate> events = Map.of();

    public DiscordWebhookClient(Plugin plugin) {
        this(plugin, null, defaultHttpTransport(Duration.ofSeconds(10)));
    }

    public DiscordWebhookClient(Plugin plugin, DeliveryMetrics metrics) {
        this(plugin, metrics, defaultHttpTransport(Duration.ofSeconds(10)));
    }

    public DiscordWebhookClient(Plugin plugin, DeliveryMetrics metrics, Transport customTransport) {
        this.plugin = plugin;
        this.metrics = metrics;
        this.transport = customTransport != null ? customTransport : defaultHttpTransport(Duration.ofSeconds(10));
        this.scheduler = Executors.newScheduledThreadPool(2, runnable -> {
            Thread t = new Thread(runnable, "KzDailyRewards-DiscordWebhook");
            t.setDaemon(true);
            return t;
        });
        reload(plugin == null ? null : plugin.getConfig());
    }

    private static Transport defaultHttpTransport(Duration connectTimeout) {
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(connectTimeout)
                .build();
        return (uri, payload, reqTimeout) -> {
            HttpRequest request = HttpRequest.newBuilder(uri)
                    .timeout(reqTimeout)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(payload))
                    .build();
            HttpResponse<Void> response = client.send(request, HttpResponse.BodyHandlers.discarding());
            long retryAfter = parseRetryAfterMillis(response.headers().firstValue("Retry-After").orElse(null));
            return new HttpSendResult(response.statusCode(), retryAfter);
        };
    }

    public static URI validateHttpsUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return null;
        }
        URI candidate;
        try {
            candidate = URI.create(rawUrl.trim());
        } catch (IllegalArgumentException exception) {
            return null;
        }
        String scheme = candidate.getScheme();
        if (!"https".equalsIgnoreCase(scheme)) {
            return null;
        }
        if (candidate.getHost() == null || candidate.getHost().isBlank()) {
            return null;
        }
        return candidate;
    }

    public static String redactSecrets(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        return WEBHOOK_SECRET_PATTERN.matcher(text).replaceAll("[REDACTED_WEBHOOK]");
    }

    public void reload(FileConfiguration config) {
        if (config == null) {
            this.enabled = false;
            this.webhookUri = null;
            this.events = Map.of();
            return;
        }

        boolean cfgEnabled = config.getBoolean("discord.webhook.enabled", false)
                || config.getBoolean("discord.enabled", false);

        String rawUrl = config.getString("discord.webhook.url", "");
        if (rawUrl == null || rawUrl.isBlank()) {
            rawUrl = config.getString("discord.webhook-url", "");
        }
        if (rawUrl == null || rawUrl.isBlank()) {
            String envUrl = System.getenv(ENV_WEBHOOK_URL);
            rawUrl = envUrl == null ? "" : envUrl;
        }

        int timeoutSec = Math.max(1, config.getInt("discord.webhook.timeout-seconds", 10));
        int retries = Math.max(0, Math.min(10, config.getInt("discord.webhook.max-retries", 3)));
        long delaySec = Math.max(1L, config.getLong("discord.webhook.retry-delay-seconds", 5L));

        this.timeout = Duration.ofSeconds(timeoutSec);
        this.maxRetries = retries;
        this.retryDelayMillis = delaySec * 1000L;

        URI parsed = null;
        if (cfgEnabled && !rawUrl.isBlank()) {
            parsed = validateHttpsUrl(rawUrl);
            if (parsed == null && plugin != null) {
                plugin.getLogger().warning(
                        "Rejected Discord webhook URL: only valid https:// URLs with a host are permitted. Webhook disabled."
                );
            }
        }

        this.webhookUri = parsed;
        this.enabled = cfgEnabled && parsed != null;
        this.username = nonNull(config.getString("discord.username", "KzDailyRewards")).trim();
        this.avatarUrl = nonNull(config.getString("discord.avatar-url", "")).trim();

        Map<String, EventTemplate> loaded = new HashMap<>();
        loaded.put("daily-streak", readTemplate(
                config.getConfigurationSection("discord.events.daily-streak"),
                "Daily Streak Milestone!",
                "**{player}** unlocked Day **{day}** ({reward}) — Streak: **{streak}**!",
                0xFFD700
        ));
        loaded.put("referral-milestone", readTemplate(
                config.getConfigurationSection("discord.events.referral-milestone"),
                "Referral Milestone Reached!",
                "**{player}** reached referral milestone **{milestone}** ({reward}) — Total referrals: **{referral_total}**!",
                0x57F287
        ));
        loaded.put("guild-daily", readTemplate(
                config.getConfigurationSection("discord.events.guild-daily"),
                "Guild Daily Goal Completed!",
                "Guild **{guild_name}** (`#{guild_id}`) completed today's goal (**{guild_qualified}/{guild_goal}**, streak **{guild_streak}**).",
                0xE91E63
        ));
        loaded.put("guild-streak", readTemplate(
                config.getConfigurationSection("discord.events.guild-streak"),
                "Guild Streak Milestone!",
                "Guild **{guild_name}** (`#{guild_id}`) reached guild streak Day **{milestone}** ({reward})!",
                0x9B59B6
        ));
        loaded.put("guild-size", readTemplate(
                config.getConfigurationSection("discord.events.guild-size"),
                "Guild Size Milestone!",
                "Guild **{guild_name}** (`#{guild_id}`) reached **{guild_size}** members ({reward})!",
                0x3498DB
        ));
        this.events = Map.copyOf(loaded);
    }

    public boolean isEnabled() {
        return enabled && webhookUri != null && !closed;
    }

    public CompletableFuture<Boolean> sendEvent(String eventKey, Map<String, String> vars) {
        URI targetUri = this.webhookUri;
        if (closed || !this.enabled || targetUri == null || (plugin != null && !plugin.isEnabled())) {
            return CompletableFuture.completedFuture(false);
        }

        EventTemplate template = this.events.get(eventKey);
        if (template == null || !template.enabled()) {
            return CompletableFuture.completedFuture(false);
        }

        String title = applyVars(template.title(), vars);
        String description = applyVars(template.description(), vars);
        String payload = buildPayloadJson(this.username, this.avatarUrl, title, description, template.color());

        CompletableFuture<Boolean> completion = new CompletableFuture<>();
        inFlight.add(completion);
        completion.whenComplete((r, err) -> inFlight.remove(completion));

        scheduleAttempt(targetUri, eventKey, payload, 0, 0L, completion);
        return completion;
    }

    private void scheduleAttempt(
            URI targetUri,
            String eventKey,
            String payload,
            int attemptIndex,
            long delayMillis,
            CompletableFuture<Boolean> completion
    ) {
        if (closed) {
            completion.complete(false);
            return;
        }
        try {
            if (delayMillis <= 0L) {
                scheduler.execute(() -> executeAttempt(targetUri, eventKey, payload, attemptIndex, completion));
            } else {
                final ScheduledFuture<?>[] holder = new ScheduledFuture<?>[1];
                ScheduledFuture<?> sf = scheduler.schedule(() -> {
                    if (holder[0] != null) {
                        pendingRetries.remove(holder[0]);
                    }
                    executeAttempt(targetUri, eventKey, payload, attemptIndex, completion);
                }, delayMillis, TimeUnit.MILLISECONDS);
                holder[0] = sf;
                pendingRetries.add(sf);
            }
        } catch (RuntimeException rejected) {
            completion.complete(false);
        }
    }

    private void executeAttempt(
            URI targetUri,
            String eventKey,
            String payload,
            int attemptIndex,
            CompletableFuture<Boolean> completion
    ) {
        if (closed || completion.isDone()) {
            completion.complete(false);
            return;
        }
        try {
            HttpSendResult result = transport.send(targetUri, payload, timeout);
            int status = result.statusCode();
            if (status >= 200 && status < 300) {
                completion.complete(true);
                return;
            }
            if (!isRetryableStatus(status) || attemptIndex >= maxRetries || closed) {
                if (metrics != null) {
                    metrics.recordWebhookFailure();
                }
                if (plugin != null) {
                    plugin.getLogger().warning(
                            "Discord webhook returned HTTP " + status + " for event " + eventKey
                                    + (isRetryableStatus(status) ? " after " + (attemptIndex + 1) + " attempt(s)." : " (permanent error, not retrying).")
                    );
                }
                completion.complete(false);
                return;
            }

            long backoff = Math.max(
                    result.retryAfterMillis(),
                    Math.min(60_000L, retryDelayMillis * (1L << Math.min(8, attemptIndex)))
            );
            scheduleAttempt(targetUri, eventKey, payload, attemptIndex + 1, backoff, completion);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            completion.complete(false);
        } catch (Exception exception) {
            if (attemptIndex >= maxRetries || closed) {
                if (metrics != null) {
                    metrics.recordWebhookFailure();
                }
                if (plugin != null) {
                    plugin.getLogger().warning(
                            "Discord webhook delivery failed (" + exception.getClass().getSimpleName()
                                    + ") for event " + eventKey + " after " + (attemptIndex + 1) + " attempt(s)."
                    );
                }
                completion.complete(false);
                return;
            }
            long backoff = Math.min(60_000L, retryDelayMillis * (1L << Math.min(8, attemptIndex)));
            scheduleAttempt(targetUri, eventKey, payload, attemptIndex + 1, backoff, completion);
        }
    }

    private static boolean isRetryableStatus(int status) {
        return status == 408 || status == 429 || (status >= 500 && status < 600);
    }

    private static long parseRetryAfterMillis(String header) {
        if (header == null || header.isBlank()) {
            return 0L;
        }
        try {
            double sec = Double.parseDouble(header.trim());
            return Math.min(60_000L, Math.max(0L, Math.round(sec * 1000.0)));
        } catch (NumberFormatException ignored) {
            return 0L;
        }
    }

    public int getInFlightCount() {
        return inFlight.size();
    }

    public void shutdown() {
        closed = true;
        for (ScheduledFuture<?> sf : pendingRetries) {
            sf.cancel(false);
        }
        pendingRetries.clear();
        scheduler.shutdown();
        try {
            if (!scheduler.awaitTermination(3L, TimeUnit.SECONDS)) {
                scheduler.shutdownNow();
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            scheduler.shutdownNow();
        }
        for (CompletableFuture<Boolean> future : inFlight) {
            future.complete(false);
        }
        inFlight.clear();
    }

    private static EventTemplate readTemplate(
            ConfigurationSection section,
            String defaultTitle,
            String defaultDesc,
            int defaultColor
    ) {
        if (section == null) {
            return new EventTemplate(true, defaultTitle, defaultDesc, defaultColor);
        }
        return new EventTemplate(
                section.getBoolean("enabled", true),
                nonNull(section.getString("title", defaultTitle)),
                nonNull(section.getString("description", defaultDesc)),
                parseHexColor(section.getString("color"), defaultColor)
        );
    }

    private static String buildPayloadJson(
            String username,
            String avatarUrl,
            String title,
            String description,
            int color
    ) {
        StringBuilder sb = new StringBuilder(256);
        sb.append('{');
        sb.append("\"allowed_mentions\":{\"parse\":[]},");
        if (username != null && !username.isEmpty()) {
            sb.append("\"username\":\"").append(escapeJson(username)).append("\",");
        }
        if (avatarUrl != null && !avatarUrl.isEmpty()) {
            sb.append("\"avatar_url\":\"").append(escapeJson(avatarUrl)).append("\",");
        }
        sb.append("\"embeds\":[{");
        sb.append("\"title\":\"").append(escapeJson(title)).append("\",");
        sb.append("\"description\":\"").append(escapeJson(description)).append("\",");
        sb.append("\"color\":").append(color).append(',');
        sb.append("\"timestamp\":\"").append(Instant.now().toString()).append('\"');
        sb.append("}]}");
        return sb.toString();
    }

    private static String applyVars(String template, Map<String, String> vars) {
        String rendered = template == null ? "" : template;
        if (vars != null) {
            for (Map.Entry<String, String> entry : vars.entrySet()) {
                rendered = rendered.replace("{" + entry.getKey() + "}", sanitizeValue(entry.getValue()));
            }
        }
        return rendered;
    }

    private static String sanitizeValue(String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        return value.replace("@", "@\u200B");
    }

    private static int parseHexColor(String raw, int fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        String cleaned = raw.trim();
        if (cleaned.startsWith("#")) {
            cleaned = cleaned.substring(1);
        } else if (cleaned.startsWith("0x") || cleaned.startsWith("0X")) {
            cleaned = cleaned.substring(2);
        }
        try {
            return Integer.parseInt(cleaned, 16) & 0xFFFFFF;
        } catch (NumberFormatException exception) {
            return fallback;
        }
    }

    private static String escapeJson(String input) {
        if (input == null || input.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder(input.length() + 8);
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            switch (c) {
                case '\"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        return out.toString();
    }

    private static String nonNull(String value) {
        return value == null ? "" : value;
    }

    private record EventTemplate(boolean enabled, String title, String description, int color) {
    }
}
