package com.kzdailyrewards.integration;

import net.milkbowl.vault.economy.Economy;
import net.milkbowl.vault.economy.EconomyResponse;
import org.bukkit.OfflinePlayer;
import org.bukkit.Server;
import org.bukkit.plugin.RegisteredServiceProvider;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;

public final class EconomyHook {

    private final Logger logger;
    private volatile Economy economy;
    private final Set<String> completedIdempotencyKeys = ConcurrentHashMap.newKeySet();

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
        return deposit(player, amount, null);
    }

    /**
     * Executes a Vault economy deposit keyed by an optional transaction idempotency key.
     */
    public boolean deposit(OfflinePlayer player, double amount, String idempotencyKey) {
        if (economy == null || amount <= 0.0) {
            return false;
        }
        if (idempotencyKey != null && !idempotencyKey.isBlank() && completedIdempotencyKeys.contains(idempotencyKey)) {
            return true;
        }
        EconomyResponse response = economy.depositPlayer(player, amount);
        if (!response.transactionSuccess()) {
            logger.warning("Vault deposit failed for " + player.getUniqueId()
                    + (idempotencyKey != null ? " (tx=" + idempotencyKey + ")" : "")
                    + ": " + response.errorMessage);
            return false;
        }
        if (idempotencyKey != null && !idempotencyKey.isBlank()) {
            completedIdempotencyKeys.add(idempotencyKey);
        }
        return true;
    }
}
