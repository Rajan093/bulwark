package com.platform.inventory;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Safety net: if the Order service crashes after reserving and never commits or releases,
 * the hold expires and the stock goes back on sale (the "TTL hold" from the design).
 */
@Component
public class ReservationExpiryJob {
    private final JdbcTemplate jdbc;
    private final InventoryService service;
    private final long ttlSeconds;

    public ReservationExpiryJob(JdbcTemplate jdbc, InventoryService service,
                                @Value("${inventory.reservation-ttl-seconds}") long ttlSeconds) {
        this.jdbc = jdbc;
        this.service = service;
        this.ttlSeconds = ttlSeconds;
    }

    @Scheduled(fixedDelay = 30_000)
    public void releaseExpired() {
        List<String> stale = jdbc.queryForList(
            "SELECT DISTINCT order_id FROM reservation " +
            "WHERE status = 'RESERVED' AND created_at < now() - make_interval(secs => ?)",
            String.class, ttlSeconds);
        stale.forEach(service::release);
    }
}
