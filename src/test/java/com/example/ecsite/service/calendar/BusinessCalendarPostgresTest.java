package com.example.ecsite.service.calendar;

import com.example.ecsite.support.TestPostgres;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.SQLException;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.UUID;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.example.ecsite.support.EmergencyShippingFixtures;

/**
 * Feature150-A: the business calendar (V116) through the service and directly against the database.
 * Each test runs in one rolled-back transaction, so the calendar is empty again for the next test.
 */
@DataJpaTest(properties = {"spring.flyway.enabled=true", "spring.jpa.hibernate.ddl-auto=validate", "spring.sql.init.mode=never"})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import(BusinessCalendarService.class)
@Testcontainers
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class BusinessCalendarPostgresTest {
    @Container static final PostgreSQLContainer POSTGRES = TestPostgres.container()
            .withDatabaseName("feature150_calendar").withUsername("test").withPassword("test");
    @DynamicPropertySource static void database(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", POSTGRES::getJdbcUrl); r.add("spring.datasource.username", POSTGRES::getUsername);
        r.add("spring.datasource.password", POSTGRES::getPassword); r.add("spring.flyway.url", POSTGRES::getJdbcUrl);
        r.add("spring.flyway.user", POSTGRES::getUsername); r.add("spring.flyway.password", POSTGRES::getPassword);
    }
    @Autowired BusinessCalendarService calendar;
    @Autowired JdbcTemplate jdbc;

    EmergencyShippingFixtures.Admin allowed;
    long plain;
    LocalDate today;

    @BeforeEach void setUp() {
        allowed = EmergencyShippingFixtures.permittedAdmin(jdbc, "calendar");
        plain = jdbc.queryForObject("insert into admin_accounts(username,password,enabled,created_at,updated_at) values (?,'unused',true,localtimestamp,localtimestamp) returning id",
                Long.class, "plain-" + UUID.randomUUID());
        today = jdbc.queryForObject("select timezone('Asia/Tokyo', clock_timestamp())::date", LocalDate.class);
    }

    void add(LocalDate date, String name) { calendar.addHoliday(allowed.id(), allowed.username(), date, name); }

    /** A non-cancelled order whose change deadline is 14:00 of the date (a LEGACY row, as the export counts them). */
    void orderDueOn(LocalDate date, String status) {
        long user = jdbc.queryForObject("insert into users(username,password,enabled,created_at,updated_at) values (?,'unused',true,localtimestamp,localtimestamp) returning id",
                Long.class, "calendar-" + UUID.randomUUID());
        jdbc.update("insert into orders(acceptance_mode,user_id,total_amount,status,ordered_at,change_deadline_at) values ('LEGACY',?,100,?,?,?)",
                user, status, date.minusDays(1).atTime(15, 0), date.atTime(14, 0));
    }

    /** A change inserted directly, as any caller other than the service could. */
    void insertChange(String type, LocalDate date, Integer isoDow, String name, long admin) {
        jdbc.update("""
                insert into business_calendar_changes(change_type,holiday_date,iso_dow,name,admin_account_id,admin_username,recording_xid,created_at)
                values (?,?,?,?,?, 'direct', pg_current_xact_id(), clock_timestamp())""", type, date, isoDow, name, admin);
    }

    /** Runs the statement under a savepoint, expects the SQLSTATE and message, and keeps the test transaction usable. */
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

    /** A change the service refuses, under a savepoint (a refusal by the database aborts the test transaction). */
    void refused(String message, ThrowingCallable call) {
        jdbc.execute((ConnectionCallback<Void>) c -> {
            var point = c.setSavepoint();
            try {
                var thrown = assertThatThrownBy(call).isInstanceOf(BusinessCalendarException.class);
                if (message != null) thrown.hasMessage(message);
            } finally { c.rollback(point); }
            return null;
        });
    }

    boolean closed(LocalDate date) { return jdbc.queryForObject("select f150_is_closed(?)", Boolean.class, date); }

    @Test void anEmptyCalendarKeepsEveryDayABusinessDay() {
        assertThat(jdbc.queryForObject("select max(version::int) from flyway_schema_history where success", Integer.class)).isEqualTo(125);
        var view = calendar.view(allowed.id());
        assertThat(view.today()).isEqualTo(today);
        assertThat(view.closedWeekdays()).isEmpty();
        assertThat(view.holidays()).isEmpty();
        assertThat(view.longClosures()).isEmpty();
        assertThat(view.editable()).isTrue();
        assertThat(calendar.view(plain).editable()).isFalse();
        for (int i = 0; i < 7; i++) assertThat(closed(today.plusDays(i))).isFalse();
    }

    @Test void aHolidayIsAddedAndRemovedWithItsHistory() {
        LocalDate date = today.plusDays(10);
        add(date, " 臨時休業 ");
        assertThat(closed(date)).isTrue();
        assertThat(closed(date.plusDays(1))).isFalse();
        var view = calendar.view(allowed.id());
        assertThat(view.holidays()).singleElement().satisfies(h -> {
            assertThat(h.date()).isEqualTo(date); assertThat(h.name()).isEqualTo("臨時休業");
        });
        calendar.removeHoliday(allowed.id(), allowed.username(), date);
        assertThat(closed(date)).isFalse();
        view = calendar.view(allowed.id());
        assertThat(view.holidays()).isEmpty();
        assertThat(view.changes()).extracting(BusinessCalendarService.Change::type).containsExactly("REMOVE_HOLIDAY", "ADD_HOLIDAY");
        assertThat(view.changes()).allSatisfy(c -> {
            assertThat(c.date()).isEqualTo(date); assertThat(c.name()).isEqualTo("臨時休業");
            assertThat(c.username()).isEqualTo(allowed.username());
        });
        assertThat(jdbc.queryForObject("select version from business_calendar_control", Long.class)).isEqualTo(2);
        refused("その日は休業日ではありません。", () -> calendar.removeHoliday(allowed.id(), allowed.username(), date));
        add(date, "臨時休業");
        refused("その日はすでに休業日です。", () -> add(date, "二重"));
    }

    @Test void onlyDatesFromTomorrowUpToTwoYearsAheadChange() {
        String message = "休業日は、明日から2年先までの日付で登録・削除できます。";
        for (LocalDate date : new LocalDate[] {today, today.minusDays(1), today.plusDays(731), null})
            refused(message, () -> add(date, "x"));
        refused("休業日の名前を100文字以内で入力してください。", () -> add(today.plusDays(1), " "));
        refused(null, () -> add(today.plusDays(1), "x".repeat(101)));
        add(today.plusDays(1), "明日");
        add(today.plusDays(730), "2年先");
        // The database decides by its own clock as well.
        rejects("23514", "from tomorrow up to two years ahead", () -> insertChange("ADD_HOLIDAY", today, null, "today", allowed.id()));
        rejects("23514", "from tomorrow up to two years ahead", () -> insertChange("REMOVE_HOLIDAY", today.plusDays(731), null, null, allowed.id()));
    }

    @Test void aDateWithOpenDeadlinesCannotBecomeAHoliday() {
        LocalDate busy = today.plusDays(3), done = today.plusDays(4);
        orderDueOn(busy, "ORDERED");
        orderDueOn(done, "CANCELLED");
        orderDueOn(done, "SHIPPED");
        refused("その日が変更期限の注文があるため、休業日にできません。先に注文を確認してください。", () -> add(busy, "x"));
        rejects("23514", "change deadline on this date", () -> insertChange("ADD_HOLIDAY", busy, null, "x", allowed.id()));
        add(done, "取消と発送済みだけの日");
        assertThat(closed(done)).isTrue();
        orderDueOn(today.plusDays(5), "PAID");
        refused(null, () -> add(today.plusDays(5), "x"));
    }

    @Test void weekdaysCloseAndOpenButOneStaysOpen() {
        calendar.closeWeekday(allowed.id(), allowed.username(), DayOfWeek.SUNDAY);
        LocalDate sunday = today.with(java.time.temporal.TemporalAdjusters.next(DayOfWeek.SUNDAY));
        assertThat(closed(sunday)).isTrue();
        assertThat(closed(sunday.plusDays(1))).isFalse();
        refused("その曜日はすでに休業日です。", () -> calendar.closeWeekday(allowed.id(), allowed.username(), DayOfWeek.SUNDAY));
        refused("その曜日は休業日ではありません。", () -> calendar.openWeekday(allowed.id(), allowed.username(), DayOfWeek.MONDAY));
        for (DayOfWeek d : new DayOfWeek[] {DayOfWeek.MONDAY, DayOfWeek.TUESDAY, DayOfWeek.WEDNESDAY, DayOfWeek.THURSDAY, DayOfWeek.FRIDAY})
            calendar.closeWeekday(allowed.id(), allowed.username(), d);
        refused("すべての曜日を休業日にはできません。", () -> calendar.closeWeekday(allowed.id(), allowed.username(), DayOfWeek.SATURDAY));
        calendar.openWeekday(allowed.id(), allowed.username(), DayOfWeek.MONDAY);
        assertThat(calendar.view(allowed.id()).closedWeekdays()).containsExactlyInAnyOrder(
                DayOfWeek.SUNDAY, DayOfWeek.TUESDAY, DayOfWeek.WEDNESDAY, DayOfWeek.THURSDAY, DayOfWeek.FRIDAY);
        assertThat(closed(sunday.plusDays(1))).isFalse();
    }

    @Test void aWeekdayWithOpenDeadlinesFromTodayCannotClose() {
        // Today's deadlines count: closing today's weekday would stop today's warehouse export (Feature150-C).
        orderDueOn(today, "ORDERED");
        DayOfWeek day = today.getDayOfWeek();
        refused("今日以降にその曜日が変更期限の注文があるため、休業日にできません。先に注文を確認してください。", () -> calendar.closeWeekday(allowed.id(), allowed.username(), day));
        rejects("23514", "change deadline on this weekday", () -> insertChange("CLOSE_WEEKDAY", null, day.getValue(), null, allowed.id()));
        // A past deadline on that weekday does not count.
        DayOfWeek other = day.plus(1);
        orderDueOn(today.minusDays(6), "ORDERED");
        calendar.closeWeekday(allowed.id(), allowed.username(), other);
    }

    @Test void theCalendarNeverClosesMoreThanThirtyDaysInARow() {
        LocalDate first = today.plusDays(20);
        for (int i = 0; i < 30; i++) add(first.plusDays(i), "長期休業");
        refused("休業日が30日を超えて続くため、登録できません。", () -> add(first.plusDays(30), "長期休業"));
        refused(null, () -> add(first.minusDays(1), "長期休業"));
        // A closed weekday next to the run counts too.
        DayOfWeek after = first.plusDays(30).getDayOfWeek();
        refused("休業日が30日を超えて続くため、登録できません。", () -> calendar.closeWeekday(allowed.id(), allowed.username(), after));
        assertThat(calendar.view(allowed.id()).longClosures()).singleElement().satisfies(c -> {
            assertThat(c.first()).isEqualTo(first); assertThat(c.last()).isEqualTo(first.plusDays(29)); assertThat(c.days()).isEqualTo(30);
        });
    }

    @Test void runsFromSixClosedDaysAreReported() {
        LocalDate first = today.plusDays(40);
        for (int i = 0; i < 5; i++) add(first.plusDays(i), "連休");
        assertThat(calendar.view(allowed.id()).longClosures()).isEmpty();
        add(first.plusDays(5), "連休");
        assertThat(calendar.view(allowed.id()).longClosures()).singleElement().satisfies(c -> {
            assertThat(c.first()).isEqualTo(first); assertThat(c.days()).isEqualTo(6);
        });
    }

    @Test void onlyEnabledAdministratorsAllowedToShipUrgentlyChangeIt() {
        LocalDate date = today.plusDays(7);
        String message = "休業日を変更できるのは、出荷の緊急対応の権限を持つ管理者だけです。";
        refused(message, () -> calendar.addHoliday(plain, "plain", date, "x"));
        refused(message, () -> calendar.closeWeekday(plain, "plain", DayOfWeek.SUNDAY));
        rejects("42501", "allowed to ship urgently", () -> insertChange("ADD_HOLIDAY", date, null, "x", plain));
        rejects("42501", "allowed to ship urgently", () -> insertChange("CLOSE_WEEKDAY", null, 7, null, plain));
        jdbc.update("update admin_accounts set enabled=false where id=?", allowed.id());
        rejects("42501", "allowed to ship urgently", () -> insertChange("ADD_HOLIDAY", date, null, "x", allowed.id()));
        assertThat(calendar.view(allowed.id()).editable()).isFalse();
    }

    @Test void theCalendarTablesAreWrittenOnlyThroughChanges() {
        LocalDate date = today.plusDays(9);
        String only = "only through business_calendar_changes";
        rejects("55000", only, () -> jdbc.update("insert into business_holidays(holiday_date,name,recording_xid) values (?, 'x', pg_current_xact_id())", date));
        rejects("55000", only, () -> jdbc.update("insert into business_closed_weekdays(iso_dow,recording_xid) values (7, pg_current_xact_id())"));
        add(date, "臨時休業");
        calendar.closeWeekday(allowed.id(), allowed.username(), DayOfWeek.SUNDAY);
        rejects("55000", only, () -> jdbc.update("update business_holidays set name='y'"));
        rejects("55000", only, () -> jdbc.update("delete from business_holidays"));
        rejects("55000", only, () -> jdbc.update("delete from business_closed_weekdays"));
        rejects("55000", only, () -> jdbc.execute("truncate business_holidays"));
        rejects("55000", only, () -> jdbc.execute("truncate business_closed_weekdays"));
        rejects("55000", only, () -> jdbc.update("delete from business_calendar_control"));
        rejects("55000", "append only", () -> jdbc.update("update business_calendar_changes set admin_username='x'"));
        rejects("55000", "append only", () -> jdbc.update("delete from business_calendar_changes"));
        rejects("55000", only, () -> jdbc.execute("truncate business_calendar_changes cascade"));
        // A change row of the same transaction allows only its own target.
        rejects("55000", only, () -> {
            insertChange("ADD_HOLIDAY", today.plusDays(11), null, "a", allowed.id());
            jdbc.update("insert into business_holidays(holiday_date,name,recording_xid) values (?, 'b', pg_current_xact_id())", today.plusDays(12));
        });
        assertThat(closed(date)).isTrue();
        assertThat(jdbc.queryForObject("select count(*) from business_calendar_changes", Integer.class)).isEqualTo(2);
    }
}
