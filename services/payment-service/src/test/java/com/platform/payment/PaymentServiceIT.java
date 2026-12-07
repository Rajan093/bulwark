package com.platform.payment;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.math.BigDecimal;
import java.util.*;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
class PaymentServiceIT {
    @Autowired PaymentService service;
    @Autowired MockGateway gateway;

    @BeforeEach
    void perfectBank() { gateway.configure(0, 0, 0, 0, 0, false); }

    private static String id() { return UUID.randomUUID().toString(); }
    private static BigDecimal rs(String v) { return new BigDecimal(v); }

    @Test
    void sameKeyTwice_chargesExactlyOnce_andReplaysTheSameAnswer() {
        String order = id(), key = id();
        ApiResult a = service.charge(key, order, rs("499.00"), "INR");
        ApiResult b = service.charge(key, order, rs("499.00"), "INR");
        assertEquals(200, a.status());
        assertEquals(a.body().get("status"), b.body().get("status"));
        assertEquals(1, service.paymentCount(order));
    }

    @Test
    void sameKeyDifferentPayload_isRejected() {
        String order = id(), key = id();
        service.charge(key, order, rs("100.00"), "INR");
        assertEquals(422, service.charge(key, order, rs("999.00"), "INR").status());
    }

    @Test
    void differentKeysSameOrder_neverDoubleCharges() {
        String order = id();
        service.charge(id(), order, rs("250.00"), "INR");
        ApiResult second = service.charge(id(), order, rs("250.00"), "INR");   // client lost the key and made a new one
        assertEquals(200, second.status());
        assertEquals(1, service.paymentCount(order), "unique(order_id) is the second guard");
    }

    @Test
    void twentyConcurrentRetriesWithSameKey_oneCharge() throws Exception {
        String order = id(), key = id();
        ExecutorService pool = Executors.newFixedThreadPool(20);
        List<Future<ApiResult>> fs = new ArrayList<>();
        CountDownLatch go = new CountDownLatch(1);
        for (int i = 0; i < 20; i++) fs.add(pool.submit(() -> { go.await(); return service.charge(key, order, rs("75.00"), "INR"); }));
        go.countDown();
        for (Future<ApiResult> f : fs) {
            int s = f.get(30, TimeUnit.SECONDS).status();
            assertTrue(s == 200 || s == 409, "either the real answer or 'still in progress', never a second charge; got " + s);
        }
        pool.shutdown();
        assertEquals(1, service.paymentCount(order));
    }

    @Test
    void decline_isFinal_andReplayed() {
        gateway.configure(0, 1.0, 0, 0, 0, false);
        String order = id(), key = id();
        assertEquals(402, service.charge(key, order, rs("10.00"), "INR").status());
        gateway.configure(0, 0, 0, 0, 0, false);                         // bank now fine...
        assertEquals(402, service.charge(key, order, rs("10.00"), "INR").status());  // ...but same key = same answer
        assertEquals(0, service.paymentCount(order));
    }

    @Test
    void transientError_isNotCached_soSameKeyCanRetry() {
        gateway.configure(0, 0, 1.0, 0, 0, false);
        String order = id(), key = id();
        assertEquals(503, service.charge(key, order, rs("10.00"), "INR").status());
        assertEquals(0, service.paymentCount(order));
        gateway.configure(0, 0, 0, 0, 0, false);
        assertEquals(200, service.charge(key, order, rs("10.00"), "INR").status());
        assertEquals(1, service.paymentCount(order));
    }

    @Test
    void refunds_cannotExceedCharge_andAreIdempotent() {
        String order = id();
        service.charge(id(), order, rs("1000.00"), "INR");
        String k1 = id();
        assertEquals(200, service.refund(k1, order, rs("600.00"), "damaged").status());
        assertEquals(200, service.refund(k1, order, rs("600.00"), "damaged").status());      // replay: not refunded twice
        assertEquals(0, ((BigDecimal) service.get(order).get("refunded_amount")).compareTo(rs("600.00")));
        assertEquals(422, service.refund(id(), order, rs("500.00"), "greedy").status());     // 600 + 500 > 1000
        assertEquals(200, service.refund(id(), order, rs("400.00"), "rest").status());
        assertEquals("REFUNDED", service.get(order).get("status"));
    }

    @Test
    void concurrentRefunds_cannotRacePastTheCap() throws Exception {
        String order = id();
        service.charge(id(), order, rs("100.00"), "INR");
        ExecutorService pool = Executors.newFixedThreadPool(10);
        List<Future<ApiResult>> fs = new ArrayList<>();
        for (int i = 0; i < 10; i++) fs.add(pool.submit(() -> service.refund(id(), order, rs("30.00"), "race")));
        int ok = 0;
        for (Future<ApiResult> f : fs) if (f.get(30, TimeUnit.SECONDS).status() == 200) ok++;
        pool.shutdown();
        assertEquals(3, ok, "100 / 30 => exactly 3 refunds fit");
        assertEquals(0, ((BigDecimal) service.get(order).get("refunded_amount")).compareTo(rs("90.00")));
    }
}
