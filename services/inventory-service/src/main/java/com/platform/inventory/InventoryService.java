package com.platform.inventory;

import com.platform.inventory.Exceptions.*;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;

@Service
public class InventoryService {
    public record Item(String productId, int quantity) {}

    private static final String TOMBSTONE = "__released_before_reserved__";

    private final JdbcTemplate jdbc;
    private final StockStrategy strategy;
    private final MeterRegistry metrics;

    public InventoryService(JdbcTemplate jdbc, StockStrategy strategy, MeterRegistry metrics) {
        this.jdbc = jdbc;
        this.strategy = strategy;
        this.metrics = metrics;
    }

    /**
     * Reserve stock for an order, all-or-nothing. Idempotent: calling it again for the same
     * orderId is a no-op success, so the Order service can safely retry after a timeout.
     */
    @Transactional
    public void reserve(String orderId, List<Item> items) {
        List<String> existing = jdbc.queryForList(
            "SELECT status FROM reservation WHERE order_id = ?", String.class, orderId);
        if (!existing.isEmpty()) {
            if (existing.contains("RELEASED"))
                throw new ReservationConflictException("order " + orderId + " was already released");
            metrics.counter("inventory.reserve", "result", "replay").increment();
            return;
        }
        // Merge duplicate lines and lock rows in a fixed (sorted) order to avoid deadlocks.
        Map<String, Integer> merged = new TreeMap<>();
        for (Item i : items) merged.merge(i.productId(), i.quantity(), Integer::sum);

        try {
            for (var e : merged.entrySet()) {
                if (!strategy.decrement(e.getKey(), e.getValue())) {
                    metrics.counter("inventory.reserve", "result", "insufficient").increment();
                    throw new InsufficientStockException(e.getKey()); // rolls back earlier decrements
                }
                jdbc.update("INSERT INTO reservation(order_id, product_id, quantity, status) " +
                            "VALUES (?, ?, ?, 'RESERVED')", orderId, e.getKey(), e.getValue());
            }
        } catch (DuplicateKeyException concurrentDuplicate) {
            // Two identical requests raced; the other one won. Our transaction rolls back
            // (undoing our decrements), the winner's reservation stands.
            metrics.counter("inventory.reserve", "result", "replay").increment();
            return;
        }
        metrics.counter("inventory.reserve", "result", "ok").increment();
    }

    /** Give stock back (saga compensation, TTL expiry, or restock after a cancelled order). Safe to call any number of times, and safe if reserve never happened. */
    @Transactional
    public void release(String orderId) {
        List<Map<String, Object>> held = jdbc.queryForList(
            "SELECT product_id, quantity FROM reservation " +
            "WHERE order_id = ? AND status IN ('RESERVED','COMMITTED') FOR UPDATE", orderId);
        for (var row : held) {
            jdbc.update("UPDATE stock SET available = available + ?, version = version + 1 WHERE product_id = ?",
                        row.get("quantity"), row.get("product_id"));
        }
        jdbc.update("UPDATE reservation SET status = 'RELEASED' WHERE order_id = ? AND status IN ('RESERVED','COMMITTED')", orderId);

        Integer any = jdbc.queryForObject("SELECT count(*) FROM reservation WHERE order_id = ?", Integer.class, orderId);
        if (any != null && any == 0) {
            // Release arrived BEFORE the (slow/timed-out) reserve. Leave a tombstone so a late
            // reserve for this order is refused instead of leaking stock.
            jdbc.update("INSERT INTO reservation(order_id, product_id, quantity, status) " +
                        "VALUES (?, ?, 0, 'RELEASED') ON CONFLICT DO NOTHING", orderId, TOMBSTONE);
        }
        metrics.counter("inventory.release").increment();
    }

    /** Payment succeeded: the hold becomes permanent. Stock was already decremented at reserve time. */
    @Transactional
    public void commit(String orderId) {
        int n = jdbc.update("UPDATE reservation SET status = 'COMMITTED' WHERE order_id = ? AND status = 'RESERVED'", orderId);
        if (n == 0) {
            Integer committed = jdbc.queryForObject(
                "SELECT count(*) FROM reservation WHERE order_id = ? AND status = 'COMMITTED'", Integer.class, orderId);
            if (committed == null || committed == 0)
                throw new NotFoundException("no active reservation for order " + orderId);
        }
    }

    public void setStock(String productId, int available) {
        jdbc.update("INSERT INTO stock(product_id, available) VALUES (?, ?) " +
                    "ON CONFLICT (product_id) DO UPDATE SET available = EXCLUDED.available, version = stock.version + 1",
                    productId, available);
    }

    /** Every product's available count, for the shop window. Units held by unfinished orders are already subtracted. */
    public List<Map<String, Object>> allStock() {
        return jdbc.queryForList("SELECT product_id AS \"productId\", available FROM stock ORDER BY product_id");
    }

    public int getStock(String productId) {
        List<Integer> r = jdbc.queryForList("SELECT available FROM stock WHERE product_id = ?", Integer.class, productId);
        if (r.isEmpty()) throw new NotFoundException("unknown product " + productId);
        return r.get(0);
    }
}
