package com.kzdailyrewards.rewards;

import java.util.concurrent.atomic.LongAdder;

/**
 * Thread-safe operational metrics for deliveries, leases, guild distributions, and queue persistence.
 */
public final class DeliveryMetrics {

    private final LongAdder deliveriesCreated = new LongAdder();
    private final LongAdder deliveriesCompleted = new LongAdder();
    private final LongAdder deliveriesFailed = new LongAdder();
    private final LongAdder deliveryRetries = new LongAdder();
    private final LongAdder totalDeliveryLatencyMillis = new LongAdder();
    private final LongAdder completedLatencySamples = new LongAdder();
    private final LongAdder expiredLeasesRecovered = new LongAdder();
    private final LongAdder completedGuildDistributions = new LongAdder();
    private final LongAdder partiallyFailedGuildDistributions = new LongAdder();
    private final LongAdder queuePersistenceErrors = new LongAdder();
    private final LongAdder duplicateEnqueueHits = new LongAdder();
    private final LongAdder claimLocksCleaned = new LongAdder();
    private final LongAdder webhookFailures = new LongAdder();

    public void recordDeliveryCreated() {
        deliveriesCreated.increment();
    }

    public void recordDeliveryCompleted(long latencyMillis) {
        deliveriesCompleted.increment();
        if (latencyMillis >= 0L) {
            totalDeliveryLatencyMillis.add(latencyMillis);
            completedLatencySamples.increment();
        }
    }

    public void recordDeliveryFailed() {
        deliveriesFailed.increment();
    }

    public void recordDeliveryRetry() {
        deliveryRetries.increment();
    }

    public void recordExpiredLeaseRecovered() {
        expiredLeasesRecovered.increment();
    }

    public void recordGuildDistributionCompleted() {
        completedGuildDistributions.increment();
    }

    public void recordGuildDistributionPartialFailure() {
        partiallyFailedGuildDistributions.increment();
    }

    public void recordQueuePersistenceError() {
        queuePersistenceErrors.increment();
    }

    public void recordDuplicateEnqueueHit() {
        duplicateEnqueueHits.increment();
    }

    public void recordClaimLocksCleaned(long count) {
        if (count > 0L) {
            claimLocksCleaned.add(count);
        }
    }

    public void recordWebhookFailure() {
        webhookFailures.increment();
    }

    public long getDeliveriesCreated() {
        return deliveriesCreated.sum();
    }

    public long getDeliveriesCompleted() {
        return deliveriesCompleted.sum();
    }

    public long getDeliveriesFailed() {
        return deliveriesFailed.sum();
    }

    public long getDeliveryRetries() {
        return deliveryRetries.sum();
    }

    public double getAverageDeliveryLatencyMillis() {
        long samples = completedLatencySamples.sum();
        return samples <= 0L ? 0.0 : ((double) totalDeliveryLatencyMillis.sum() / samples);
    }

    public long getExpiredLeasesRecovered() {
        return expiredLeasesRecovered.sum();
    }

    public long getCompletedGuildDistributions() {
        return completedGuildDistributions.sum();
    }

    public long getPartiallyFailedGuildDistributions() {
        return partiallyFailedGuildDistributions.sum();
    }

    public long getQueuePersistenceErrors() {
        return queuePersistenceErrors.sum();
    }

    public long getDuplicateEnqueueHits() {
        return duplicateEnqueueHits.sum();
    }

    public long getClaimLocksCleaned() {
        return claimLocksCleaned.sum();
    }

    public long getWebhookFailures() {
        return webhookFailures.sum();
    }
}
