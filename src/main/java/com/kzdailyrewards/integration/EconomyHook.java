package com.kzdailyrewards.integration;

import net.milkbowl.vault.economy.Economy;
import net.milkbowl.vault.economy.EconomyResponse;
import org.bukkit.OfflinePlayer;
import org.bukkit.Server;
import org.bukkit.plugin.RegisteredServiceProvider;

import java.util.logging.Logger;

public final class EconomyHook {

    private final Logger logger;
    private Economy economy;

    public EconomyHook(Logger logger) {
        this.logger = logger;
    }

    public void hook(Server server) {
        this.economy = null;
        if (server.getPluginManager().getPlugin("Vault") != null) {
            RegisteredServiceProvider<Economy> registration =
                    server.getServicesManager().getRegistration(Economy.class);
            if (registration != null) {
                this.economy = registration.getProvider();
            }
        }
    }

    public boolean isEnabled() {
        return economy != null;
    }

    public boolean deposit(OfflinePlayer player, double amount) {
        if (economy == null || amount <= 0.0) {
            return false;
        }
        EconomyResponse response = economy.depositPlayer(player, amount);
        if (!response.transactionSuccess()) {
            logger.warning("Vault deposit failed for " + player.getUniqueId() + ": " + response.errorMessage);
            return false;
        }
        return true;
    }
}
