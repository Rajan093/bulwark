package com.platform.inventory;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * One conditional UPDATE. Postgres takes a row lock, re-checks "available >= qty" against the
 * latest committed value, and either decrements or touches 0 rows. No read-modify-write in Java,
 * so there is nothing to race on and no retries are needed.
 */
@Component
@ConditionalOnProperty(name = "inventory.strategy", havingValue = "atomic", matchIfMissing = true)
public class AtomicUpdateStrategy implements StockStrategy {
    private final JdbcTemplate jdbc;

    public AtomicUpdateStrategy(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    @Override
    public boolean decrement(String productId, int qty) {
        return jdbc.update(
            "UPDATE stock SET available = available - ?, version = version + 1 " +
            "WHERE product_id = ? AND available >= ?", qty, productId, qty) == 1;
    }
}
