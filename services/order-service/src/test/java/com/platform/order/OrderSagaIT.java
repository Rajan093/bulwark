package com.platform.order;

import com.platform.order.Errors.*;
import com.platform.order.OrderRepository.Order;
import com.platform.order.client.InventoryClient;
import com.platform.order.client.InventoryClient.ReserveResult;
import com.platform.order.client.PaymentClient;
import com.platform.order.client.PaymentClient.ChargeResult;
import com.platform.order.client.PaymentClient.RefundResult;
import com.platform.order.client.TransientDownstreamException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Saga + business-rule tests. The two downstream services are mocked so every failure path can be forced deterministically. */
@SpringBootTest(properties = {"app.outbox.enabled=false", "app.recovery.enabled=false"})
class OrderSagaIT {
    @Autowired OrderService orders;
    @Autowired RecoveryJob recovery;
    @Autowired JdbcTemplate jdbc;
    @MockBean InventoryClient inventory;
    @MockBean PaymentClient payments;

    static final Actor ALICE = new Actor("u-alice-" + UUID.randomUUID(), false);
    static final Actor BOB = new Actor("u-bob", false);
    static final Actor ADMIN = new Actor("u-admin", true);
    static final List<OrderService.ItemRequest> ONE_MOUSE = List.of(new OrderService.ItemRequest("p-1", 1));   // ₹799

    @BeforeEach
    void happyDefaults() {
        reset(inventory, payments);
        when(inventory.reserve(any(), any())).thenReturn(new ReserveResult(true, null, null));
        when(inventory.commit(any())).thenReturn(true);
        when(payments.charge(any(), any())).thenReturn(ChargeResult.OK);
        when(payments.payment(any())).thenReturn(Optional.empty());
        when(payments.refund(any(), any(), any(), any())).thenReturn(new RefundResult(true, null, "REFUNDED"));
    }

    private long outbox(String orderId, String type) {
        return jdbc.queryForObject("SELECT count(*) FROM outbox WHERE aggregate_id = ? AND event_type = ?", Long.class, orderId, type);
    }
    private Order placeConfirmed() { Order o = orders.place(ALICE, null, ONE_MOUSE); assertEquals("CONFIRMED", o.status()); return o; }
    private Order placeDelivered(int daysAgo) { Order o = placeConfirmed(); orders.ship(o.id()); return orders.deliver(o.id(), daysAgo); }
    private static Map<String, Object> paid(String amount, String refunded, String status) {
        return Map.of("amount", new BigDecimal(amount), "refunded_amount", new BigDecimal(refunded), "status", status);
    }

    // ----------------------------------------------------------------------------------------------- the saga

    @Test
    void happyPath_reservesChargesCommits_andWritesOneOutboxEvent() {
        Order o = orders.place(ALICE, null, ONE_MOUSE);
        assertEquals("CONFIRMED", o.status());
        assertEquals(0, new BigDecimal("799.00").compareTo(o.total()), "price comes from the catalog");
        InOrder steps = inOrder(inventory, payments);
        steps.verify(inventory).reserve(eq(o.id()), any());
        steps.verify(payments).charge(o.id(), o.total());
        steps.verify(inventory).commit(o.id());
        assertEquals(1, outbox(o.id(), "OrderConfirmed"));
    }

    @Test
    void outOfStock_failsCleanly_andNeverTouchesPayment() {
        when(inventory.reserve(any(), any())).thenReturn(new ReserveResult(false, "INSUFFICIENT_STOCK", "p-1"));
        Order o = orders.place(ALICE, null, ONE_MOUSE);
        assertEquals("FAILED", o.status());
        assertEquals("OUT_OF_STOCK:p-1", o.failureReason());
        verifyNoInteractions(payments);
        assertEquals(1, outbox(o.id(), "OrderFailed"));
    }

    @Test
    void paymentDeclined_releasesInventory_andDoesNotTryToRefundMoneyThatNeverMoved() {
        when(payments.charge(any(), any())).thenReturn(ChargeResult.DECLINED);
        Order o = orders.place(ALICE, null, ONE_MOUSE);
        assertEquals("FAILED", o.status());
        assertEquals("PAYMENT_DECLINED", o.failureReason());
        verify(inventory).release(o.id());
        verify(payments, never()).refund(any(), any(), any(), any());
    }

    @Test
    void paymentDown_rollsBack_releaseAndCheckForALateCharge() {
        when(payments.charge(any(), any())).thenThrow(new TransientDownstreamException("payment is down"));
        Order o = orders.place(ALICE, null, ONE_MOUSE);
        assertEquals("FAILED", o.status());
        assertEquals("PAYMENT_UNAVAILABLE", o.failureReason());
        verify(payments).payment(o.id());                 // asked: "did a charge actually happen?"
        verify(inventory).release(o.id());
        assertTrue(jdbc.queryForList("SELECT step FROM saga_log WHERE order_id = ?", String.class, o.id()).contains("RELEASE_INVENTORY"));
    }

    @Test
    void paymentDown_andVoidAlsoFails_parksInCompensationPending_thenRecoveryFinishesTheRollback() {
        when(payments.charge(any(), any())).thenThrow(new TransientDownstreamException("payment is down"));
        when(payments.payment(any())).thenThrow(new TransientDownstreamException("still down"));
        Order o = orders.place(ALICE, null, ONE_MOUSE);
        assertEquals("COMPENSATION_PENDING", o.status(), "must not claim FAILED while money might still be taken");
        verify(inventory, never()).release(any());

        doReturn(Optional.of(paid("799.00", "0", "CHARGED"))).when(payments).payment(any());   // payment is back, and the charge DID go through
        recovery.recoverNow();

        Order after = orders.get(ADMIN, o.id());
        assertEquals("FAILED", after.status());
        verify(payments).refund(eq(o.id()), eq(new BigDecimal("799.00")), any(), eq("void-" + o.id()));
        verify(inventory).release(o.id());
    }

    @Test
    void reservationExpiredBeforeCommit_refundsTheCustomer() {
        when(inventory.commit(any())).thenReturn(false);
        when(payments.payment(any())).thenReturn(Optional.of(paid("799.00", "0", "CHARGED")));
        Order o = orders.place(ALICE, null, ONE_MOUSE);
        assertEquals("FAILED", o.status());
        assertEquals("RESERVATION_LOST", o.failureReason());
        verify(payments).refund(eq(o.id()), eq(new BigDecimal("799.00")), any(), any());
    }

    @Test
    void commitUnavailable_staysPending_andRecoveryReDrivesTheWholeSagaSafely() {
        when(inventory.commit(any())).thenThrow(new TransientDownstreamException("inventory blip"));
        Order o = orders.place(ALICE, null, ONE_MOUSE);
        assertEquals("PENDING", o.status());

        doReturn(true).when(inventory).commit(any());
        jdbc.update("UPDATE orders SET updated_at = now() - interval '5 minutes' WHERE id = ?", o.id());   // pretend it has been stuck a while
        recovery.recoverNow();

        assertEquals("CONFIRMED", orders.get(ADMIN, o.id()).status());
        verify(payments, times(2)).charge(o.id(), o.total());     // re-run: same idempotency key, so the real service charges only once
        assertEquals(1, outbox(o.id(), "OrderConfirmed"));
    }

    @Test
    void postOrdersWithSameIdempotencyKey_createsOneOrder() {
        String key = UUID.randomUUID().toString();
        Order a = orders.place(ALICE, key, ONE_MOUSE);
        Order b = orders.place(ALICE, key, ONE_MOUSE);
        assertEquals(a.id(), b.id());
        verify(inventory, times(1)).reserve(any(), any());
    }

    @Test
    void duplicateLinesAreMerged_andUnknownProductsRejected() {
        Order o = orders.place(ALICE, null, List.of(new OrderService.ItemRequest("p-1", 1), new OrderService.ItemRequest("p-1", 2)));
        assertEquals(1, o.items().size());
        assertEquals(3, o.items().get(0).quantity());
        assertThrows(BadRequestException.class, () -> orders.place(ALICE, null, List.of(new OrderService.ItemRequest("nope", 1))));
    }

    // ----------------------------------------------------------------------------------------------- ownership

    @Test
    void someoneElsesOrder_looksLikeItDoesNotExist_butAdminCanSeeIt() {
        Order o = placeConfirmed();
        assertThrows(NotFoundException.class, () -> orders.get(BOB, o.id()));
        assertThrows(NotFoundException.class, () -> orders.cancel(BOB, o.id()));
        assertThrows(NotFoundException.class, () -> orders.refund(BOB, o.id(), BigDecimal.TEN, "x", "k"));
        assertEquals(o.id(), orders.get(ADMIN, o.id()).id());
    }

    // ----------------------------------------------------------------------------------------------- cancel

    @Test
    void cancelConfirmedOrder_refundsInFull_andRestocks() {
        Order o = placeConfirmed();
        Order c = orders.cancel(ALICE, o.id());
        assertEquals("CANCELLED", c.status());
        assertFalse(c.cleanupPending());
        verify(payments).refund(eq(o.id()), eq(o.total()), any(), eq("cancel-" + o.id()));
        verify(inventory).release(o.id());
        assertEquals(1, outbox(o.id(), "OrderCancelled"));
    }

    @Test
    void cancelWhilePaymentIsDown_stillCancels_andRecoveryCompletesTheRefund() {
        Order o = placeConfirmed();
        when(payments.refund(any(), any(), any(), any())).thenThrow(new TransientDownstreamException("down"));
        Order c = orders.cancel(ALICE, o.id());
        assertEquals("CANCELLED", c.status());
        assertTrue(c.cleanupPending(), "refund + restock are owed");
        verify(inventory, never()).release(any());

        doReturn(new RefundResult(true, null, "REFUNDED")).when(payments).refund(any(), any(), any(), any());
        recovery.recoverNow();
        assertFalse(orders.get(ADMIN, o.id()).cleanupPending());
        verify(inventory).release(o.id());
    }

    @Test
    void cannotCancelOnceShipped() {
        Order o = placeConfirmed();
        orders.ship(o.id());
        PolicyViolation v = assertThrows(PolicyViolation.class, () -> orders.cancel(ALICE, o.id()));
        assertEquals("NOT_CANCELLABLE", v.code);
    }

    // ----------------------------------------------------------------------------------------------- refunds

    @Test
    void refundRules_deliveredWithinWindow_isAllowed() {
        Order o = placeDelivered(5);
        Map<String, Object> r = orders.refund(ALICE, o.id(), new BigDecimal("300"), "damaged", "rk-1");
        assertEquals(o.id(), r.get("orderId"));
        verify(payments).refund(o.id(), new BigDecimal("300"), "damaged", "rk-1");
    }

    @Test
    void refundRules_notDelivered_windowExpired_andOverTotal_areRefusedBeforePaymentIsCalled() {
        Order confirmed = placeConfirmed();
        assertEquals("NOT_DELIVERED", assertThrows(PolicyViolation.class, () -> orders.refund(ALICE, confirmed.id(), BigDecimal.TEN, "x", "k")).code);

        Order old = placeDelivered(40);
        assertEquals("RETURN_WINDOW_EXPIRED", assertThrows(PolicyViolation.class, () -> orders.refund(ALICE, old.id(), BigDecimal.TEN, "x", "k")).code);

        Order fresh = placeDelivered(1);
        assertEquals("REFUND_EXCEEDS_ORDER_TOTAL", assertThrows(PolicyViolation.class, () -> orders.refund(ALICE, fresh.id(), new BigDecimal("5000"), "x", "k")).code);

        verify(payments, never()).refund(any(), any(), any(), any());
    }

    @Test
    void refund_requiresAnIdempotencyKey_andReportsPaymentOutageAsRetryable() {
        Order o = placeDelivered(2);
        assertThrows(BadRequestException.class, () -> orders.refund(ALICE, o.id(), BigDecimal.TEN, "x", null));
        when(payments.refund(any(), any(), any(), any())).thenThrow(new TransientDownstreamException("down"));
        assertThrows(ServiceUnavailableException.class, () -> orders.refund(ALICE, o.id(), BigDecimal.TEN, "x", "k2"));
    }

    /** Regression test for a bug found by the load test: customers were left charged for orders marked FAILED. */
    @Test
    void reRunWhoseReserveIsRefused_afterTheCustomerWasAlreadyCharged_refundsThem() {
        when(inventory.commit(any())).thenThrow(new TransientDownstreamException("circuit breaker open"));
        Order o = orders.place(ALICE, null, ONE_MOUSE);
        assertEquals("PENDING", o.status());                         // money taken, commit unavailable: waits for recovery

        // meanwhile the inventory hold expired, so the re-run's reserve is refused
        doReturn(new ReserveResult(false, "RESERVATION_CONFLICT", null)).when(inventory).reserve(any(), any());
        doReturn(Optional.of(paid("799.00", "0", "CHARGED"))).when(payments).payment(any());
        jdbc.update("UPDATE orders SET updated_at = now() - interval '5 minutes' WHERE id = ?", o.id());
        recovery.recoverNow();

        Order after = orders.get(ADMIN, o.id());
        assertEquals("FAILED", after.status());
        verify(payments).refund(eq(o.id()), eq(new BigDecimal("799.00")), any(), eq("void-" + o.id()));   // the money goes back
    }

    @Test
    void firstRunRefusedReserve_doesNotBotherPayment() {
        when(inventory.reserve(any(), any())).thenReturn(new ReserveResult(false, "INSUFFICIENT_STOCK", "p-1"));
        orders.place(ALICE, null, ONE_MOUSE);
        verify(payments, never()).payment(any());                    // no wasted call when nothing could have been charged
    }
}
