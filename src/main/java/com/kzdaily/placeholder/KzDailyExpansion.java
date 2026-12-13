
package com.kzdaily.placeholder;

import com.kzdaily.KzDailyAPI;
import com.kzdaily.KzDailyPlugin;
import me.clip.placeholderapi.expansion.PlaceholderExpansion;
import org.bukkit.OfflinePlayer;
import org.jetbrains.annotations.NotNull;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.UUID;

public class KzDailyExpansion extends PlaceholderExpansion {

    private final KzDailyPlugin plugin;
    private final KzDailyAPI api;

    public KzDailyExpansion(KzDailyPlugin plugin, KzDailyAPI api) {
        this.plugin = plugin;
        this.api = api;
    }

    @Override
    public @NotNull String getIdentifier() {
        return "kzdaily";
    }

    @Override
    public @NotNull String getAuthor() {
        return "Kz1eu";
    }

    @Override
    public @NotNull String getVersion() {
        return plugin.getDescription().getVersion();
    }

    @Override
    public boolean persist() {
        return true;
    }

    @Override
    public String onRequest(OfflinePlayer player, @NotNull String params) {
        if (player == null) {
            return null;
        }

        UUID uuid = player.getUniqueId();

        ZoneId zone = api.getTimezone();
        LocalDate today = LocalDate.now(zone);

        if (params.equalsIgnoreCase("qualify")) {
            return api.isQualified(uuid, today)
                    ? "Qualified"
                    : "Not Qualified";
        }

        if (params.equalsIgnoreCase("time")) {
            long seconds = api.getEligibleSeconds(uuid, today);

            long hours = seconds / 3600;
            long minutes = (seconds % 3600) / 60;
            long remainingSeconds = seconds % 60;

            return String.format(
                    "%02d:%02d:%02d",
                    hours,
                    minutes,
                    remainingSeconds
            );
        }

        return null;
    }
}
