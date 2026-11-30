package com.example.ecsite.service.calendar;

import java.sql.SQLException;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Feature150-A: the business calendar (docs/feature150/holiday-calendar.md ch.6.2).
 *
 * Every change appends one row to business_calendar_changes; V116 checks the administrator and the rules under the
 * calendar lock and applies it. The checks here only give the administrator a clear message first.
 */
@Service
public class BusinessCalendarService {

    public record Holiday(LocalDate date, String name) {}

    public record Change(OffsetDateTime at, String type, LocalDate date, Integer isoDow, String name, String username) {}

    /** A run of consecutive closed days. */
    public record Closure(LocalDate first, LocalDate last, int days) {}

    public record View(LocalDate today, Set<DayOfWeek> closedWeekdays, List<Holiday> holidays, List<Closure> longClosures,
            List<Change> changes, boolean editable) {}

    /** Feature150 design 4.7: warn from this many closed days in a row (the authorization may run short). */
    public static final int LONG_CLOSURE_DAYS = 6;
    static final int HORIZON_DAYS = 730;
    static final int NAME_LENGTH = 100;

    private final JdbcTemplate jdbc;

    public BusinessCalendarService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(readOnly = true)
    public View view(long accountId) {
        LocalDate today = today();
        Set<DayOfWeek> closed = closedWeekdays();
        List<Holiday> holidays = jdbc.query(
                "select holiday_date, name from business_holidays where holiday_date >= ? order by holiday_date",
                (r, i) -> new Holiday(r.getObject("holiday_date", LocalDate.class), r.getString("name")), today);
        List<Change> changes = jdbc.query("""
                select created_at, change_type, holiday_date, iso_dow, name, admin_username
                from business_calendar_changes order by id desc limit 50
                """, (r, i) -> new Change(r.getObject("created_at", OffsetDateTime.class), r.getString("change_type"),
                r.getObject("holiday_date", LocalDate.class), (Integer) r.getObject("iso_dow", Integer.class),
                r.getString("name"), r.getString("admin_username")));
        return new View(today, closed, holidays, longClosures(today, closed, holidays), changes, allowed(accountId));
    }

    @Transactional
    public void addHoliday(long accountId, String username, LocalDate date, String name) {
        requireAllowed(accountId);
        String trimmed = name == null ? "" : name.strip();
        if (trimmed.isEmpty() || trimmed.length() > NAME_LENGTH)
            throw new BusinessCalendarException("休業日の名前を" + NAME_LENGTH + "文字以内で入力してください。");
        requireChangeableDate(date);
        record(accountId, username, "ADD_HOLIDAY", date, null, trimmed);
    }

    @Transactional
    public void removeHoliday(long accountId, String username, LocalDate date) {
        requireAllowed(accountId);
        requireChangeableDate(date);
        record(accountId, username, "REMOVE_HOLIDAY", date, null, null);
    }

    @Transactional
    public void closeWeekday(long accountId, String username, DayOfWeek day) {
        requireAllowed(accountId);
        record(accountId, username, "CLOSE_WEEKDAY", null, requireDay(day), null);
    }

    @Transactional
    public void openWeekday(long accountId, String username, DayOfWeek day) {
        requireAllowed(accountId);
        record(accountId, username, "OPEN_WEEKDAY", null, requireDay(day), null);
    }

    /** Runs of at least {@link #LONG_CLOSURE_DAYS} closed days from today over the registration horizon. */
    static List<Closure> longClosures(LocalDate today, Set<DayOfWeek> closedWeekdays, List<Holiday> holidays) {
        Set<LocalDate> dated = new HashSet<>();
        holidays.forEach(h -> dated.add(h.date()));
        List<Closure> result = new ArrayList<>();
        LocalDate first = null;
        int run = 0;
        LocalDate last = today.plusDays(HORIZON_DAYS + 31L);
        for (LocalDate d = today; !d.isAfter(last) || run > 0; d = d.plusDays(1)) {
            if (closedWeekdays.contains(d.getDayOfWeek()) || dated.contains(d)) {
                if (run == 0) first = d;
                run++;
                continue;
            }
            if (run >= LONG_CLOSURE_DAYS) result.add(new Closure(first, d.minusDays(1), run));
            run = 0;
        }
        return result;
    }

    private void record(long accountId, String username, String type, LocalDate date, Integer isoDow, String name) {
        try {
            jdbc.update("""
                    insert into business_calendar_changes(change_type, holiday_date, iso_dow, name, admin_account_id,
                        admin_username, recording_xid, created_at)
                    values (?, ?, ?, ?, ?, ?, pg_current_xact_id(), clock_timestamp())
                    """, type, date, isoDow, name, accountId, username);
        } catch (DataAccessException e) {
            throw translate(e);
        }
    }

    private Set<DayOfWeek> closedWeekdays() {
        Set<DayOfWeek> closed = EnumSet.noneOf(DayOfWeek.class);
        jdbc.queryForList("select iso_dow from business_closed_weekdays", Integer.class)
                .forEach(d -> closed.add(DayOfWeek.of(d)));
        return closed;
    }

    private LocalDate today() {
        return jdbc.queryForObject("select timezone('Asia/Tokyo', clock_timestamp())::date", LocalDate.class);
    }

    private boolean allowed(long accountId) {
        return Boolean.TRUE.equals(jdbc.query(
                "select emergency_shipping_allowed and enabled from admin_accounts where id = ?",
                r -> r.next() ? r.getBoolean(1) : Boolean.FALSE, accountId));
    }

    private void requireAllowed(long accountId) {
        if (!allowed(accountId))
            throw new BusinessCalendarException("休業日を変更できるのは、出荷の緊急対応の権限を持つ管理者だけです。");
    }

    private void requireChangeableDate(LocalDate date) {
        LocalDate today = today();
        if (date == null || !date.isAfter(today) || date.isAfter(today.plusDays(HORIZON_DAYS)))
            throw new BusinessCalendarException("休業日は、明日から2年先までの日付で登録・削除できます。");
    }

    private static int requireDay(DayOfWeek day) {
        if (day == null) throw new BusinessCalendarException("曜日を選んでください。");
        return day.getValue();
    }

    private static final Map<String, String> MESSAGES = Map.of(
            "already a holiday", "その日はすでに休業日です。",
            "not a holiday", "その日は休業日ではありません。",
            "deadline on this date", "その日が変更期限の注文があるため、休業日にできません。先に注文を確認してください。",
            "deadline on this weekday", "今日以降にその曜日が変更期限の注文があるため、休業日にできません。先に注文を確認してください。",
            "already closed", "その曜日はすでに休業日です。",
            "not closed", "その曜日は休業日ではありません。",
            "At least one weekday", "すべての曜日を休業日にはできません。",
            "more than 30 days", "休業日が30日を超えて続くため、登録できません。",
            "two years ahead", "休業日は、明日から2年先までの日付で登録・削除できます。");

    private static RuntimeException translate(DataAccessException e) {
        Throwable cause = e.getMostSpecificCause();
        String state = cause instanceof SQLException sql ? sql.getSQLState() : null;
        String message = String.valueOf(cause.getMessage());
        if ("42501".equals(state))
            return new BusinessCalendarException("休業日を変更できるのは、出荷の緊急対応の権限を持つ管理者だけです。");
        for (var entry : MESSAGES.entrySet()) {
            if ("23514".equals(state) && message.contains(entry.getKey())) return new BusinessCalendarException(entry.getValue());
        }
        return e;
    }
}
