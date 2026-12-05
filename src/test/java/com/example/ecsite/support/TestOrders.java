package com.example.ecsite.support;

import java.time.LocalDateTime;

import com.example.ecsite.entity.Order;
import com.example.ecsite.entity.OrderAcceptanceMode;
import com.example.ecsite.entity.OrderStatus;

/**
 * Feature154-B: orders for tests that do not touch the database.
 *
 * Production creates every order with {@link Order#awaitingAcceptance} and formally accepts it after the initial
 * authorization ({@link Order#acceptFormally}). Tests use {@link #accepted} for that shape.
 *
 * {@link #legacy} is the pre-V81 shape whose change deadline may be any time. Database tests still need it to create
 * an order whose deadline has already passed, because V81 only lets the database clock of the current transaction be
 * the acceptance time. Use it only for that, or to test behaviour that is specific to it.
 *
 * Feature154-D3a: production code can no longer create the LEGACY shape (no entity or column default, no public
 * constructor), so this helper sets its fields directly. Feature154-D3b moves these tests to the accepted shape.
 */
public final class TestOrders {
    private TestOrders() {}

    /** A formally accepted order, as checkout leaves it: accepted at the order time unless that is not before the deadline. */
    public static Order accepted(Long userId, int totalAmount, LocalDateTime orderedAt, LocalDateTime changeDeadlineAt) {
        if (changeDeadlineAt == null) return awaiting(userId, totalAmount, orderedAt);
        Order order = Order.awaitingAcceptance(userId, orderedAt);
        order.setTotalAmount(totalAmount);
        LocalDateTime acceptedAt = orderedAt.isBefore(changeDeadlineAt) ? orderedAt : changeDeadlineAt.minusMinutes(1);
        order.acceptFormally(acceptedAt, changeDeadlineAt);
        return order;
    }

    /** A checkout order whose initial authorization has not succeeded yet (no change deadline). */
    public static Order awaiting(Long userId, int totalAmount, LocalDateTime orderedAt) {
        Order order = Order.awaitingAcceptance(userId, orderedAt);
        order.setTotalAmount(totalAmount);
        return order;
    }

    /** The pre-V81 shape. Only for a deadline that has already passed in a database test, or for its own behaviour. */
    public static Order legacy(Long userId, int totalAmount, LocalDateTime orderedAt, LocalDateTime changeDeadlineAt) {
        Order order = new Order();
        set(order, "userId", userId);
        set(order, "totalAmount", totalAmount);
        set(order, "status", OrderStatus.ORDERED);
        set(order, "orderedAt", orderedAt);
        set(order, "changeDeadlineAt", changeDeadlineAt);
        set(order, "acceptanceMode", OrderAcceptanceMode.LEGACY);
        return order;
    }

    /**
     * Feature157-A: the pre-card manual "支払済み" (ORDERED → PAID). Production can no longer make a PAID order; the
     * warehouse export, the shipment import and the emergency shipping still read PAID, so their tests use this.
     */
    public static Order markPaid(Order order) {
        if (order.getStatus() != OrderStatus.ORDERED) throw new IllegalStateException("only an ORDERED order can be marked paid");
        set(order, "status", OrderStatus.PAID);
        set(order, "paidAt", LocalDateTime.now());
        return order;
    }

    /** Feature157-A: the pre-card manual "発送済み" (PAID → SHIPPED) without a capture, for read-side tests. */
    public static Order markShipped(Order order) {
        if (order.getStatus() != OrderStatus.PAID) throw new IllegalStateException("only a PAID order can be marked shipped");
        set(order, "status", OrderStatus.SHIPPED);
        set(order, "shippedAt", LocalDateTime.now());
        return order;
    }

    private static void set(Order order, String field, Object value) {
        try {
            var f = Order.class.getDeclaredField(field);
            f.setAccessible(true);
            f.set(order, value);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Order field " + field, e);
        }
    }
}
