package com.example.ecsite.support;

import com.example.ecsite.entity.Order;
import com.example.ecsite.entity.Payment;
import com.example.ecsite.entity.PaymentTransaction;
import com.example.ecsite.repository.OrderRepository;
import com.example.ecsite.service.OrderAcceptanceService;
import java.time.Duration;
import java.time.LocalDateTime;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Feature157-E4a: orders in the shape production makes them, for database tests.
 *
 * <p>Production creates an order with {@link Order#awaitingAcceptance} and formally accepts it with its successful
 * initial authorization ({@link OrderAcceptanceService}): the acceptance time is the database clock of that
 * transaction and the change deadline follows from it (V81, V117). Neither can be changed afterwards, so a test that
 * needs a past deadline runs on its own {@link ShiftableClockPostgres} and moves the clock with {@link #pastDeadline}.
 */
public final class AcceptedOrders {
    private AcceptedOrders() {}

    /**
     * Accepts a saved order through the production service, with its saved, succeeded initial authorization
     * ({@code PaymentTransactionPurpose.INITIAL_ORDER_AUTHORIZATION}). Call inside the transaction that saved them.
     */
    public static void accept(ApplicationContext context, Order order, Payment payment, PaymentTransaction authorization) {
        context.getBean(OrderRepository.class).flush();
        if (!context.getBean(OrderAcceptanceService.class)
                .acceptAfterInitialAuthorization(order, payment.getId(), authorization.getId()))
            throw new IllegalStateException("The order was not awaiting acceptance");
    }

    /**
     * Moves the database clock forward to {@code after} past the order's change deadline (never backwards) and
     * returns the deadline. The order must be committed.
     */
    public static LocalDateTime pastDeadline(PostgreSQLContainer database, JdbcTemplate jdbc, long orderId, Duration after) {
        LocalDateTime deadline = jdbc.queryForObject("select change_deadline_at from orders where id=?", LocalDateTime.class, orderId);
        if (deadline == null) throw new IllegalStateException("The order has no change deadline");
        LocalDateTime target = deadline.plus(after);
        LocalDateTime now = now(jdbc);
        if (now.isBefore(target)) ShiftableClockPostgres.advance(database, Duration.between(now, target));
        if (now(jdbc).isBefore(target)) throw new IllegalStateException("The database clock did not move");
        return deadline;
    }

    /**
     * Moves the database clock forward so that an order accepted next gets a change deadline about {@code window}
     * ahead (the deadline rule of the database, f150_change_deadline). Tests that later move past the deadline then
     * move the clock only a little, so time-based rules unrelated to the deadline (for example the 23-hour limit for
     * resending a PAY.JP request) are not crossed by the move itself. {@code window} must be under 14 hours.
     */
    public static void openFor(PostgreSQLContainer database, JdbcTemplate jdbc, Duration window) {
        if (window.isNegative() || window.compareTo(Duration.ofHours(14)) >= 0) throw new IllegalArgumentException("window");
        LocalDateTime now = now(jdbc);
        LocalDateTime deadline = deadlineIfAcceptedAt(jdbc, now);
        if (Duration.between(now, deadline).compareTo(window) < 0) {
            ShiftableClockPostgres.advance(database, Duration.between(now, deadline.plusSeconds(1)));
            now = now(jdbc);
            deadline = deadlineIfAcceptedAt(jdbc, now);
        }
        LocalDateTime target = deadline.minus(window);
        if (now.isBefore(target)) ShiftableClockPostgres.advance(database, Duration.between(now, target));
    }

    private static LocalDateTime deadlineIfAcceptedAt(JdbcTemplate jdbc, LocalDateTime at) {
        return jdbc.queryForObject("select f150_change_deadline(?)", LocalDateTime.class, at);
    }

    private static LocalDateTime now(JdbcTemplate jdbc) {
        return jdbc.queryForObject("select timezone('Asia/Tokyo',clock_timestamp())", LocalDateTime.class);
    }
}
