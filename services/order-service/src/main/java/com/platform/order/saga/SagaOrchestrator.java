package com.platform.order.saga;

import com.platform.order.OrderRepository;
import com.platform.order.OrderRepository.Order;
import com.platform.order.client.InventoryClient;
import com.platform.order.client.PaymentClient;
import com.platform.order.client.TransientDownstreamException;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.Map;
import java.util.Optional;

/**
 * Order placement saga, ORCHESTRATED: this class drives every step and decides the compensation.
 *
 *   reserve inventory -> charge payment -> commit inventory -> CONFIRMED
 *        failure at any step => undo what already happened, in reverse, then FAILED.
 *
 * KEY PROPERTY: every step is idempotent (reserve per order, charge per "pay-<orderId>" key, commit, release),
 * so "recover from a crash" is simply "run execute() again". There is no separate recovery logic to get wrong.
 */
@Component
public class SagaOrchestrator {
    private final OrderRepository repo;
    private final InventoryClient inventory;
    private final PaymentClient payments;
    private final MeterRegistry metrics;

    public SagaOrchestrator(OrderRepository repo, InventoryClient inventory, PaymentClient payments, MeterRegistry metrics) {
        this.repo = repo; this.inventory = inventory; this.payments = payments; this.metrics = metrics;
    }

    public Order execute(String orderId) {
        Order o = repo.find(orderId).orElseThrow();
        if (!"PENDING".equals(o.status())) return o;           // already finished: replay is a no-op

        // ---- step 1: reserve inventory ------------------------------------------------------------------------
        InventoryClient.ReserveResult rr;
        try {
            rr = inventory.reserve(orderId, o.items());
        } catch (RuntimeException e) {
            if (!isTransient(e)) throw e;
            repo.log(orderId, "RESERVE_INVENTORY", "UNAVAILABLE", e.getMessage());
            return compensate(o, "INVENTORY_UNAVAILABLE", false);    // the call may have landed before timing out: release is safe either way
        }
        if (!rr.ok()) {
            String reason = "INSUFFICIENT_STOCK".equals(rr.reason()) ? "OUT_OF_STOCK:" + rr.productId() : rr.reason();
            repo.log(orderId, "RESERVE_INVENTORY", "REJECTED", reason);
            // On the FIRST run a rejected reserve means nothing else happened yet, so there is nothing to undo.
            // On a RE-RUN (recovery) that is false: the customer may already have been charged in an earlier attempt
            // (found by the load test: a hold expired while the order waited, the re-run's reserve was refused, and the
            // order was marked FAILED with the money still taken). So if a charge was ever attempted, void it.
            return mayHaveBeenCharged(o) ? compensate(o, reason, true) : fail(o, reason);
        }
        repo.log(orderId, "RESERVE_INVENTORY", "OK", null);

        // ---- step 2: charge payment ---------------------------------------------------------------------------
        PaymentClient.ChargeResult cr;
        try {
            cr = payments.charge(orderId, o.total());
        } catch (RuntimeException e) {
            if (!isTransient(e)) throw e;
            repo.log(orderId, "CHARGE_PAYMENT", "UNAVAILABLE", e.getMessage());
            return compensate(o, "PAYMENT_UNAVAILABLE", true);       // outcome unknown: the charge may have gone through
        }
        if (cr == PaymentClient.ChargeResult.DECLINED) {
            repo.log(orderId, "CHARGE_PAYMENT", "DECLINED", null);
            return compensate(o, "PAYMENT_DECLINED", false);          // a decline means no money moved
        }
        repo.log(orderId, "CHARGE_PAYMENT", "OK", null);

        // ---- step 3: make the inventory hold permanent --------------------------------------------------------
        boolean committed;
        try {
            committed = inventory.commit(orderId);
        } catch (RuntimeException e) {
            if (!isTransient(e)) throw e;
            repo.log(orderId, "COMMIT_INVENTORY", "UNAVAILABLE_WILL_RETRY", e.getMessage());
            return repo.find(orderId).orElseThrow();                  // money is taken; stay PENDING and let recovery re-drive
        }
        if (!committed) {
            repo.log(orderId, "COMMIT_INVENTORY", "RESERVATION_LOST", "hold expired before commit");
            return compensate(o, "RESERVATION_LOST", true);           // we hold the customer's money for stock we no longer hold: refund
        }
        repo.log(orderId, "COMMIT_INVENTORY", "OK", null);

        if (repo.transition(orderId, "PENDING", "CONFIRMED", null, "OrderConfirmed", Map.of("total", o.total()))) {
            repo.log(orderId, "CONFIRM_ORDER", "OK", null);
            metrics.counter("orders.saga", "result", "confirmed").increment();
        }
        return repo.find(orderId).orElseThrow();
    }

    /**
     * Undo, in reverse order: void a possible charge, release the stock, then mark FAILED.
     * If the money cannot be returned right now we do NOT pretend the order failed cleanly: it parks in
     * COMPENSATION_PENDING and the recovery job keeps retrying until the refund goes through.
     */
    public Order compensate(Order o, String reason, boolean voidPayment) {
        String id = o.id();
        if (voidPayment) {
            try {
                String r = voidIfCharged(id);
                repo.log(id, "VOID_PAYMENT", "OK", r);
            } catch (RuntimeException e) {
                repo.log(id, "VOID_PAYMENT", "FAILED_WILL_RETRY", e.getMessage());
                repo.transition(id, o.status(), "COMPENSATION_PENDING", reason, null, null);
                metrics.counter("orders.saga", "result", "compensation_pending").increment();
                return repo.find(id).orElseThrow();
            }
        }
        try {
            inventory.release(id);
            repo.log(id, "RELEASE_INVENTORY", "OK", null);
        } catch (RuntimeException e) {
            repo.log(id, "RELEASE_INVENTORY", "DEFERRED_TO_TTL_EXPIRY", e.getMessage());   // inventory's 5-minute TTL returns the stock
        }
        return fail(o, reason);
    }

    /** True if any earlier attempt of this saga reached the payment step (it may or may not have moved money). */
    private boolean mayHaveBeenCharged(Order o) {
        return o.sagaAttempts() > 0 || repo.sagaLog(o.id()).stream().anyMatch(s -> "CHARGE_PAYMENT".equals(s.step()));
    }

    private Order fail(Order o, String reason) {
        if (repo.transition(o.id(), o.status(), "FAILED", reason, "OrderFailed", Map.of("reason", reason)))
            metrics.counter("orders.saga", "result", "failed").increment();
        return repo.find(o.id()).orElseThrow();
    }

    /** Refund the customer in full if (and only if) a charge exists. Safe to call repeatedly. */
    private String voidIfCharged(String orderId) {
        Optional<Map<String, Object>> p = payments.payment(orderId);
        if (p.isEmpty()) return "no charge existed";
        BigDecimal amount = new BigDecimal(String.valueOf(p.get().get("amount")));
        BigDecimal refunded = new BigDecimal(String.valueOf(p.get().get("refunded_amount")));
        BigDecimal remaining = amount.subtract(refunded);
        if (remaining.signum() <= 0) return "already refunded";
        PaymentClient.RefundResult r = payments.refund(orderId, remaining, "order failed: automatic void", "void-" + orderId);
        if (!r.ok()) throw new IllegalStateException("void refund rejected: " + r.error());
        return "refunded " + remaining;
    }

    public static boolean isTransient(Throwable e) {
        return e instanceof TransientDownstreamException || e instanceof CallNotPermittedException;
    }
}
