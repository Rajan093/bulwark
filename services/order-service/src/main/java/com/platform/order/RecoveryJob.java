package com.platform.order;

import com.platform.order.OrderRepository.Order;
import com.platform.order.saga.SagaOrchestrator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * The safety net that makes the saga survive crashes and outages. Because every saga step is idempotent,
 * "recovery" is nothing clever: run the same steps again.
 */
@Component
public class RecoveryJob {
    private static final Logger log = LoggerFactory.getLogger(RecoveryJob.class);
    private final OrderRepository repo;
    private final SagaOrchestrator saga;
    private final OrderService orders;
    private final boolean enabled;
    private final long staleSeconds;
    private final int maxAttempts;

    public RecoveryJob(OrderRepository repo, SagaOrchestrator saga, OrderService orders,
                       @Value("${app.recovery.enabled}") boolean enabled,
                       @Value("${app.recovery.stale-after-seconds}") long staleSeconds,
                       @Value("${app.recovery.max-attempts}") int maxAttempts) {
        this.repo = repo; this.saga = saga; this.orders = orders; this.enabled = enabled; this.staleSeconds = staleSeconds; this.maxAttempts = maxAttempts;
    }

    @Scheduled(fixedDelayString = "${app.recovery.interval-ms}", initialDelayString = "${app.recovery.interval-ms}")
    public void scheduled() { if (enabled) recoverNow(); }

    public void recoverNow() {
        // 1. orders stuck mid-saga (crash, or commit step was unavailable): run the saga again
        for (String id : repo.claimStalePending(staleSeconds, maxAttempts, 20)) {
            try { saga.execute(id); } catch (RuntimeException e) { log.warn("re-drive of {} failed: {}", id, e.toString()); }
        }
        // 2. orders that never converged after max attempts: give up cleanly (refund if charged, release stock, FAILED)
        for (String id : repo.exhaustedPending(staleSeconds, maxAttempts, 20)) {
            try { Order o = repo.find(id).orElseThrow(); repo.log(id, "RECOVERY", "GAVE_UP", "max attempts reached"); saga.compensate(o, "SAGA_TIMED_OUT", true); }
            catch (RuntimeException e) { log.warn("give-up of {} failed: {}", id, e.toString()); }
        }
        // 3. failed orders whose refund could not be issued yet: keep trying until the money is back
        for (String id : repo.compensationPending(20)) {
            try { Order o = repo.find(id).orElseThrow(); saga.compensate(o, o.failureReason(), true); }
            catch (RuntimeException e) { log.warn("compensation retry of {} failed: {}", id, e.toString()); }
        }
        // 4. cancelled orders whose refund / restock was deferred
        for (String id : repo.cleanupPending(20)) {
            try { orders.finishCancellation(id); } catch (RuntimeException e) { log.warn("cancel cleanup of {} failed: {}", id, e.toString()); }
        }
    }
}
