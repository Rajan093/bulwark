package com.platform.inventory;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Classic optimistic locking: read (available, version), then UPDATE ... WHERE version = :seen.
 * If someone else changed the row in between, 0 rows match and we re-read and retry with a
 * small random backoff. Under heavy contention on a hot product most attempts are wasted,
 * which is exactly the cost this strategy is compared on (see the retries counter).
 */
@Component
@ConditionalOnProperty(name = "inventory.strategy", havingValue = "optimistic")
public class OptimisticStrategy implements StockStrategy {
    private static final int MAX_ATTEMPTS = 50;
    private final JdbcTemplate jdbc;
    private final Counter retries;

    public OptimisticStrategy(JdbcTemplate jdbc, MeterRegistry registry) {
        this.jdbc = jdbc;
        this.retries = registry.counter("inventory.optimistic.retries");
    }

    @Override
    public boolean decrement(String productId, int qty) {
        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            List<long[]> rows = jdbc.query(
                "SELECT available, version FROM stock WHERE product_id = ?",
                (rs, i) -> new long[]{rs.getLong(1), rs.getLong(2)}, productId);
            if (rows.isEmpty() || rows.get(0)[0] < qty) return false;
            long version = rows.get(0)[1];
            int updated = jdbc.update(
                "UPDATE stock SET available = available - ?, version = version + 1 " +
                "WHERE product_id = ? AND version = ?", qty, productId, version);
            if (updated == 1) return true;
            retries.increment();
            try { Thread.sleep(ThreadLocalRandom.current().nextInt(1, 6)); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
        }
        throw new IllegalStateException("optimistic retries exhausted for " + productId);
    }
}
