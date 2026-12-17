package com.kzdailyrewards.integration;

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

public final class DiscordWebhookClient {

    private static final String ENV_WEBHOOK_URL = "KZ_DISCORD_WEBHOOK";
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder()
            .connectTimeout(TIMEOUT)
            .build();

    private final JavaPlugin plugin;
    private volatile boolean enabled;
    private volatile URI webhookUri;
    private volatile String username;
    private volatile String avatarUrl;
    private volatile Map<String, EventTemplate> events = Map.of();

    public DiscordWebhookClient(JavaPlugin plugin) {
        this.plugin = plugin;
        reload(plugin.getConfig());
    }

    public void reload(FileConfiguration config) {
        if (config == null) {
            this.enabled = false;
            this.webhookUri = null;
            this.events = Map.of();
            return;
        }

        boolean cfgEnabled = config.getBoolean("discord.enabled", false);
        String rawUrl = config.getString("discord.webhook-url", "");
        if (rawUrl == null || rawUrl.isBlank()) {
            String envUrl = System.getenv(ENV_WEBHOOK_URL);
            rawUrl = envUrl == null ? "" : envUrl;
        }

        URI parsed = null;
        if (cfgEnabled && !rawUrl.isBlank()) {
            try {
                URI candidate = URI.create(rawUrl.trim());
                String scheme = candidate.getScheme();
                if ("https".equalsIgnoreCase(scheme) || "http".equalsIgnoreCase(scheme)) {
                    parsed = candidate;
                } else {
                    plugin.getLogger().warning("Invalid Discord webhook URL scheme in config; webhook disabled.");
                }
            } catch (IllegalArgumentException exception) {
                plugin.getLogger().warning("Invalid Discord webhook URL format in config; webhook disabled.");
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

    public void sendEvent(String eventKey, Map<String, String> vars) {
        URI targetUri = this.webhookUri;
        if (!this.enabled || targetUri == null || !plugin.isEnabled()) {
            return;
        }

        EventTemplate template = this.events.get(eventKey);
        if (template == null || !template.enabled()) {
            return;
        }

        String title = applyVars(template.title(), vars);
        String description = applyVars(template.description(), vars);
        String payload = buildPayloadJson(this.username, this.avatarUrl, title, description, template.color());

        plugin.getServer().getAsyncScheduler().runNow(plugin, task -> {
            try {
                HttpRequest request = HttpRequest.newBuilder(targetUri)
                        .timeout(TIMEOUT)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(payload))
                        .build();
                HttpResponse<Void> response = HTTP_CLIENT.send(request, HttpResponse.BodyHandlers.discarding());
                int status = response.statusCode();
                if (status < 200 || status >= 300) {
                    plugin.getLogger().warning("Discord webhook returned HTTP " + status + " for event " + eventKey + ".");
                }
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            } catch (Exception exception) {
                plugin.getLogger().warning(
                        "Discord webhook delivery failed (" + exception.getClass().getSimpleName()
                                + ") for event " + eventKey + "."
                );
            }
        });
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
