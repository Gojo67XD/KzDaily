
package com.kzdaily;

import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public final class KzDailyCommand
        implements CommandExecutor, TabCompleter {

    private final PlayerSessionTracker tracker;
    private final DailyDataStore dataStore;
    private final JavaPlugin plugin;

    public KzDailyCommand(
            PlayerSessionTracker tracker,
            DailyDataStore dataStore
    ) {
        this.tracker = tracker;
        this.dataStore = dataStore;
        this.plugin = JavaPlugin.getProvidingPlugin(
                KzDailyCommand.class
        );
    }

    @Override
    public boolean onCommand(
            CommandSender sender,
            Command command,
            String label,
            String[] args
    ) {
        if (args.length == 0) {
            if (!(sender instanceof Player player)) {
                sender.sendMessage(
                        ChatColor.YELLOW
                                + "Usage: /kzdaily [info|version|time|stats]"
                );
                return true;
            }

            showTime(player, player);
            return true;
        }

        String subcommand = args[0].toLowerCase(Locale.ROOT);

        switch (subcommand) {
            case "info" -> showInfo(sender);

            case "version" -> showVersion(sender);

            case "time" -> {
                if (!(sender instanceof Player player)) {
                    sender.sendMessage(
                            ChatColor.RED
                                    + "Only players can use /kzdaily time."
                    );
                    return true;
                }

                showTime(player, player);
            }

            case "stats" -> {
                if (!sender.hasPermission("kzdaily.admin")) {
                    sender.sendMessage(
                            ChatColor.RED + "You don't have permission."
                    );
                    return true;
                }

                if (args.length < 2) {
                    sender.sendMessage(
                            ChatColor.YELLOW
                                    + "Usage: /kzdaily stats <online-player>"
                    );
                    return true;
                }

                Player target = Bukkit.getPlayerExact(args[1]);

                if (target == null) {
                    sender.sendMessage(
                            ChatColor.RED
                                    + "That player is not online."
                    );
                    return true;
                }

                showTime(sender, target);

                sender.sendMessage(
                        ChatColor.GRAY + "AFK status: "
                                + (tracker.isAfk(target.getUniqueId())
                                ? ChatColor.RED + "AFK"
                                : ChatColor.GREEN + "Active")
                );

                sender.sendMessage(
                        ChatColor.GRAY
                                + "Current session eligible time: "
                                + ChatColor.WHITE
                                + formatTime(
                                tracker.getSessionSeconds(
                                        target.getUniqueId()
                                )
                        )
                );
            }

            default -> sender.sendMessage(
                    ChatColor.YELLOW
                            + "Usage: /kzdaily [info|version|time|stats]"
            );
        }

        return true;
    }

    private void showInfo(CommandSender sender) {
        sender.sendMessage(
                ChatColor.GOLD + "" + ChatColor.BOLD + "KzDaily"
                        + ChatColor.GRAY + " — Plugin Information"
        );

        sender.sendMessage(
                ChatColor.YELLOW + "Purpose: "
                        + ChatColor.WHITE
                        + "Tracks eligible player playtime."
        );

        long requiredSeconds = getRequiredDailySeconds();

        sender.sendMessage(
            ChatColor.YELLOW + "Daily requirement: "
                + ChatColor.WHITE
                + formatTime(requiredSeconds)
                + " (" + requiredSeconds + " seconds)"
      );

        sender.sendMessage(
                ChatColor.YELLOW + "AFK timeout: "
                        + ChatColor.WHITE + "5 minutes"
        );

        sender.sendMessage(
                ChatColor.YELLOW + "Author: "
                        + ChatColor.WHITE + "Kz1eu"
        );

        sender.sendMessage(
                ChatColor.GRAY
                        + "Use /kzdaily version for version details."
        );
    }

    private void showVersion(CommandSender sender) {
        sender.sendMessage(
                ChatColor.GOLD + "" + ChatColor.BOLD + "KzDaily"
                        + ChatColor.GRAY + " — Version Information"
        );

        sender.sendMessage(
                ChatColor.YELLOW + "Version: "
                        + ChatColor.WHITE
                        + plugin.getDescription().getVersion()
        );

        sender.sendMessage(
                ChatColor.YELLOW + "Author: "
                        + ChatColor.WHITE + "Kz1eu"
        );
    }

    private void showTime(CommandSender sender, Player target) {
        long todaySeconds =
                tracker.getTodaySeconds(target.getUniqueId());

        sender.sendMessage(
                ChatColor.GOLD + "KzDaily "
                        + ChatColor.GRAY + "— "
                        + ChatColor.WHITE + target.getName()
        );

        sender.sendMessage(
                ChatColor.GRAY + "Eligible time today: "
                        + ChatColor.GREEN + formatTime(todaySeconds)
        );

        long requiredSeconds = getRequiredDailySeconds();
        boolean qualified = todaySeconds >= requiredSeconds;

        sender.sendMessage(
              ChatColor.GRAY + "Daily qualification: "
                + (qualified
                ? ChatColor.GREEN
                + "Qualified (" + formatTime(requiredSeconds)
                + " minimum)"
                : ChatColor.YELLOW
                + "Not yet qualified ("
                + formatTime(requiredSeconds)
                + " minimum)")
    );
    }

    private long getRequiredDailySeconds() {
    long requiredMinutes = Math.max(
            1,
            plugin.getConfig().getLong(
                    "required-daily-minutes",
                    10
            )
    );

    return requiredMinutes * 60L;
}

    private String formatTime(long seconds) {
        long hours = seconds / 3600;
        long minutes = (seconds % 3600) / 60;
        long remainingSeconds = seconds % 60;

        if (hours > 0) {
            return hours + "h " + minutes + "m "
                    + remainingSeconds + "s";
        }

        if (minutes > 0) {
            return minutes + "m " + remainingSeconds + "s";
        }

        return remainingSeconds + "s";
    }

    @Override
    public List<String> onTabComplete(
            CommandSender sender,
            Command command,
            String alias,
            String[] args
    ) {
        List<String> suggestions = new ArrayList<>();

        if (args.length == 1) {
            suggestions.add("info");
            suggestions.add("version");
            suggestions.add("time");

            if (sender.hasPermission("kzdaily.admin")) {
                suggestions.add("stats");
            }

            String input = args[0].toLowerCase(Locale.ROOT);

            return suggestions.stream()
                    .filter(s -> s.startsWith(input))
                    .toList();
        }

        if (args.length == 2
                && args[0].equalsIgnoreCase("stats")
                && sender.hasPermission("kzdaily.admin")) {

            String input = args[1].toLowerCase(Locale.ROOT);

            for (Player player : Bukkit.getOnlinePlayers()) {
                if (player.getName().toLowerCase(Locale.ROOT)
                        .startsWith(input)) {
                    suggestions.add(player.getName());
                }
            }
        }

        return suggestions;
    }
}
