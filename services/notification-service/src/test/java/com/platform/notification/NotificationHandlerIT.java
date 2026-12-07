package com.platform.notification;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.UUID;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(properties = "app.listener-enabled=false")
class NotificationHandlerIT {
    @Autowired NotificationHandler handler;
    @Autowired JdbcTemplate jdbc;

    private static String event(String id, String order, String type, String data) {
        return "{\"eventId\":\"" + id + "\",\"type\":\"" + type + "\",\"orderId\":\"" + order + "\",\"customerId\":\"u-1\",\"data\":" + data + "}";
    }
    private long count(String order) { return jdbc.queryForObject("SELECT count(*) FROM notification WHERE order_id = ?", Long.class, order); }

    @Test
    void sameEventDeliveredTwice_notifiesOnce() {
        String id = UUID.randomUUID().toString(), order = "o-" + id;
        String e = event(id, order, "OrderConfirmed", "{\"total\":799}");
        assertEquals(NotificationHandler.Result.SENT, handler.handle(e));
        assertEquals(NotificationHandler.Result.DUPLICATE, handler.handle(e));
        assertEquals(1, count(order));
        assertTrue(jdbc.queryForObject("SELECT message FROM notification WHERE order_id = ?", String.class, order).contains("799"));
    }

    @Test
    void twentyConcurrentDeliveriesOfOneEvent_notifyOnce() throws Exception {
        String id = UUID.randomUUID().toString(), order = "o-" + id;
        String e = event(id, order, "OrderCancelled", "{}");
        ExecutorService pool = Executors.newFixedThreadPool(20);
        CountDownLatch go = new CountDownLatch(1);
        java.util.List<Future<?>> fs = new java.util.ArrayList<>();
        for (int i = 0; i < 20; i++) fs.add(pool.submit(() -> { go.await(); handler.handle(e); return null; }));
        go.countDown();
        for (Future<?> f : fs) f.get(30, TimeUnit.SECONDS);
        pool.shutdown();
        assertEquals(1, count(order), "the primary key on event_id arbitrates, even under a race");
    }

    @Test
    void differentEventsForTheSameOrder_areAllNotified() {
        String order = "o-" + UUID.randomUUID();
        handler.handle(event(UUID.randomUUID().toString(), order, "OrderConfirmed", "{\"total\":1}"));
        handler.handle(event(UUID.randomUUID().toString(), order, "OrderShipped", "{}"));
        handler.handle(event(UUID.randomUUID().toString(), order, "RefundIssued", "{\"amount\":50}"));
        assertEquals(3, count(order));
    }

    @Test
    void malformedMessages_areRejectedWithoutWritingAnything() {
        assertThrows(IllegalArgumentException.class, () -> handler.handle("this is not json"));
        assertThrows(IllegalArgumentException.class, () -> handler.handle("{\"type\":\"OrderConfirmed\"}"));   // no eventId
        long marker = jdbc.queryForObject("SELECT count(*) FROM processed_event WHERE event_id IS NULL", Long.class);
        assertEquals(0, marker);
    }
}
