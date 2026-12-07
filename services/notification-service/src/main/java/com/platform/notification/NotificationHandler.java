package com.platform.notification;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Turns an order event into a notification, EXACTLY ONCE in effect even though Kafka delivers at-least-once.
 * The trick: "I handled event X" (processed_event row) and the effect (notification row) are committed in ONE transaction.
 * A duplicate delivery hits the primary key on event_id, inserts nothing, and is acknowledged without side effects.
 */
@Component
public class NotificationHandler {
    public enum Result { SENT, DUPLICATE }
    private static final Logger log = LoggerFactory.getLogger(NotificationHandler.class);
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final MeterRegistry metrics;

    public NotificationHandler(JdbcTemplate jdbc, ObjectMapper mapper, MeterRegistry metrics) {
        this.jdbc = jdbc; this.mapper = mapper; this.metrics = metrics;
    }

    /** @throws IllegalArgumentException for a malformed message: it can never succeed, so the error handler dead-letters it. */
    @Transactional
    public Result handle(String payload) {
        JsonNode e;
        try { e = mapper.readTree(payload); }
        catch (JsonProcessingException ex) { throw new IllegalArgumentException("not valid JSON: " + ex.getOriginalMessage()); }
        String eventId = text(e, "eventId"), type = text(e, "type"), orderId = text(e, "orderId"), customerId = text(e, "customerId");

        int claimed = jdbc.update("INSERT INTO processed_event(event_id) VALUES (?) ON CONFLICT DO NOTHING", eventId);
        if (claimed == 0) {
            metrics.counter("notifications", "result", "duplicate").increment();
            log.info("duplicate event {} ignored", eventId);
            return Result.DUPLICATE;
        }
        jdbc.update("INSERT INTO notification(event_id, order_id, customer_id, type, message) VALUES (?, ?, ?, ?, ?)",
                    eventId, orderId, customerId, type, message(type, orderId, e.path("data")));
        metrics.counter("notifications", "result", "sent").increment();
        log.info("notified {} about {} ({})", customerId, orderId, type);
        return Result.SENT;
    }

    private static String text(JsonNode n, String field) {
        String v = n.path(field).asText(null);
        if (v == null || v.isBlank()) throw new IllegalArgumentException("missing field: " + field);
        return v;
    }

    private static String message(String type, String orderId, JsonNode data) {
        return switch (type) {
            case "OrderConfirmed" -> "Your order " + orderId + " is confirmed. Total: ₹" + data.path("total").asText("?");
            case "OrderFailed" -> "We could not complete order " + orderId + " (" + data.path("reason").asText("unknown") + "). You have not been charged.";
            case "OrderCancelled" -> "Your order " + orderId + " was cancelled.";
            case "OrderShipped" -> "Your order " + orderId + " is on its way.";
            case "OrderDelivered" -> "Your order " + orderId + " was delivered.";
            case "RefundIssued" -> "A refund of ₹" + data.path("amount").asText("?") + " for order " + orderId + " was issued.";
            default -> "Update on order " + orderId + ": " + type;
        };
    }
}
