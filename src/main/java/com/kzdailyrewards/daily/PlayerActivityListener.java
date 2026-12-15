package com.kzdailyrewards.daily;

import com.kzdailyrewards.integration.BMCGuildsHook;
import com.kzdailyrewards.rewards.RewardsManager;
import io.papermc.paper.event.player.AsyncChatEvent;
import org.bukkit.Location;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerGameModeChangeEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;

public final class PlayerActivityListener implements Listener {

    private final PlayerSessionTracker tracker;
    private final RewardsManager rewardsManager;
    private final BMCGuildsHook guildsHook;

    public PlayerActivityListener(
            PlayerSessionTracker tracker,
            RewardsManager rewardsManager,
            BMCGuildsHook guildsHook
    ) {
        this.tracker = tracker;
        this.rewardsManager = rewardsManager;
        this.guildsHook = guildsHook;
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        tracker.startSession(event.getPlayer());
        rewardsManager.syncPlayerOnJoinAsync(event.getPlayer());
        if (guildsHook != null) {
            guildsHook.warmPlayer(event.getPlayer().getUniqueId());
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        tracker.endSession(event.getPlayer().getUniqueId());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onMove(PlayerMoveEvent event) {
        Location from = event.getFrom();
        Location to = event.getTo();
        if (to == null) {
            return;
        }

        boolean changedPosition =
                Double.compare(from.getX(), to.getX()) != 0
                        || Double.compare(from.getY(), to.getY()) != 0
                        || Double.compare(from.getZ(), to.getZ()) != 0;

        if (changedPosition) {
            tracker.markActivity(event.getPlayer().getUniqueId());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onInteract(PlayerInteractEvent event) {
        tracker.markActivity(event.getPlayer().getUniqueId());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBreak(BlockBreakEvent event) {
        tracker.markActivity(event.getPlayer().getUniqueId());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent event) {
        tracker.markActivity(event.getPlayer().getUniqueId());
    }

    @EventHandler
    public void onChat(AsyncChatEvent event) {
        tracker.markActivity(event.getPlayer().getUniqueId());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onWorldChange(PlayerChangedWorldEvent event) {
        tracker.handleEnvironmentChange(event.getPlayer(), event.getPlayer().getGameMode());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onGameModeChange(PlayerGameModeChangeEvent event) {
        tracker.handleEnvironmentChange(event.getPlayer(), event.getNewGameMode());
    }
}
