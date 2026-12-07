package com.platform.payment;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.concurrent.ThreadLocalRandom;

/**
 * Pretend bank. Misbehaves on purpose so the rest of the system has to cope:
 * declines (final), 5xx errors and hangs (transient), and a hard "down" switch for chaos demos.
 */
@Component
public class MockGateway {
    public enum Outcome { OK, DECLINED, ERROR, TIMEOUT }

    private volatile long latencyMs;
    private volatile double declineRate, errorRate, timeoutRate;
    private volatile long timeoutMs;
    private volatile boolean down;

    public MockGateway(@Value("${payment.gateway.latency-ms}") long latencyMs,
                       @Value("${payment.gateway.decline-rate}") double declineRate,
                       @Value("${payment.gateway.error-rate}") double errorRate,
                       @Value("${payment.gateway.timeout-rate}") double timeoutRate,
                       @Value("${payment.gateway.timeout-ms}") long timeoutMs) {
        configure(latencyMs, declineRate, errorRate, timeoutRate, timeoutMs, false);
    }

    public void configure(long latencyMs, double decline, double error, double timeout, long timeoutMs, boolean down) {
        this.latencyMs = latencyMs; this.declineRate = decline; this.errorRate = error;
        this.timeoutRate = timeout; this.timeoutMs = timeoutMs; this.down = down;
    }

    public Outcome call() {
        sleep(latencyMs);
        if (down) return Outcome.ERROR;
        double r = ThreadLocalRandom.current().nextDouble();
        if (r < timeoutRate) { sleep(timeoutMs); return Outcome.TIMEOUT; }
        r -= timeoutRate;
        if (r < errorRate) return Outcome.ERROR;
        r -= errorRate;
        if (r < declineRate) return Outcome.DECLINED;
        return Outcome.OK;
    }

    private static void sleep(long ms) {
        if (ms <= 0) return;
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}
