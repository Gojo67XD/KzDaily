package com.kzdailyrewards.model;

import com.kzdailyrewards.config.GuildMultiplierSettings;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

public record RewardDefinition(
        int milestone,
        String name,
        List<String> commands,
        List<String> bonusCommands,
        String message,
        String broadcast,
        boolean requireOnline,
        boolean countAsSeasonalKey,
        boolean applyGuildMultiplier,
        double bonusChanceMultiplier
) {

    public RewardDefinition(
            int milestone,
            String name,
            List<String> commands,
            String message,
            String broadcast,
            boolean requireOnline,
            boolean countAsSeasonalKey
    ) {
        this(milestone, name, commands, List.of(), message, broadcast, requireOnline, countAsSeasonalKey, true, 1.0);
    }

    public RewardDefinition {
        name = (name == null || name.isBlank()) ? "Milestone " + milestone : name;
        commands = commands == null ? List.of() : List.copyOf(commands);
        bonusCommands = bonusCommands == null ? List.of() : List.copyOf(bonusCommands);
        message = message == null ? "" : message;
        broadcast = broadcast == null ? "" : broadcast;
        bonusChanceMultiplier = Math.max(0.0, bonusChanceMultiplier);
    }

    public GuildMultiplierSettings.TemplateVars varsFor(
            UUID uuid,
            String playerName,
            int value,
            boolean isReferral
    ) {
        return text -> {
            String out = text
                    .replace("{player}", playerName)
                    .replace("{uuid}", uuid.toString())
                    .replace("{reward}", name);
            if (isReferral) {
                out = out.replace("{referrals}", String.valueOf(value));
            } else {
                out = out.replace("{day}", String.valueOf(milestone))
                        .replace("{streak}", String.valueOf(value));
            }
            return out;
        };
    }

    public List<String> renderCommands(UUID uuid, String playerName, int streakOrReferrals, boolean isReferral) {
        return renderCommands(uuid, playerName, streakOrReferrals, isReferral, GuildMultiplierSettings.MultiplierBreakdown.none());
    }

    public List<String> renderCommands(
            UUID uuid,
            String playerName,
            int streakOrReferrals,
            boolean isReferral,
            GuildMultiplierSettings.MultiplierBreakdown breakdown
    ) {
        GuildMultiplierSettings.MultiplierBreakdown effective =
                applyGuildMultiplier ? breakdown : GuildMultiplierSettings.MultiplierBreakdown.none();
        GuildMultiplierSettings.TemplateVars vars = varsFor(uuid, playerName, streakOrReferrals, isReferral);
        List<String> rendered = new ArrayList<>(commands.size());
        for (String cmd : commands) {
            if (cmd != null && !cmd.isBlank()) {
                rendered.add(GuildMultiplierSettings.applyVars(cmd, vars, effective, 0));
            }
        }
        return rendered;
    }

    public String renderMessage(UUID uuid, String playerName, int streakOrReferrals, boolean isReferral, String fallback) {
        return renderMessage(
                uuid,
                playerName,
                streakOrReferrals,
                isReferral,
                fallback,
                GuildMultiplierSettings.MultiplierBreakdown.none(),
                0
        );
    }

    public String renderMessage(
            UUID uuid,
            String playerName,
            int streakOrReferrals,
            boolean isReferral,
            String fallback,
            GuildMultiplierSettings.MultiplierBreakdown breakdown,
            int bonusRolls
    ) {
        String template = message.isBlank() ? (fallback == null ? "" : fallback) : message;
        if (template.isBlank()) {
            return "";
        }
        return GuildMultiplierSettings.applyVars(
                template,
                varsFor(uuid, playerName, streakOrReferrals, isReferral),
                applyGuildMultiplier ? breakdown : GuildMultiplierSettings.MultiplierBreakdown.none(),
                bonusRolls
        );
    }

    public String renderBroadcast(UUID uuid, String playerName, int streakOrReferrals, boolean isReferral) {
        return renderBroadcast(
                uuid,
                playerName,
                streakOrReferrals,
                isReferral,
                GuildMultiplierSettings.MultiplierBreakdown.none(),
                0
        );
    }

    public String renderBroadcast(
            UUID uuid,
            String playerName,
            int streakOrReferrals,
            boolean isReferral,
            GuildMultiplierSettings.MultiplierBreakdown breakdown,
            int bonusRolls
    ) {
        if (broadcast.isBlank()) {
            return "";
        }
        return GuildMultiplierSettings.applyVars(
                broadcast,
                varsFor(uuid, playerName, streakOrReferrals, isReferral),
                applyGuildMultiplier ? breakdown : GuildMultiplierSettings.MultiplierBreakdown.none(),
                bonusRolls
        );
    }
}
