
package com.kzdaily;

import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import com.kzdaily.placeholder.KzDailyExpansion;

import java.util.concurrent.TimeUnit;

public final class KzDailyPlugin extends JavaPlugin {

    private DailyDataStore dataStore;
    private PlayerSessionTracker tracker;
    private ScheduledTask saveTask;
    private KzDailyAPI api;

    @Override
    public void onEnable() {
        saveDefaultConfig();

        dataStore = new DailyDataStore(this);
        if (!dataStore.load()) {
            getLogger().severe("Failed to initialize KzDaily storage. Disabling plugin.");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        tracker = new PlayerSessionTracker(this, dataStore);
        api = new KzDailyAPI(this);
        if (getServer().getPluginManager().getPlugin("PlaceholderAPI") != null) {
    new KzDailyExpansion(this, api).register();
    getLogger().info("KzDaily PlaceholderAPI expansion registered.");
} else {
    getLogger().info("PlaceholderAPI not found. Placeholders are disabled.");
}

        getServer().getPluginManager().registerEvents(
                new PlayerActivityListener(tracker),
                this
        );

        if (getCommand("kzdaily") == null) {
            getLogger().severe(
                    "Command 'kzdaily' is missing from plugin.yml!"
            );
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        KzDailyCommand dailyCommand =
        new KzDailyCommand(tracker, dataStore);

getCommand("kzdaily").setExecutor(dailyCommand);
getCommand("kzdaily").setTabCompleter(dailyCommand);

        // Start sessions for players already online.
        for (Player player : getServer().getOnlinePlayers()) {
            player.getScheduler().run(
                    this,
                    task -> tracker.startSession(player),
                    null
            );
        }

        // Save player data every 60 seconds.
        saveTask = getServer().getAsyncScheduler().runAtFixedRate(
                this,
                task -> dataStore.save(),
                60,
                60,
                TimeUnit.SECONDS
        );

        getLogger().info("KzDaily tracking engine enabled.");
    }

    @Override
    public void onDisable() {
        // Stop future periodic saves first.
        if (saveTask != null) {
            saveTask.cancel();
            saveTask = null;
        }

        // Account for each player's final eligible time.
        if (tracker != null) {
            tracker.shutdown();
        }

        // Persist the final data.
        if (dataStore != null) {
            dataStore.save();
            dataStore.close();
        }

        getLogger().info("KzDaily tracking engine disabled.");
    }

    public PlayerSessionTracker getTracker() {
        return tracker;
    }

    public DailyDataStore getDataStore() {
        return dataStore;
    }

    public KzDailyAPI getApi() {
    return api;
    }
}
