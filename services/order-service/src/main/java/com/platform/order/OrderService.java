package com.platform.order;

import com.platform.order.Errors.*;
import com.platform.order.OrderRepository.*;
import com.platform.order.client.InventoryClient;
import com.platform.order.client.PaymentClient;
import com.platform.order.saga.SagaOrchestrator;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

@Service
public class OrderService {
    public record ItemRequest(String productId, int quantity) {}

    private final OrderRepository repo;
    private final SagaOrchestrator saga;
    private final PaymentClient payments;
    private final InventoryClient inventory;
    private final int returnWindowDays;

    public OrderService(OrderRepository repo, SagaOrchestrator saga, PaymentClient payments, InventoryClient inventory,
                        @Value("${app.return-window-days}") int returnWindowDays) {
        this.repo = repo; this.saga = saga; this.payments = payments; this.inventory = inventory; this.returnWindowDays = returnWindowDays;
    }

    // ------------------------------------------------------------------ place

    public Order place(Actor actor, String clientKey, List<ItemRequest> requested) {
        if (requested == null || requested.isEmpty()) throw new BadRequestException("an order needs at least one item");
        if (clientKey != null) {
            Optional<Order> existing = repo.findByClientKey(actor.userId(), clientKey);
            if (existing.isPresent()) return existing.get();               // client retried POST /orders: same order, no duplicate
        }
        Map<String, Integer> merged = new TreeMap<>();
        for (ItemRequest r : requested) {
            if (r.quantity() < 1 || r.quantity() > 100) throw new BadRequestException("quantity must be 1-100");
            merged.merge(r.productId(), r.quantity(), Integer::sum);
        }
        Map<String, BigDecimal> prices = repo.prices(merged.keySet());      // prices come from OUR catalog, never from the client
        List<Item> items = new ArrayList<>();
        BigDecimal total = BigDecimal.ZERO;
        for (var e : merged.entrySet()) {
            BigDecimal price = prices.get(e.getKey());
            if (price == null) throw new BadRequestException("unknown product " + e.getKey());
            items.add(new Item(e.getKey(), e.getValue(), price));
            total = total.add(price.multiply(BigDecimal.valueOf(e.getValue())));
        }
        String id = "ord-" + UUID.randomUUID().toString().substring(0, 13);
        try {
            repo.insert(id, actor.userId(), clientKey, total, items);
        } catch (DuplicateKeyException race) {
            return repo.findByClientKey(actor.userId(), clientKey).orElseThrow();   // two identical POSTs raced; the other won
        }
        return saga.execute(id);
    }

    // ------------------------------------------------------------------ read (ownership enforced here, not in the controller)

    public Order get(Actor actor, String id) {
        Order o = repo.find(id).orElseThrow(() -> new NotFoundException("order not found"));
        if (!actor.admin() && !o.customerId().equals(actor.userId())) throw new NotFoundException("order not found");   // 404, not 403: do not reveal it exists
        return o;
    }

    public List<OrderRepository.SagaStep> sagaLog(String id) { return repo.sagaLog(id); }

    public List<Order> mine(Actor actor) { return repo.listForCustomer(actor.userId()); }

    // ------------------------------------------------------------------ cancel

    public Order cancel(Actor actor, String id) {
        Order o = get(actor, id);
        if ("CANCELLED".equals(o.status())) { tryFinishCancellation(id); return repo.find(id).orElseThrow(); }   // idempotent
        if (!"CONFIRMED".equals(o.status()))
            throw new PolicyViolation("NOT_CANCELLABLE", "an order can only be cancelled before it ships; this one is " + o.status());
        if (!repo.cancel(id)) throw new PolicyViolation("NOT_CANCELLABLE", "the order changed state while cancelling (it may have just shipped)");
        repo.log(id, "CANCEL_ORDER", "OK", "cancelled by " + actor.userId());
        tryFinishCancellation(id);
        return repo.find(id).orElseThrow();
    }

    private void tryFinishCancellation(String id) {
        try { finishCancellation(id); }
        catch (RuntimeException e) {
            if (!SagaOrchestrator.isTransient(e)) throw e;
            repo.log(id, "CANCEL_CLEANUP", "DEFERRED", e.getMessage());     // order IS cancelled; refund/restock will be completed by recovery
        }
    }

    /** Refund + restock for a cancelled order. Idempotent; called inline and again by the recovery job until it sticks. */
    public void finishCancellation(String id) {
        Order o = repo.find(id).orElseThrow();
        if (!"CANCELLED".equals(o.status()) || !o.cleanupPending()) return;
        PaymentClient.RefundResult r = payments.refund(id, o.total(), "order cancelled", "cancel-" + id);
        if (!r.ok() && !"REFUND_EXCEEDS_CHARGE".equals(r.error()))
            throw new IllegalStateException("cancel refund rejected: " + r.error());
        repo.log(id, "REFUND_PAYMENT", "OK", o.total().toPlainString());
        inventory.release(id);
        repo.log(id, "RESTOCK_INVENTORY", "OK", null);
        repo.clearCleanup(id);
        repo.publishEvent(id, "RefundIssued", Map.of("amount", o.total(), "reason", "order cancelled"));
    }

    // ------------------------------------------------------------------ refund after delivery

    public Map<String, Object> refund(Actor actor, String id, BigDecimal amount, String reason, String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) throw new BadRequestException("Idempotency-Key header is required for refunds");
        if (amount == null || amount.signum() <= 0) throw new BadRequestException("amount must be positive");
        Order o = get(actor, id);
        if (!"DELIVERED".equals(o.status()))
            throw new PolicyViolation("NOT_DELIVERED", "only delivered orders can be refunded; this one is " + o.status() + (("CONFIRMED".equals(o.status())) ? " (cancel it instead)" : ""));
        if (o.deliveredAt() == null || Duration.between(o.deliveredAt(), Instant.now()).toDays() > returnWindowDays)
            throw new PolicyViolation("RETURN_WINDOW_EXPIRED", "refunds are only possible within " + returnWindowDays + " days of delivery");
        if (amount.compareTo(o.total()) > 0)
            throw new PolicyViolation("REFUND_EXCEEDS_ORDER_TOTAL", "refund " + amount + " is more than the order total " + o.total());

        PaymentClient.RefundResult r;
        try { r = payments.refund(id, amount, reason, idempotencyKey); }
        catch (RuntimeException e) {
            if (SagaOrchestrator.isTransient(e)) throw new ServiceUnavailableException("payments are unavailable right now; nothing was refunded, please retry");
            throw e;
        }
        if (!r.ok()) throw new PolicyViolation(r.error(), "the payment service rejected the refund: " + r.error());
        if ("REFUNDED".equals(r.status())) repo.transition(id, "DELIVERED", "REFUNDED", null, null, null);
        repo.publishEvent(id, "RefundIssued", Map.of("amount", amount, "reason", reason == null ? "" : reason));
        repo.log(id, "REFUND_PAYMENT", "OK", amount.toPlainString());
        return Map.of("orderId", id, "refunded", amount, "orderStatus", "REFUNDED".equals(r.status()) ? "REFUNDED" : "DELIVERED", "paymentStatus", r.status());
    }

    // ------------------------------------------------------------------ admin lifecycle (stand-ins for a warehouse / carrier)

    public Order ship(String id) {
        if (!repo.transition(id, "CONFIRMED", "SHIPPED", null, "OrderShipped", Map.of()))
            throw new PolicyViolation("NOT_SHIPPABLE", "only CONFIRMED orders can be shipped");
        return repo.find(id).orElseThrow();
    }

    /** {@code daysAgo} backdates the delivery so demos and evals can create "an order delivered 3 months ago". */
    public Order deliver(String id, int daysAgo) {
        if (!repo.markDelivered(id, Math.max(0, daysAgo)))
            throw new PolicyViolation("NOT_DELIVERABLE", "only SHIPPED orders can be delivered");
        return repo.find(id).orElseThrow();
    }
}
