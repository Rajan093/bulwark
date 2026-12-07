package com.platform.inventory;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** 100 parallel buyers fight over 10 units. Exactly 10 must win; stock must end at exactly 0. */
abstract class ConcurrencyTestBase {
    @Autowired InventoryService service;
    @Autowired JdbcTemplate jdbc;

    @Test
    void hundredBuyersTenUnits_noOversell() throws Exception {
        String product = "p-" + UUID.randomUUID();
        service.setStock(product, 10);

        int buyers = 100;
        ExecutorService pool = Executors.newFixedThreadPool(buyers);
        CountDownLatch ready = new CountDownLatch(buyers), go = new CountDownLatch(1);
        AtomicInteger won = new AtomicInteger(), lost = new AtomicInteger();
        List<Future<?>> fs = new java.util.ArrayList<>();
        for (int i = 0; i < buyers; i++) {
            String orderId = "o-" + UUID.randomUUID();
            fs.add(pool.submit(() -> {
                ready.countDown();
                try { go.await(); } catch (InterruptedException e) { return; }
                try { service.reserve(orderId, List.of(new InventoryService.Item(product, 1))); won.incrementAndGet(); }
                catch (Exceptions.InsufficientStockException e) { lost.incrementAndGet(); }
            }));
        }
        ready.await();
        go.countDown();
        for (Future<?> f : fs) f.get(60, TimeUnit.SECONDS);
        pool.shutdown();

        assertEquals(10, won.get(), "exactly 10 buyers should win");
        assertEquals(90, lost.get());
        assertEquals(0, service.getStock(product), "stock must be exactly 0, never negative");
        Integer rows = jdbc.queryForObject(
            "SELECT count(*) FROM reservation WHERE product_id = ? AND status = 'RESERVED'", Integer.class, product);
        assertEquals(10, rows);
    }

    @Test
    void reserveIsIdempotent_andReleaseRestoresStock() {
        String product = "p-" + UUID.randomUUID();
        service.setStock(product, 5);
        String order = "o-" + UUID.randomUUID();
        var items = List.of(new InventoryService.Item(product, 2));

        service.reserve(order, items);
        service.reserve(order, items);               // replay: must not decrement twice
        assertEquals(3, service.getStock(product));

        service.release(order);
        service.release(order);                      // replay: must not add twice
        assertEquals(5, service.getStock(product));
    }

    @Test
    void multiItemReserveIsAllOrNothing() {
        String a = "p-" + UUID.randomUUID(), b = "p-" + UUID.randomUUID();
        service.setStock(a, 5);
        service.setStock(b, 1);
        String order = "o-" + UUID.randomUUID();
        assertThrows(Exceptions.InsufficientStockException.class, () ->
            service.reserve(order, List.of(new InventoryService.Item(a, 2), new InventoryService.Item(b, 2))));
        assertEquals(5, service.getStock(a), "partial decrement of A must be rolled back");
        assertEquals(1, service.getStock(b));
    }

    @Test
    void lateReserveAfterReleaseIsRefused() {
        String product = "p-" + UUID.randomUUID();
        service.setStock(product, 5);
        String order = "o-" + UUID.randomUUID();
        service.release(order);                      // compensation arrives first
        assertThrows(Exceptions.ReservationConflictException.class, () ->
            service.reserve(order, List.of(new InventoryService.Item(product, 1))));
        assertEquals(5, service.getStock(product));
    }

    @Test
    void releaseAfterCommit_restocks_forCancelledOrders() {
        String product = "p-" + UUID.randomUUID();
        service.setStock(product, 5);
        String order = "o-" + UUID.randomUUID();
        service.reserve(order, List.of(new InventoryService.Item(product, 2)));
        service.commit(order);
        assertEquals(3, service.getStock(product));
        service.release(order);
        service.release(order);
        assertEquals(5, service.getStock(product));
    }
}
