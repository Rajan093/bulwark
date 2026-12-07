package com.platform.order;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.*;

@Repository
public class OrderRepository {
    public record Item(String productId, int quantity, BigDecimal unitPrice) {}
    public record Order(String id, String customerId, String status, BigDecimal total, String currency,
                        String failureReason, Instant createdAt, Instant deliveredAt, int sagaAttempts,
                        boolean cleanupPending, List<Item> items) {}
    public record SagaStep(String step, String outcome, String detail, Instant at) {}

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final ObjectMapper mapper;

    public OrderRepository(JdbcTemplate jdbc, TransactionTemplate tx, ObjectMapper mapper) {
        this.jdbc = jdbc; this.tx = tx; this.mapper = mapper;
    }

    private static Instant ts(ResultSet rs, String col) throws SQLException {
        OffsetDateTime o = rs.getObject(col, OffsetDateTime.class);
        return o == null ? null : o.toInstant();
    }

    private final RowMapper<Order> orderMapper = (rs, i) -> new Order(
        rs.getString("id"), rs.getString("customer_id"), rs.getString("status"), rs.getBigDecimal("total_amount"),
        rs.getString("currency"), rs.getString("failure_reason"), ts(rs, "created_at"), ts(rs, "delivered_at"),
        rs.getInt("saga_attempts"), rs.getBoolean("cleanup_pending"), List.of());

    public Optional<Order> find(String id) {
        List<Order> r = jdbc.query("SELECT * FROM orders WHERE id = ?", orderMapper, id);
        return r.isEmpty() ? Optional.empty() : Optional.of(withItems(r.get(0)));
    }

    public Optional<Order> findByClientKey(String customerId, String key) {
        List<Order> r = jdbc.query("SELECT * FROM orders WHERE customer_id = ? AND client_key = ?", orderMapper, customerId, key);
        return r.isEmpty() ? Optional.empty() : Optional.of(withItems(r.get(0)));
    }

    public List<Order> listForCustomer(String customerId) {
        return jdbc.query("SELECT * FROM orders WHERE customer_id = ? ORDER BY created_at DESC LIMIT 100", orderMapper, customerId)
            .stream().map(this::withItems).toList();
    }

    private Order withItems(Order o) {
        List<Item> items = jdbc.query("SELECT product_id, quantity, unit_price FROM order_item WHERE order_id = ? ORDER BY product_id",
            (rs, i) -> new Item(rs.getString(1), rs.getInt(2), rs.getBigDecimal(3)), o.id());
        return new Order(o.id(), o.customerId(), o.status(), o.total(), o.currency(), o.failureReason(), o.createdAt(),
            o.deliveredAt(), o.sagaAttempts(), o.cleanupPending(), items);
    }

    public Map<String, BigDecimal> prices(Collection<String> productIds) {
        Map<String, BigDecimal> out = new HashMap<>();
        for (String id : productIds)
            jdbc.query("SELECT price FROM product WHERE id = ?", rs -> { out.put(id, rs.getBigDecimal(1)); }, id);
        return out;
    }

    /** @throws DuplicateKeyException if (customer, client_key) already exists: a concurrent duplicate POST. */
    public void insert(String id, String customerId, String clientKey, BigDecimal total, List<Item> items) {
        tx.executeWithoutResult(s -> {
            jdbc.update("INSERT INTO orders(id, customer_id, status, total_amount, client_key) VALUES (?, ?, 'PENDING', ?, ?)",
                        id, customerId, total, clientKey);
            for (Item it : items)
                jdbc.update("INSERT INTO order_item(order_id, product_id, quantity, unit_price) VALUES (?, ?, ?, ?)",
                            id, it.productId(), it.quantity(), it.unitPrice());
        });
    }

    /**
     * Atomic state change guarded by the expected current status, plus (optionally) an outbox event in the SAME transaction.
     * Returns false if someone else already moved the order: the caller must not assume it won.
     */
    public boolean transition(String id, String from, String to, String failureReason, String eventType, Map<String, Object> data) {
        Boolean ok = tx.execute(s -> {
            int n = jdbc.update("UPDATE orders SET status = ?, failure_reason = COALESCE(?, failure_reason), updated_at = now() " +
                                "WHERE id = ? AND status = ?", to, failureReason, id, from);
            if (n == 1 && eventType != null) addOutbox(id, eventType, data);
            return n == 1;
        });
        return Boolean.TRUE.equals(ok);
    }

    /** CONFIRMED -> CANCELLED, flagging that refund + restock still have to be completed. */
    public boolean cancel(String id) {
        Boolean ok = tx.execute(s -> {
            int n = jdbc.update("UPDATE orders SET status = 'CANCELLED', cleanup_pending = true, updated_at = now() " +
                                "WHERE id = ? AND status = 'CONFIRMED'", id);
            if (n == 1) addOutbox(id, "OrderCancelled", Map.of());
            return n == 1;
        });
        return Boolean.TRUE.equals(ok);
    }

    public void clearCleanup(String id) {
        jdbc.update("UPDATE orders SET cleanup_pending = false, updated_at = now() WHERE id = ?", id);
    }

    public boolean markDelivered(String id, int daysAgo) {
        Boolean ok = tx.execute(s -> {
            int n = jdbc.update("UPDATE orders SET status = 'DELIVERED', delivered_at = now() - make_interval(days => ?), updated_at = now() " +
                                "WHERE id = ? AND status = 'SHIPPED'", daysAgo, id);
            if (n == 1) addOutbox(id, "OrderDelivered", Map.of());
            return n == 1;
        });
        return Boolean.TRUE.equals(ok);
    }

    /** Write an event row inside the CURRENT transaction (call only from inside tx.execute). */
    private void addOutbox(String orderId, String type, Map<String, Object> data) {
        String customerId = jdbc.queryForObject("SELECT customer_id FROM orders WHERE id = ?", String.class, orderId);
        Map<String, Object> event = new LinkedHashMap<>();
        String eventId = UUID.randomUUID().toString();
        event.put("eventId", eventId); event.put("type", type); event.put("orderId", orderId);
        event.put("customerId", customerId); event.put("occurredAt", Instant.now().toString()); event.put("data", data);
        try {
            jdbc.update("INSERT INTO outbox(event_id, aggregate_id, event_type, payload) VALUES (?, ?, ?, ?)",
                        eventId, orderId, type, mapper.writeValueAsString(event));
        } catch (JsonProcessingException e) { throw new IllegalStateException(e); }
    }

    /** For events that are not tied to a state transition (e.g. a refund). Own transaction. */
    public void publishEvent(String orderId, String type, Map<String, Object> data) {
        tx.executeWithoutResult(s -> addOutbox(orderId, type, data));
    }

    public void log(String orderId, String step, String outcome, String detail) {
        jdbc.update("INSERT INTO saga_log(order_id, step, outcome, detail) VALUES (?, ?, ?, ?)", orderId, step, outcome,
                    detail == null ? null : detail.substring(0, Math.min(detail.length(), 480)));
    }

    public List<SagaStep> sagaLog(String orderId) {
        return jdbc.query("SELECT step, outcome, detail, created_at FROM saga_log WHERE order_id = ? ORDER BY id",
            (rs, i) -> new SagaStep(rs.getString(1), rs.getString(2), rs.getString(3), ts(rs, "created_at")), orderId);
    }

    // ---- recovery queries (SKIP LOCKED so several order-service replicas never grab the same row) ----

    public List<String> claimStalePending(long staleSeconds, int maxAttempts, int limit) {
        return jdbc.queryForList(
            "UPDATE orders SET saga_attempts = saga_attempts + 1, updated_at = now() WHERE id IN (" +
            " SELECT id FROM orders WHERE status = 'PENDING' AND saga_attempts < ? AND updated_at < now() - make_interval(secs => ?)" +
            " ORDER BY created_at LIMIT ? FOR UPDATE SKIP LOCKED) RETURNING id", String.class, maxAttempts, staleSeconds, limit);
    }

    public List<String> exhaustedPending(long staleSeconds, int maxAttempts, int limit) {
        return jdbc.queryForList(
            "SELECT id FROM orders WHERE status = 'PENDING' AND saga_attempts >= ? AND updated_at < now() - make_interval(secs => ?) " +
            "ORDER BY created_at LIMIT ?", String.class, maxAttempts, staleSeconds, limit);
    }

    public List<String> compensationPending(int limit) {
        return jdbc.queryForList("SELECT id FROM orders WHERE status = 'COMPENSATION_PENDING' ORDER BY updated_at LIMIT ?", String.class, limit);
    }

    public List<String> cleanupPending(int limit) {
        return jdbc.queryForList("SELECT id FROM orders WHERE status = 'CANCELLED' AND cleanup_pending ORDER BY updated_at LIMIT ?", String.class, limit);
    }

    public void touch(String id) { jdbc.update("UPDATE orders SET updated_at = now() WHERE id = ?", id); }

    public boolean isDuplicate(Throwable t) { return t instanceof DuplicateKeyException; }
}
