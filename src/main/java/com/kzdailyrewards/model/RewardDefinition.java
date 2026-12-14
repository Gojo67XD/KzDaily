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
        List<String> items,
        double money,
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
        this(milestone, name, commands, List.of(), List.of(), 0.0, message, broadcast, requireOnline, countAsSeasonalKey, true, 1.0);
    }

    public RewardDefinition {
        name = (name == null || name.isBlank()) ? "Milestone " + milestone : name;
        commands = commands == null ? List.of() : List.copyOf(commands);
        bonusCommands = bonusCommands == null ? List.of() : List.copyOf(bonusCommands);
        items = items == null ? List.of() : List.copyOf(items);
        money = Math.max(0.0, money);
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
        return renderCommands(uuid, playerName, streakOrReferrals, isReferral, breakdown, 0);
    }

    public List<String> renderCommands(
            UUID uuid,
            String playerName,
            int streakOrReferrals,
            boolean isReferral,
            GuildMultiplierSettings.MultiplierBreakdown breakdown,
            int bonusRolls
    ) {
        GuildMultiplierSettings.MultiplierBreakdown effective =
                applyGuildMultiplier ? breakdown : GuildMultiplierSettings.MultiplierBreakdown.none();
        GuildMultiplierSettings.TemplateVars vars = varsFor(uuid, playerName, streakOrReferrals, isReferral);
        List<String> rendered = new ArrayList<>(items.size() + commands.size() + 1);
        rendered.addAll(GuildMultiplierSettings.buildNativeActions(items, money, effective.totalMultiplier()));
        for (String cmd : commands) {
            if (cmd != null && !cmd.isBlank()) {
                rendered.add(GuildMultiplierSettings.applyVars(cmd, vars, effective, bonusRolls));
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
