package com.example.ecsite.service.calendar;

import com.example.ecsite.support.TestPostgres;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.MonthDay;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import javax.sql.DataSource;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.example.ecsite.service.OrderDeadlineCalculator;
import com.example.ecsite.support.EmergencyShippingFixtures;

/**
 * Feature150-B: the change deadline follows the business calendar in the application and in V117, and a
 * formal acceptance and a calendar change are ordered by the calendar control row. Tests in the test
 * transaction roll back; the two lock-order tests commit on their own connections and empty the calendar again.
 */
@DataJpaTest(properties = {"spring.flyway.enabled=true", "spring.jpa.hibernate.ddl-auto=validate", "spring.sql.init.mode=never"})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({BusinessCalendarService.class, BusinessDaysReader.class, OrderDeadlineCalculator.class})
@Testcontainers
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class OrderDeadlineCalendarPostgresTest {
    @Container static final PostgreSQLContainer POSTGRES = TestPostgres.container()
            .withDatabaseName("feature150_deadline").withUsername("test").withPassword("test");
    @DynamicPropertySource static void database(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", POSTGRES::getJdbcUrl); r.add("spring.datasource.username", POSTGRES::getUsername);
        r.add("spring.datasource.password", POSTGRES::getPassword); r.add("spring.flyway.url", POSTGRES::getJdbcUrl);
        r.add("spring.flyway.user", POSTGRES::getUsername); r.add("spring.flyway.password", POSTGRES::getPassword);
    }
    @Autowired BusinessCalendarService calendar;
    @Autowired OrderDeadlineCalculator deadlines;
    @Autowired JdbcTemplate jdbc;
    @Autowired DataSource dataSource;
    @Autowired PlatformTransactionManager manager;

    EmergencyShippingFixtures.Admin allowed;
    LocalDate today;

    @BeforeEach void setUp() {
        allowed = EmergencyShippingFixtures.permittedAdmin(jdbc, "deadline");
        today = jdbc.queryForObject("select timezone('Asia/Tokyo', clock_timestamp())::date", LocalDate.class);
        assertThat(jdbc.queryForObject("select count(*) from business_holidays", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from business_closed_weekdays", Integer.class)).isZero();
    }

    LocalDateTime databaseDeadline(LocalDateTime acceptedAt) {
        return jdbc.queryForObject("select f150_change_deadline(?::timestamp)", LocalDateTime.class, acceptedAt);
    }
    LocalDateTime dbNow() { return jdbc.queryForObject("select timezone('Asia/Tokyo', clock_timestamp())", LocalDateTime.class); }

    /** A formally accepting order that is not accepted yet (no deadline). */
    long unacceptedOrder() {
        long user = jdbc.queryForObject("insert into users(username,password,enabled,created_at,updated_at) values (?,'unused',true,localtimestamp,localtimestamp) returning id",
                Long.class, "deadline-" + UUID.randomUUID());
        return jdbc.queryForObject("insert into orders(user_id,total_amount,status,ordered_at,acceptance_mode) "
                + "values (?,100,'ORDERED',timezone('Asia/Tokyo',clock_timestamp()),'AUTHORIZED_ACCEPTANCE') returning id", Long.class, user);
    }

    void rejects(String state, String message, ThrowingCallable call) {
        jdbc.execute((ConnectionCallback<Void>) c -> {
            var point = c.setSavepoint();
            try {
                assertThatThrownBy(call).satisfies(e -> {
                    Throwable t = e; while (t != null && !(t instanceof SQLException)) t = t.getCause();
                    assertThat(t).as("SQLException in %s", e).isNotNull();
                    assertThat(((SQLException) t).getSQLState()).isEqualTo(state);
                    assertThat(t.getMessage()).contains(message);
                });
            } finally { c.rollback(point); }
            return null;
        });
    }

    @Test void theApplicationAndTheDatabaseComputeTheSameDeadline() {
        // An empty calendar keeps the V81 rule.
        LocalDate monday = today.plusDays(60).with(java.time.temporal.TemporalAdjusters.nextOrSame(DayOfWeek.MONDAY));
        assertThat(databaseDeadline(monday.atTime(13, 59, 59, 999_999_000))).isEqualTo(monday.atTime(14, 0));
        assertThat(databaseDeadline(monday.atTime(14, 0))).isEqualTo(monday.plusDays(1).atTime(14, 0));
        assertThat(databaseDeadline((LocalDateTime) null)).isNull();

        calendar.closeWeekday(allowed.id(), allowed.username(), DayOfWeek.SATURDAY);
        calendar.closeWeekday(allowed.id(), allowed.username(), DayOfWeek.SUNDAY);
        LocalDate wednesday = monday.plusDays(2);
        calendar.addHoliday(allowed.id(), allowed.username(), wednesday, "臨時休業");
        // The first year-end closure 12/29..1/3 after the weeks above (always within the two years ahead).
        LocalDate yearEnd = MonthDay.of(12, 29).atYear(today.getYear());
        while (!yearEnd.isAfter(monday.plusDays(14))) yearEnd = yearEnd.plusYears(1);
        for (LocalDate d = yearEnd; !d.isAfter(yearEnd.plusDays(5)); d = d.plusDays(1)) {
            calendar.addHoliday(allowed.id(), allowed.username(), d, "年末年始");
        }

        // Fixed expectations: Friday after 14:00 -> Monday; Tuesday after 14:00 -> Thursday (Wednesday closed);
        // a closed Saturday morning -> Monday; the year-end closure -> the first open day after 1/3.
        LocalDate friday = monday.minusDays(3);
        assertThat(databaseDeadline(friday.atTime(14, 0))).isEqualTo(monday.atTime(14, 0));
        assertThat(databaseDeadline(friday.plusDays(1).atTime(9, 0))).isEqualTo(monday.atTime(14, 0));
        assertThat(databaseDeadline(monday.plusDays(1).atTime(15, 0))).isEqualTo(monday.plusDays(3).atTime(14, 0));
        assertThat(databaseDeadline(wednesday.atTime(10, 0))).isEqualTo(monday.plusDays(3).atTime(14, 0));
        LocalDate firstOpen = yearEnd.plusDays(6);
        while (firstOpen.getDayOfWeek() == DayOfWeek.SATURDAY || firstOpen.getDayOfWeek() == DayOfWeek.SUNDAY) firstOpen = firstOpen.plusDays(1);
        assertThat(databaseDeadline(yearEnd.minusDays(1).atTime(14, 0))).isEqualTo(firstOpen.atTime(14, 0));
        assertThat(databaseDeadline(yearEnd.plusDays(2).atTime(10, 0))).isEqualTo(firstOpen.atTime(14, 0));

        // The application reads the same calendar (in this transaction) and gives the same deadline everywhere.
        List<LocalDateTime> times = new ArrayList<>();
        List<LocalDate> days = new ArrayList<>();
        for (int i = -4; i <= 8; i++) days.add(monday.plusDays(i));
        for (int i = -3; i <= 10; i++) days.add(yearEnd.plusDays(i));
        for (LocalDate d : days) {
            for (LocalTime t : List.of(LocalTime.MIDNIGHT, LocalTime.of(13, 59, 59, 999_999_000), LocalTime.of(14, 0), LocalTime.of(23, 59, 59, 999_999_000))) {
                times.add(d.atTime(t));
            }
        }
        for (LocalDateTime at : times) {
            LocalDateTime expected = databaseDeadline(at);
            assertThat(deadlines.calculate(at)).as("accepted %s", at).isEqualTo(expected);
            assertThat(deadlines.calculateForAcceptance(at)).as("accepted %s", at).isEqualTo(expected);
            assertThat(expected).isAfter(at);
            assertThat(expected.toLocalTime()).isEqualTo(LocalTime.of(14, 0));
            assertThat(jdbc.queryForObject("select f150_is_closed(?)", Boolean.class, expected.toLocalDate())).isFalse();
        }
    }

    @Test void theDatabaseAcceptsOnlyTheCalendarDeadlineAndTheSameDayRuleFollowsIt() {
        // Today's weekday closed and tomorrow a holiday: whatever the time now, the deadline is the day after tomorrow.
        calendar.closeWeekday(allowed.id(), allowed.username(), today.getDayOfWeek());
        calendar.addHoliday(allowed.id(), allowed.username(), today.plusDays(1), "臨時休業");
        LocalDateTime expected = today.plusDays(2).atTime(14, 0);
        long order = unacceptedOrder();
        String accept = "update orders set accepted_at=timezone('Asia/Tokyo',clock_timestamp()), change_deadline_at=? where id=?";

        // The rule before Feature150 and any other day are refused.
        LocalDateTime now = dbNow();
        LocalDateTime oldRule = now.toLocalTime().isBefore(LocalTime.of(14, 0)) ? today.atTime(14, 0) : today.plusDays(1).atTime(14, 0);
        rejects("23514", "The change deadline must be 14:00 of the acceptance business day or of the next business day",
                () -> jdbc.update(accept, oldRule, order));
        rejects("23514", "The change deadline must be 14:00", () -> jdbc.update(accept, expected.plusDays(1), order));
        rejects("23514", "The change deadline must be 14:00", () -> jdbc.update(accept, expected.minusMinutes(1), order));

        assertThat(deadlines.calculateForAcceptance(now)).isEqualTo(expected);
        assertThat(jdbc.update(accept, expected, order)).isOne();
        assertThat(jdbc.queryForObject("select change_deadline_at from orders where id=?", LocalDateTime.class, order)).isEqualTo(expected);

        // Accepted before 14:00 too, the deadline is on a later day, so a same-day emergency is allowed today (V117).
        jdbc.update("""
                insert into emergency_shipping_preparations(order_id,admin_account_id,admin_username,reason,prepared_at,
                    order_status,content_revision,total_amount,change_deadline_at,created_at,mode)
                values (?,?,?,'same day',timezone('Asia/Tokyo',clock_timestamp()),'ORDERED',0,0,localtimestamp,localtimestamp,'SAME_DAY')""",
                order, allowed.id(), allowed.username());
        assertThat(jdbc.queryForMap("select mode,change_deadline_at,observed_before_deadline from emergency_shipping_preparations where order_id=?", order))
                .containsEntry("mode", "SAME_DAY").containsEntry("observed_before_deadline", true)
                .containsEntry("change_deadline_at", java.sql.Timestamp.valueOf(expected));
    }

    /** Waits until a session waits for a lock while running a statement that contains the text. */
    void awaitLockWait(JdbcTemplate watch, String statement) throws InterruptedException {
        for (int i = 0; i < 200; i++) {
            Integer waiting = watch.queryForObject("select count(*) from pg_stat_activity where wait_event_type='Lock' and query like ?",
                    Integer.class, "%" + statement + "%");
            if (waiting != null && waiting > 0) return;
            Thread.sleep(50);
        }
        throw new AssertionError("no session waits on: " + statement);
    }

    JdbcTemplate on(Connection c) { return new JdbcTemplate(new SingleConnectionDataSource(c, true)); }

    void change(JdbcTemplate on, EmergencyShippingFixtures.Admin admin, String type, LocalDate date, Integer dow, String name) {
        on.update("""
                insert into business_calendar_changes(change_type,holiday_date,iso_dow,name,admin_account_id,admin_username,recording_xid,created_at)
                values (?,?,?,?,?,?,pg_current_xact_id(),clock_timestamp())""", type, date, dow, name, admin.id(), admin.username());
    }

    /**
     * V117 alone (without the application's lock): an acceptance written directly waits in the trigger for a pending
     * calendar change, and the deadline computed before the change no longer matches, so it is refused.
     */
    @Test void aDirectAcceptanceWaitsInTheDatabaseAndAStaleDeadlineIsRefused() throws Exception {
        var pool = Executors.newSingleThreadExecutor();
        try (Connection changing = dataSource.getConnection(); Connection accepting = dataSource.getConnection();
                Connection watching = dataSource.getConnection()) {
            JdbcTemplate accept = on(accepting);
            long user = accept.queryForObject("insert into users(username,password,enabled,created_at,updated_at) values (?,'unused',true,localtimestamp,localtimestamp) returning id",
                    Long.class, "direct-" + UUID.randomUUID());
            long order = accept.queryForObject("insert into orders(user_id,total_amount,status,ordered_at,acceptance_mode) "
                    + "values (?,100,'ORDERED',timezone('Asia/Tokyo',clock_timestamp()),'AUTHORIZED_ACCEPTANCE') returning id", Long.class, user);
            accepting.setAutoCommit(false);
            changing.setAutoCommit(false);
            JdbcTemplate change = on(changing);
            var admin = EmergencyShippingFixtures.permittedAdmin(change, "lock-c");
            int dow = today.getDayOfWeek().getValue();
            try {
                change(change, admin, "CLOSE_WEEKDAY", null, dow, null);
                change(change, admin, "ADD_HOLIDAY", today.plusDays(1), null, "臨時休業");
                var accepted = pool.submit(() -> accept.update("update orders set accepted_at=timezone('Asia/Tokyo',clock_timestamp()), "
                        + "change_deadline_at=f150_change_deadline(timezone('Asia/Tokyo',clock_timestamp())) where id=?", order));
                awaitLockWait(on(watching), "update orders set accepted_at");
                assertThat(accepted.isDone()).isFalse();
                changing.commit();
                assertThatThrownBy(() -> accepted.get(30, TimeUnit.SECONDS)).isInstanceOf(ExecutionException.class)
                        .hasMessageContaining("The change deadline must be 14:00");
                accepting.rollback();
            } finally {
                emptyCalendar(changing, change, admin, dow);
            }
            assertThat(jdbc.queryForObject("select accepted_at is null and change_deadline_at is null from orders where id=?", Boolean.class, order)).isTrue();
        } finally {
            pool.shutdownNow();
        }
    }

    /** Rolls back what is pending and removes the committed closures of the lock-order tests. */
    void emptyCalendar(Connection changing, JdbcTemplate change, EmergencyShippingFixtures.Admin admin, int dow) throws SQLException {
        changing.rollback();
        if (change.queryForObject("select count(*) from business_holidays where holiday_date=?", Integer.class, today.plusDays(1)) > 0) {
            change(change, admin, "REMOVE_HOLIDAY", today.plusDays(1), null, null);
        }
        if (change.queryForObject("select count(*) from business_closed_weekdays where iso_dow=?", Integer.class, dow) > 0) {
            change(change, admin, "OPEN_WEEKDAY", null, dow, null);
        }
        changing.commit();
    }

    @Test void anAcceptanceWaitsForAPendingCalendarChangeAndUsesIt() throws Exception {
        var pool = Executors.newSingleThreadExecutor();
        try (Connection changing = dataSource.getConnection(); Connection watching = dataSource.getConnection()) {
            changing.setAutoCommit(false);
            JdbcTemplate change = on(changing);
            var admin = EmergencyShippingFixtures.permittedAdmin(change, "lock-a");
            int dow = today.getDayOfWeek().getValue();
            try {
                change(change, admin, "CLOSE_WEEKDAY", null, dow, null);
                change(change, admin, "ADD_HOLIDAY", today.plusDays(1), null, "臨時休業");
                // The acceptance side (with the calculator, in its own transaction) waits for the change's lock.
                var accepted = pool.submit(() -> new TransactionTemplate(manager).execute(s -> {
                    LocalDateTime at = jdbc.queryForObject("select timezone('Asia/Tokyo', clock_timestamp())", LocalDateTime.class);
                    return deadlines.calculateForAcceptance(at);
                }));
                awaitLockWait(on(watching), "business_calendar_control where id=1 for share");
                assertThat(accepted.isDone()).isFalse();
                changing.commit();
                // After the change commits, the acceptance sees it.
                assertThat(accepted.get(30, TimeUnit.SECONDS)).isEqualTo(today.plusDays(2).atTime(14, 0));
            } finally {
                // Empty the calendar again (only what was committed).
                changing.rollback();
                if (change.queryForObject("select count(*) from business_holidays where holiday_date=?", Integer.class, today.plusDays(1)) > 0) {
                    change(change, admin, "REMOVE_HOLIDAY", today.plusDays(1), null, null);
                }
                if (change.queryForObject("select count(*) from business_closed_weekdays where iso_dow=?", Integer.class, dow) > 0) {
                    change(change, admin, "OPEN_WEEKDAY", null, dow, null);
                }
                changing.commit();
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test void aCalendarChangeWaitsForAPendingAcceptanceAndThenRefusesItsDate() throws Exception {
        // A date at least 20 days ahead, on a weekday other than today's and not on a weekend, so that the
        // order committed here never blocks the weekday changes of the other tests.
        LocalDate date = today.plusDays(20);
        while (date.getDayOfWeek() == today.getDayOfWeek() || date.getDayOfWeek().getValue() >= 6) date = date.plusDays(1);
        LocalDate due = date;
        var pool = Executors.newSingleThreadExecutor();
        try (Connection accepting = dataSource.getConnection(); Connection changing = dataSource.getConnection();
                Connection watching = dataSource.getConnection()) {
            changing.setAutoCommit(true);
            var admin = EmergencyShippingFixtures.permittedAdmin(on(changing), "lock-b");
            changing.setAutoCommit(false);
            accepting.setAutoCommit(false);
            JdbcTemplate accept = on(accepting);
            // The acceptance side: the calendar row share-locked as in BusinessDaysReader.readLocked, then an order
            // whose deadline falls on the date (written as a LEGACY row; a full acceptance needs a PAY.JP authorization).
            accept.queryForObject("select version from business_calendar_control where id=1 for share", Long.class);
            long user = accept.queryForObject("insert into users(username,password,enabled,created_at,updated_at) values (?,'unused',true,localtimestamp,localtimestamp) returning id",
                    Long.class, "lock-b-" + UUID.randomUUID());
            accept.update("insert into orders(acceptance_mode,user_id,total_amount,status,ordered_at,change_deadline_at) values ('LEGACY',?,100,'ORDERED',?,?)",
                    user, due.minusDays(1).atTime(15, 0), due.atTime(14, 0));
            var adding = pool.submit(() -> { change(on(changing), admin, "ADD_HOLIDAY", due, null, "臨時休業"); return null; });
            awaitLockWait(on(watching), "insert into business_calendar_changes");
            assertThat(adding.isDone()).isFalse();
            accepting.commit();
            assertThatThrownBy(() -> adding.get(30, TimeUnit.SECONDS)).isInstanceOf(ExecutionException.class)
                    .hasMessageContaining("Orders already have their change deadline on this date");
            changing.rollback();
        } finally {
            pool.shutdownNow();
        }
        assertThat(jdbc.queryForObject("select f150_is_closed(?)", Boolean.class, due)).isFalse();
    }
}
