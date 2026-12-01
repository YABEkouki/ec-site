package com.example.ecsite.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;

import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.example.ecsite.cart.Cart;
import com.example.ecsite.cart.CartItem;
import com.example.ecsite.entity.*;
import com.example.ecsite.entity.Order;
import com.example.ecsite.form.CheckoutForm;
import com.example.ecsite.payment.*;
import com.example.ecsite.repository.*;
import com.example.ecsite.security.AdminUserDetails;
import com.example.ecsite.service.payment.*;

/**
 * Feature150-B: a real formal acceptance (only PaymentGateway mocked) under a business calendar. Today's weekday
 * is closed and tomorrow is a holiday, so at any time of day the deadline is 14:00 of the day after tomorrow,
 * and the order is a same-day emergency candidate today. The calendar is emptied again afterwards.
 */
@SpringBootTest(properties = {"logging.level.root=WARN", "spring.jpa.show-sql=false"})
@ActiveProfiles("test")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@com.example.ecsite.support.CaptureConnectionTest
class OrderAcceptanceCalendarPostgresTest {

    private static final ZoneId TOKYO = ZoneId.of("Asia/Tokyo");
    @Autowired OrderService orderService;
    @Autowired OrderDeadlineCalculator deadlines;
    @Autowired OrderShippingPreparationService preparation;
    @Autowired PaymentAuthorizationService authorization;
    @Autowired com.example.ecsite.service.calendar.BusinessCalendarService calendar;
    @Autowired OrderRepository orders;
    @Autowired UserRepository users;
    @Autowired AdminAccountRepository admins;
    @Autowired CategoryRepository categories;
    @Autowired ProductRepository products;
    @Autowired TaxCategoryService taxes;
    @Autowired PlatformTransactionManager manager;
    @Autowired JdbcTemplate jdbc;
    @Autowired PaymentCaptureService capture;
    @MockitoBean PaymentGateway gateway;

    @AfterEach void cleanup() { SecurityContextHolder.clearContext(); }

    @Test void aFormalAcceptanceTakesTheNextBusinessDayAndIsASameDayEmergencyCandidate() {
        var admin = com.example.ecsite.support.EmergencyShippingFixtures.permittedAdmin(jdbc, "f150-calendar");
        java.time.LocalDate today = dbNow().toLocalDate();
        java.time.DayOfWeek weekday = today.getDayOfWeek();
        calendar.closeWeekday(admin.id(), admin.username(), weekday);
        calendar.addHoliday(admin.id(), admin.username(), today.plusDays(1), "臨時休業");
        try {
            var f = checkout();
            result(f, AuthorizationResultStatus.AUTHORIZED);
            assertThat(authorization.refreshAuthorization(f.order(), f.payment()).status()).isEqualTo(AuthorizationResultStatus.AUTHORIZED);
            LocalDateTime acceptedAt = date(f.order(), "accepted_at");
            LocalDateTime deadline = date(f.order(), "change_deadline_at");
            if (!acceptedAt.toLocalDate().equals(today)) return; // the run crossed midnight; nothing time-stable to assert
            assertThat(deadline).isEqualTo(today.plusDays(2).atTime(14, 0)).isEqualTo(deadlines.calculate(acceptedAt));
            assertThat(jdbc.queryForObject("select change_deadline_at from order_acceptances where order_id=?", LocalDateTime.class, f.order()))
                    .isEqualTo(deadline);
            // Same-day emergency today, whatever the time (V117 and the application agree).
            AdminAccount shipper = authenticateAdmin();
            var started = com.example.ecsite.support.EmergencyShippingFixtures.start(preparation, jdbc, f.order());
            assertThat(started.status()).isEqualTo(ShippingPreparationStartResult.Status.STARTED);
            assertThat(jdbc.queryForMap("select mode,observed_before_deadline from emergency_shipping_preparations where order_id=?", f.order()))
                    .containsEntry("mode", "SAME_DAY").containsEntry("observed_before_deadline", true);
            // Feature154-B: the same production-shaped order is shipped and its active payment captured.
            assertThat(order(f.order())).containsEntry("active_payment_id", f.payment());
            when(gateway.capture(any())).thenReturn(new CaptureResult(CaptureResultStatus.CAPTURED, f.provider(), null, null));
            capture.captureForShipment(f.order(), shipper.getId(), shipper.getUsername(), "f154 production shape");
            assertThat(order(f.order())).containsEntry("status", "SHIPPED").containsEntry("shipment_capture_payment_id", f.payment())
                    .containsEntry("acceptance_mode", "AUTHORIZED_ACCEPTANCE");
            assertThat(jdbc.queryForObject("select status from payments where id=?", String.class, f.payment())).isEqualTo("CAPTURED");
            assertThat(jdbc.queryForObject("select count(*) from payment_transactions where payment_id=? and transaction_type='CAPTURE' and status='SUCCEEDED'",
                    Integer.class, f.payment())).isOne();
        } finally {
            calendar.removeHoliday(admin.id(), admin.username(), today.plusDays(1));
            calendar.openWeekday(admin.id(), admin.username(), weekday);
        }
        assertThat(jdbc.queryForObject("select count(*) from business_holidays", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from business_closed_weekdays", Integer.class)).isZero();
    }

    private Fixture checkout() {
        SecurityContextHolder.clearContext();
        long[] seed = tx(() -> {
            var now = orders.findCurrentTimeInTokyo(); String unique = UUID.randomUUID().toString();
            User user = new User(); user.setUsername("f127-" + unique); user.setPassword("test"); user.setEnabled(true);
            user.setCreatedAt(now); user.setUpdatedAt(now); users.saveAndFlush(user);
            var category = categories.saveAndFlush(new Category(unique));
            Product product = new Product(); product.setName("f127 product"); product.setPrice(1000); product.setStock(10);
            product.setCategory(category); product.setTaxCategory(taxes.findStandardTaxCategory()); products.saveAndFlush(product);
            return new long[] {user.getId(), product.getId()};
        });
        Cart cart = new Cart(); cart.addItem(new CartItem(seed[1], "f127 product", 1000, 1));
        Order created = orderService.createOrder(seed[0], "customer", cart, address());
        String provider = "pfw_flow_f127_" + UUID.randomUUID();
        when(gateway.prepareAuthorization(any())).thenReturn(new AuthorizationPreparation(provider, "test-secret"));
        var prepared = authorization.prepareAuthorization(created);
        return new Fixture(created.getId(), prepared.paymentId(), provider);
    }

    private void result(Fixture f, AuthorizationResultStatus status) {
        String code = status == AuthorizationResultStatus.FAILED ? "card_declined" : null;
        when(gateway.retrieveAuthorization(f.provider())).thenReturn(new AuthorizationRecovery(
                new AuthorizationResult(status, f.provider(), code, code), null));
    }

    private AdminAccount authenticateAdmin() {
        var now = orders.findCurrentTimeInTokyo();
        AdminAccount admin = tx(() -> {
            AdminAccount a = new AdminAccount(); a.setUsername("f127-admin-" + UUID.randomUUID()); a.setPassword("test");
            a.setEnabled(true); a.setCreatedAt(now); a.setUpdatedAt(now); var saved = admins.saveAndFlush(a); com.example.ecsite.support.EmergencyShippingFixtures.grant(jdbc, saved.getId()); return saved;
        });
        var details = new AdminUserDetails(admin.getId(), admin.getUsername(), "test", true, List.of(new SimpleGrantedAuthority("ROLE_ADMIN")));
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(details, "", details.getAuthorities()));
        return admin;
    }

    private CheckoutForm address() {
        CheckoutForm f = new CheckoutForm(); f.setShippingName("customer"); f.setShippingPostalCode("100-0001");
        f.setShippingPrefecture("東京都"); f.setShippingCity("千代田区"); f.setShippingAddressLine("1-1"); f.setShippingPhone("0312345678");
        return f;
    }

    private long authorizationTransaction(Fixture f) {
        return jdbc.queryForObject("select id from payment_transactions where payment_id=? and transaction_type='AUTHORIZE'", Long.class, f.payment());
    }
    private int acceptanceCount(long order) {
        return jdbc.queryForObject("select count(*) from order_acceptances where order_id=?", Integer.class, order);
    }
    private Map<String, Object> order(long id) { return jdbc.queryForMap("select * from orders where id=?", id); }
    private LocalDateTime date(long id, String column) {
        return jdbc.queryForObject("select " + column + " from orders where id=?", LocalDateTime.class, id);
    }
    private LocalDateTime dbNow() { return jdbc.queryForObject("select timezone('Asia/Tokyo',clock_timestamp())", LocalDateTime.class); }
    private <T> T tx(Supplier<T> action) { return new TransactionTemplate(manager).execute(s -> action.get()); }

    record Fixture(long order, long payment, String provider) {}
}
