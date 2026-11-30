package com.example.ecsite.service.calendar;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.List;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Feature150-B: reads the business calendar (V116) for deadline calculations. */
@Component
public class BusinessDaysReader {

    private final JdbcTemplate jdbc;

    public BusinessDaysReader(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Plain read of the closed weekdays and of the holidays from {@code first} to {@code last}. */
    public BusinessDays read(LocalDate first, LocalDate last) {
        List<Integer> weekdays = jdbc.queryForList("select iso_dow from business_closed_weekdays", Integer.class);
        var closed = new HashSet<DayOfWeek>();
        for (Integer dow : weekdays) closed.add(DayOfWeek.of(dow));
        var holidays = new HashSet<>(jdbc.queryForList(
                "select holiday_date from business_holidays where holiday_date between ? and ?", LocalDate.class, first, last));
        return new BusinessDays(closed, holidays);
    }

    /**
     * Formal acceptance: share-locks the calendar control row (the caller already holds the Order lock),
     * then reads. A calendar change locks the same row for update, so it waits for this transaction and
     * then sees its deadline; this read waits for a pending change and sees it.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public BusinessDays readLocked(LocalDate first, LocalDate last) {
        jdbc.queryForObject("select version from business_calendar_control where id=1 for share", Long.class);
        return read(first, last);
    }
}
