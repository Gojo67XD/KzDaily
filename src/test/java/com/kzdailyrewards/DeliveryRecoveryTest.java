package com.kzdailyrewards;

import com.kzdailyrewards.model.ActionStatus;
import com.kzdailyrewards.model.DeliveryAction;
import com.kzdailyrewards.model.DeliveryStatus;
import com.kzdailyrewards.model.RewardDelivery;
import com.kzdailyrewards.rewards.RewardService;
import com.kzdailyrewards.storage.DailyRewardsStore;
import com.kzdailyrewards.storage.QueueResult;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class DeliveryRecoveryTest {

    @Test
    void firstCommandSucceedsSecondFailsFirstActionIsNotRepeatedOnRetry(@TempDir Path dir) {
        Plugin plugin = TestHarness.createPluginProxy(dir, "del_partial.db", "srv-a");
        DailyRewardsStore store = new DailyRewardsStore(plugin);
        assertTrue(store.load());

        try {
            UUID alice = UUID.randomUUID();
            var executor = new TestHarness.RecordingActionExecutor();
            executor.onlinePlayers.add(alice);
            executor.failNextOrAlways("fail_cmd", RewardService.ActionOutcomeStatus.TEMPORARY_FAILURE, "Plugin timeout");

            RewardService service = TestHarness.newRewardService(plugin, store, executor);
            String deliveryId = alice + ":2026-12-16:day7";

            RewardService.DeliveryOutcome firstOutcome = service.enqueueAndDeliverTracked(
                    deliveryId, alice, "Alice", "streak", 7, "streak:day7", "Weekly",
                    List.of("@item:DIAMOND:2", "fail_cmd {player}", "say final"),
                    "msg", "", true, false
            );
            assertEquals(RewardService.DeliveryOutcome.RETRY_SCHEDULED, firstOutcome);

            RewardDelivery afterFirst = store.loadDelivery(deliveryId).orElseThrow();
            assertEquals(DeliveryStatus.PARTIALLY_DELIVERED, afterFirst.status());
            assertEquals(ActionStatus.COMPLETED, afterFirst.actions().get(0).status());
            assertEquals(ActionStatus.RETRY_PENDING, afterFirst.actions().get(1).status());
            assertEquals(ActionStatus.PENDING, afterFirst.actions().get(2).status());
            assertEquals(1, executor.countInvocations("@item:DIAMOND:2"));

            // Heal second command and force immediate retry readiness via admin recovery (or elapsed retry_at)
            executor.heal("fail_cmd");
            assertTrue(store.adminRecoverDelivery(deliveryId, "Console"));
            RewardService.DeliveryOutcome secondOutcome = service.deliverDeliveryById(deliveryId);
            assertEquals(RewardService.DeliveryOutcome.COMPLETED, secondOutcome);

            RewardDelivery completed = store.loadDelivery(deliveryId).orElseThrow();
            assertEquals(DeliveryStatus.COMPLETED, completed.status());
            assertTrue(completed.actions().stream().allMatch(a -> a.status() == ActionStatus.COMPLETED));
            // Action 0 must NOT be executed twice!
            assertEquals(1, executor.countInvocations("@item:DIAMOND:2"));
            assertEquals(2, executor.countInvocations("fail_cmd"));
            assertEquals(1, executor.countInvocations("say final"));

            // Completed deliveries cannot transition again or be re-claimed.
            assertFalse(DeliveryStatus.COMPLETED.canTransitionTo(DeliveryStatus.PENDING, true));
            assertFalse(DeliveryStatus.COMPLETED.canTransitionTo(DeliveryStatus.PROCESSING, true));
            assertFalse(store.adminRecoverDelivery(deliveryId, "Console"));
            assertEquals(RewardService.DeliveryOutcome.ALREADY_COMPLETED, service.deliverDeliveryById(deliveryId));
        } finally {
            store.close();
        }
    }

    @Test
    void crashMidMultiActionRewardAndExpiredLeaseRecoveredBySecondServer(@TempDir Path dir) throws Exception {
        String dbName = "del_crash.db";
        Plugin pluginA = TestHarness.createPluginProxy(dir, dbName, "srv-a");
        Plugin pluginB = TestHarness.createPluginProxy(dir, dbName, "srv-b");
        DailyRewardsStore storeA = new DailyRewardsStore(pluginA);
        DailyRewardsStore storeB = new DailyRewardsStore(pluginB);
        assertTrue(storeA.load());
        assertTrue(storeB.load());

        try {
            UUID alice = UUID.randomUUID();
            String deliveryId = alice + ":2026-12-16:day30";
            long now = System.currentTimeMillis();
            RewardDelivery delivery = new RewardDelivery(
                    deliveryId, alice, "Alice", "streak", 30, "streak:day30", "Monthly",
                    false, false, "", "", now, now, 0, 0L, DeliveryStatus.PENDING, "", 0L, 0L, "", 0L,
                    List.of(
                            DeliveryAction.create(deliveryId, 0, "cmd_one {player}"),
                            DeliveryAction.create(deliveryId, 1, "cmd_two {player}")
                    )
            );
            assertTrue(storeA.enqueueDelivery(delivery).isSuccess());

            // Server A claims delivery and finishes Action 0, then "crashes" without releasing lease.
            RewardDelivery claimedByA = storeA.tryClaimDelivery(deliveryId, 60_000L).orElseThrow();
            assertEquals(DeliveryStatus.PROCESSING, claimedByA.status());
            DeliveryAction done0 = claimedByA.actions().get(0).withOutcome(ActionStatus.COMPLETED, 1, now, now, "");
            assertTrue(storeA.updateDeliveryAction(deliveryId, claimedByA.fencingToken(), done0));

            // While lease is valid, Server B cannot claim it.
            assertTrue(storeB.tryClaimDelivery(deliveryId, 60_000L).isEmpty());

            // Simulate Server A lease expiration.
            try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dir.resolve(dbName).toAbsolutePath());
                 PreparedStatement expire = conn.prepareStatement(
                         "UPDATE kzdailyrewards_deliveries SET lease_expires_at = ? WHERE delivery_id = ?")) {
                expire.setLong(1, System.currentTimeMillis() - 5_000L);
                expire.setString(2, deliveryId);
                assertEquals(1, expire.executeUpdate());
            }

            // Server B recovers expired lease & finishes ONLY action 1 (action 0 stays untouched!).
            var executorB = new TestHarness.RecordingActionExecutor();
            executorB.onlinePlayers.add(alice);
            RewardService serviceB = TestHarness.newRewardService(pluginB, storeB, executorB);
            int recovered = serviceB.recoverPendingDeliveries();
            assertEquals(1, recovered);

            RewardDelivery finalState = storeB.loadDelivery(deliveryId).orElseThrow();
            assertEquals(DeliveryStatus.COMPLETED, finalState.status());
            assertEquals(0, executorB.countInvocations("cmd_one"));
            assertEquals(1, executorB.countInvocations("cmd_two"));
            assertTrue(storeB.getMetrics().getExpiredLeasesRecovered() >= 1L);

            // Stale Server A attempt to mark failed after B took over must be rejected by fencing_token!
            assertFalse(storeA.releaseDeliveryLease(deliveryId, claimedByA.fencingToken(), DeliveryStatus.FAILED, 1, 0L, "stale"));
        } finally {
            storeA.close();
            storeB.close();
        }
    }

    @Test
    void twoServersRaceToClaimSameDeliveryAndDuplicateEnqueueIsPrevented(@TempDir Path dir) throws Exception {
        String dbName = "del_race.db";
        Plugin pluginA = TestHarness.createPluginProxy(dir, dbName, "srv-a");
        Plugin pluginB = TestHarness.createPluginProxy(dir, dbName, "srv-b");
        DailyRewardsStore storeA = new DailyRewardsStore(pluginA);
        DailyRewardsStore storeB = new DailyRewardsStore(pluginB);
        assertTrue(storeA.load());
        assertTrue(storeB.load());

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            UUID bob = UUID.randomUUID();
            String deliveryId = bob + ":2026-12-16:day14";
            RewardDelivery delivery = new RewardDelivery(
                    deliveryId, bob, "Bob", "streak", 14, "streak:day14", "Two Weeks",
                    false, false, "", "", 1000L, 1000L, 0, 0L, DeliveryStatus.PENDING, "", 0L, 0L, "", 0L,
                    List.of(DeliveryAction.create(deliveryId, 0, "give Bob diamond 1"))
            );

            QueueResult first = storeA.enqueueDelivery(delivery);
            QueueResult dup = storeB.enqueueDelivery(delivery);
            assertEquals(QueueResult.Status.SUCCESS, first.status());
            assertEquals(QueueResult.Status.ALREADY_EXISTS, dup.status());

            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch start = new CountDownLatch(1);
            Future<Optional<RewardDelivery>> fA = pool.submit(() -> {
                ready.countDown();
                start.await();
                return storeA.tryClaimDelivery(deliveryId, 60_000L);
            });
            Future<Optional<RewardDelivery>> fB = pool.submit(() -> {
                ready.countDown();
                start.await();
                return storeB.tryClaimDelivery(deliveryId, 60_000L);
            });

            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();

            int wins = (fA.get(5, TimeUnit.SECONDS).isPresent() ? 1 : 0)
                    + (fB.get(5, TimeUnit.SECONDS).isPresent() ? 1 : 0);
            assertEquals(1, wins);
        } finally {
            pool.shutdownNow();
            storeA.close();
            storeB.close();
        }
    }

    @Test
    void retryExhaustionMovesToFailedDeadLetterAndCancelAuditsCleanly(@TempDir Path dir) {
        Plugin plugin = TestHarness.createPluginProxy(dir, "del_exhaust.db", "srv-a");
        DailyRewardsStore store = new DailyRewardsStore(plugin);
        assertTrue(store.load());

        try {
            UUID carol = UUID.randomUUID();
            var executor = new TestHarness.RecordingActionExecutor();
            executor.onlinePlayers.add(carol);
            executor.failNextOrAlways("bad_cmd", RewardService.ActionOutcomeStatus.TEMPORARY_FAILURE, "Transient fail");
            RewardService service = TestHarness.newRewardService(plugin, store, executor);

            String deliveryId = carol + ":2026-12-16:day3";
            assertEquals(RewardService.DeliveryOutcome.RETRY_SCHEDULED, service.enqueueAndDeliverTracked(
                    deliveryId, carol, "Carol", "streak", 3, "streak:day3", "Day 3",
                    List.of("bad_cmd {player}"), "", "", false, false
            ));
            // Force retry due without resetting attemptCount via direct next_retry_at=0 so attempt 2 & 3 exhaust max=3 -> FAILED
            try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + dir.resolve("del_exhaust.db").toAbsolutePath());
                 PreparedStatement ps = c.prepareStatement("UPDATE kzdailyrewards_deliveries SET next_retry_at = 0 WHERE delivery_id = ?")) {
                ps.setString(1, deliveryId);
                ps.executeUpdate();
                assertEquals(RewardService.DeliveryOutcome.RETRY_SCHEDULED, service.deliverDeliveryById(deliveryId));
                ps.executeUpdate();
                assertEquals(RewardService.DeliveryOutcome.FAILED_PERMANENT, service.deliverDeliveryById(deliveryId));
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
            assertEquals(DeliveryStatus.FAILED, store.loadDelivery(deliveryId).orElseThrow().status());

            // Verify dead-letter recovery FAILED -> RETRY_PENDING -> COMPLETED after healing
            assertTrue(store.adminRecoverDelivery(deliveryId, "Console"));
            executor.heal("bad_cmd");
            assertEquals(RewardService.DeliveryOutcome.COMPLETED, service.deliverDeliveryById(deliveryId));

            // Now test direct FAILED -> COMPLETED rejection & FAILED -> RETRY_PENDING requiring explicitRecovery
            assertFalse(DeliveryStatus.FAILED.canTransitionTo(DeliveryStatus.COMPLETED, false));
            assertFalse(DeliveryStatus.FAILED.canTransitionTo(DeliveryStatus.COMPLETED, true));
            assertFalse(DeliveryStatus.FAILED.canTransitionTo(DeliveryStatus.RETRY_PENDING, false));
            assertTrue(DeliveryStatus.FAILED.canTransitionTo(DeliveryStatus.RETRY_PENDING, true));

            // Test manual cancel preserves audit trail and prevents delivery when offline
            executor.onlinePlayers.remove(carol);
            String cancelId = carol + ":cancel:test";
            assertEquals(RewardService.DeliveryOutcome.PAUSED_OFFLINE, service.enqueueAndDeliverTracked(
                    cancelId, carol, "Carol", "streak", 1, "streak:day1", "Day 1",
                    List.of("say hi {player}"), "", "", true, false
            ));
            assertTrue(store.adminCancelDelivery(cancelId, "AdminBob", "Duplicate claim"));
            RewardDelivery cancelled = store.loadDelivery(cancelId).orElseThrow();
            assertEquals(DeliveryStatus.FAILED, cancelled.status());
            assertTrue(cancelled.lastError().contains("CANCELLED by AdminBob: Duplicate claim"));
            assertTrue(store.tryClaimDelivery(cancelId, 60_000L).isEmpty());
        } finally {
            store.close();
        }
    }
}
