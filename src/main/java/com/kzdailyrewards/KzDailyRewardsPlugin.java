package com.kzdailyrewards;

import com.kzdailyrewards.commands.DailyAdminCommand;
import com.kzdailyrewards.commands.DailyCommand;
import com.kzdailyrewards.daily.PlayerActivityListener;
import com.kzdailyrewards.daily.PlayerSessionTracker;
import com.kzdailyrewards.integration.BMCGuildsHook;
import com.kzdailyrewards.integration.EconomyHook;
import com.kzdailyrewards.integration.KzDailyRewardsExpansion;
import com.kzdailyrewards.integration.LuckPermsHook;
import com.kzdailyrewards.rewards.ReferralMilestoneListener;
import com.kzdailyrewards.rewards.RewardsManager;
import com.kzdailyrewards.storage.DailyRewardsStore;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.command.PluginCommand;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.Objects;
import java.util.concurrent.TimeUnit;

public final class KzDailyRewardsPlugin extends JavaPlugin {

    private DailyRewardsStore store;
    private PlayerSessionTracker tracker;
    private BMCGuildsHook guildsHook;
    private EconomyHook economyHook;
    private RewardsManager rewardsManager;
    private LuckPermsHook luckPermsHook;
    private ScheduledTask saveTask;

    @Override
    public void onEnable() {
        saveDefaultConfig();

        store = new DailyRewardsStore(this);
        if (!store.load()) {
            getLogger().severe("Failed to initialize KzDailyRewards storage. Disabling plugin.");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        tracker = new PlayerSessionTracker(this, store);
        guildsHook = new BMCGuildsHook(this);
        economyHook = new EconomyHook(getLogger());
        economyHook.hook(getServer());
        rewardsManager = new RewardsManager(this, store, tracker, guildsHook, economyHook);
        if (!rewardsManager.start()) {
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        luckPermsHook = new LuckPermsHook(this);
        if (luckPermsHook.register()) {
            getLogger().info("LuckPerms context calculator and permission module registered.");
        }

        if (getServer().getPluginManager().getPlugin("PlaceholderAPI") != null) {
            new KzDailyRewardsExpansion(this, "kzdailyrewards").register();
            new KzDailyRewardsExpansion(this, "kzdaily").register();
            new KzDailyRewardsExpansion(this, "kzrewards").register();
            getLogger().info("PlaceholderAPI expansions registered (kzdailyrewards, kzdaily, kzrewards).");
        }

        getServer().getPluginManager().registerEvents(
                new PlayerActivityListener(tracker, rewardsManager, guildsHook),
                this
        );

        if (getServer().getPluginManager().getPlugin("KibbelsReferals") != null) {
            getServer().getPluginManager().registerEvents(
                    new ReferralMilestoneListener(
                            this,
                            store,
                            rewardsManager.getRewardService(),
                            rewardsManager.getDiscordWebhook(),
                            rewardsManager::getRewardConfig
                    ),
                    this
            );
            getLogger().info("KibbelsReferals referral milestone listener registered.");
        }

        DailyCommand dailyCmd = new DailyCommand(this);
        PluginCommand daily = Objects.requireNonNull(
                getCommand("daily"),
                "daily command missing from plugin.yml"
        );
        daily.setExecutor(dailyCmd);
        daily.setTabCompleter(dailyCmd);

        DailyAdminCommand adminCmd = new DailyAdminCommand(this);
        PluginCommand dailyAdmin = Objects.requireNonNull(
                getCommand("dailyadmin"),
                "dailyadmin command missing from plugin.yml"
        );
        dailyAdmin.setExecutor(adminCmd);
        dailyAdmin.setTabCompleter(adminCmd);

        for (Player player : getServer().getOnlinePlayers()) {
            guildsHook.warmPlayer(player.getUniqueId());
            player.getScheduler().run(
                    this,
                    task -> {
                        tracker.startSession(player);
                        rewardsManager.deliverQueuedRewards(player);
                    },
                    null
            );
        }

        rescheduleSaveTask();

        getLogger().info(
                "KzDailyRewards v" + getPluginMeta().getVersion()
                        + " enabled on " + getServer().getName() + "."
        );
    }

    public void rescheduleSaveTask() {
        if (saveTask != null) {
            saveTask.cancel();
            saveTask = null;
        }
        long saveInterval = Math.max(10L, getConfig().getLong("processing.auto-save-interval-seconds", 60L));
        saveTask = getServer().getAsyncScheduler().runAtFixedRate(
                this,
                task -> store.save(),
                saveInterval,
                saveInterval,
                TimeUnit.SECONDS
        );
    }

    @Override
    public void onDisable() {
        if (saveTask != null) {
            saveTask.cancel();
            saveTask = null;
        }

        if (luckPermsHook != null) {
            luckPermsHook.unregister();
        }

        if (tracker != null) {
            tracker.shutdown();
        }

        if (rewardsManager != null) {
            rewardsManager.shutdown();
        }

        if (store != null) {
            store.save();
            store.close();
        }

        getLogger().info("KzDailyRewards disabled.");
    }

    public DailyRewardsStore getStore() {
        return store;
    }

    public PlayerSessionTracker getTracker() {
        return tracker;
    }

    public RewardsManager getRewardsManager() {
        return rewardsManager;
    }

    public LuckPermsHook getLuckPermsHook() {
        return luckPermsHook;
    }

    public BMCGuildsHook getGuildsHook() {
        return guildsHook;
    }
}
