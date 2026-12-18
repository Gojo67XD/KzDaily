package com.kzdailyrewards.storage;

import com.kzdailyrewards.model.DeliveryAction;
import com.kzdailyrewards.model.DeliveryStatus;
import com.kzdailyrewards.model.DistributionStatus;
import com.kzdailyrewards.model.GuildDistribution;
import com.kzdailyrewards.model.GuildGlobalAction;
import com.kzdailyrewards.model.GuildRecord;
import com.kzdailyrewards.model.GuildRecipientDelivery;
import com.kzdailyrewards.model.PlayerRecord;
import com.kzdailyrewards.model.PluginState;
import com.kzdailyrewards.model.QueuedReward;
import com.kzdailyrewards.model.RewardDelivery;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

public interface DailyRewardsBackend {

    LockingCapability getLockingCapability();

    void init() throws Exception;

    PluginState load() throws Exception;

    Optional<PlayerRecord> loadPlayer(UUID uuid) throws Exception;

    Optional<PlayerRecord> findPlayerByName(String name) throws Exception;

    Optional<GuildRecord> loadGuild(long guildId) throws Exception;

    void save(PluginState state) throws Exception;

    void savePlayer(PlayerRecord record, PluginState metaSource) throws Exception;

    void saveGuild(GuildRecord record) throws Exception;

    boolean saveGuildWithFencing(GuildRecord record, LeaseResult lease) throws Exception;

    boolean tryClaimLock(String lockKey, String ownerServer) throws Exception;

    boolean tryAcquireLease(String leaseKey, String ownerServer, long ttlMillis) throws Exception;

    LeaseResult tryAcquireLeaseResult(String leaseKey, String ownerServer, long ttlMillis) throws Exception;

    boolean renewLease(LeaseResult lease, long ttlMillis) throws Exception;

    boolean validateLease(LeaseResult lease) throws Exception;

    boolean releaseLease(LeaseResult lease) throws Exception;

    boolean completeLease(LeaseResult lease) throws Exception;

    void releaseLease(String leaseKey, String ownerServer) throws Exception;

    void deleteClaimLock(String lockKey) throws Exception;

    long cleanupClaimLocks(long completedBeforeMillis, long expiredBeforeMillis) throws Exception;

    boolean tryConsumeQueuedReward(UUID uuid, String claimId) throws Exception;

    QueueResult enqueueQueuedReward(UUID uuid, String playerName, QueuedReward reward) throws Exception;

    QueueResult enqueueDelivery(RewardDelivery delivery) throws Exception;

    Optional<RewardDelivery> loadDelivery(String deliveryId) throws Exception;

    List<RewardDelivery> findDeliveriesForPlayer(UUID playerUuid, Set<DeliveryStatus> statuses) throws Exception;

    List<RewardDelivery> findRecoverableDeliveries(long nowMillis, int limit) throws Exception;

    Optional<RewardDelivery> tryClaimDelivery(String deliveryId, String serverId, long leaseDurationMillis) throws Exception;

    boolean updateDeliveryAction(String deliveryId, long expectedFencingToken, DeliveryAction action) throws Exception;

    boolean updateDeliveryState(
            String deliveryId,
            long expectedFencingToken,
            DeliveryStatus expectedCurrent,
            DeliveryStatus nextStatus,
            int attemptCount,
            long nextRetryAt,
            String processingServer,
            long leaseExpiresAt,
            String lastError,
            long completedAt
    ) throws Exception;

    boolean releaseDeliveryLease(
            String deliveryId,
            String serverId,
            long expectedFencingToken,
            DeliveryStatus nextStatus,
            int attemptCount,
            long nextRetryAt,
            String lastError
    ) throws Exception;

    boolean adminRecoverDelivery(String deliveryId, String operator) throws Exception;

    boolean adminCancelDelivery(String deliveryId, String operator, String reason) throws Exception;

    Map<DeliveryStatus, Long> countDeliveriesByStatus() throws Exception;

    boolean hasIdempotencyKey(String key) throws Exception;

    boolean tryRecordIdempotencyKey(String key, String category) throws Exception;

    QueueResult createGuildDistribution(GuildDistribution distribution) throws Exception;

    Optional<GuildDistribution> loadGuildDistribution(String distributionId) throws Exception;

    List<GuildDistribution> findGuildDistributions(long guildId, Set<DistributionStatus> statuses) throws Exception;

    List<GuildDistribution> findIncompleteGuildDistributions(int limit) throws Exception;

    boolean updateGuildRecipient(GuildRecipientDelivery recipient) throws Exception;

    boolean updateGuildGlobalAction(GuildGlobalAction action) throws Exception;

    boolean finalizeGuildDistribution(GuildDistribution distribution, GuildRecord guildRecord, boolean incrementRewardsGranted) throws Exception;

    void close();
}
