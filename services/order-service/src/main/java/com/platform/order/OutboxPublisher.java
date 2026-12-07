package com.platform.order;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Publishes outbox rows to Kafka. The business change and its event row were committed together, so an event can
 * never be lost to a crash between "update DB" and "send to Kafka". Delivery is AT-LEAST-ONCE (a crash after the send
 * but before marking published re-sends), which is why consumers de-duplicate on eventId.
 * Messages are keyed by orderId, so all events of one order land on one partition, in order.
 */
@Component
@ConditionalOnProperty(name = "app.outbox.enabled", havingValue = "true")
public class OutboxPublisher {
    private static final Logger log = LoggerFactory.getLogger(OutboxPublisher.class);
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final KafkaTemplate<String, String> kafka;
    private final String topic;

    public OutboxPublisher(JdbcTemplate jdbc, TransactionTemplate tx, KafkaTemplate<String, String> kafka,
                           @Value("${app.outbox.topic}") String topic) {
        this.jdbc = jdbc; this.tx = tx; this.kafka = kafka; this.topic = topic;
    }

    @Scheduled(fixedDelayString = "${app.outbox.poll-ms}")
    public void publish() {
        tx.executeWithoutResult(s -> {
            // SKIP LOCKED: if two replicas poll at once they take different rows instead of blocking or double-sending
            List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, aggregate_id, payload FROM outbox WHERE published_at IS NULL ORDER BY id LIMIT 100 FOR UPDATE SKIP LOCKED");
            for (Map<String, Object> r : rows) {
                try {
                    kafka.send(topic, (String) r.get("aggregate_id"), (String) r.get("payload")).get(5, TimeUnit.SECONDS);
                } catch (Exception e) {
                    log.warn("kafka unavailable, will retry outbox: {}", e.toString());
                    return;                         // keep order: stop at the first failure, commit what was sent
                }
                jdbc.update("UPDATE outbox SET published_at = now() WHERE id = ?", r.get("id"));
            }
        });
    }
}
