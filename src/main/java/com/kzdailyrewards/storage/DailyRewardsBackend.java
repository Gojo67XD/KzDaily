package com.kzdailyrewards.storage;

import com.kzdailyrewards.model.GuildRecord;
import com.kzdailyrewards.model.PlayerRecord;
import com.kzdailyrewards.model.PluginState;
import com.kzdailyrewards.model.QueuedReward;

import java.util.Optional;
import java.util.UUID;

public interface DailyRewardsBackend {

    void init() throws Exception;

    PluginState load() throws Exception;

    Optional<PlayerRecord> loadPlayer(UUID uuid) throws Exception;

    Optional<PlayerRecord> findPlayerByName(String name) throws Exception;

    Optional<GuildRecord> loadGuild(long guildId) throws Exception;

    void save(PluginState state) throws Exception;

    void savePlayer(PlayerRecord record, PluginState metaSource) throws Exception;

    void saveGuild(GuildRecord record) throws Exception;

    boolean tryClaimLock(String lockKey, String ownerServer) throws Exception;

    boolean tryAcquireLease(String leaseKey, String ownerServer, long ttlMillis) throws Exception;

    void releaseLease(String leaseKey, String ownerServer) throws Exception;

    void deleteClaimLock(String lockKey) throws Exception;

    boolean tryConsumeQueuedReward(UUID uuid, String claimId) throws Exception;

    void enqueueQueuedReward(UUID uuid, String playerName, QueuedReward reward) throws Exception;

    void close();
}
