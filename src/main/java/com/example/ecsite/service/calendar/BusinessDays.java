package com.example.ecsite.service.calendar;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.EnumSet;
import java.util.Set;

/** Feature150-B: the closed weekdays and dated holidays read for one deadline calculation. */
public record BusinessDays(Set<DayOfWeek> closedWeekdays, Set<LocalDate> holidays) {

    /** No closed weekday and no holiday: every day is a business day (the rule before Feature150). */
    public static final BusinessDays ALL_OPEN = new BusinessDays(EnumSet.noneOf(DayOfWeek.class), Set.of());

    public BusinessDays {
        closedWeekdays = closedWeekdays.isEmpty() ? EnumSet.noneOf(DayOfWeek.class) : EnumSet.copyOf(closedWeekdays);
        holidays = Set.copyOf(holidays);
    }

    public boolean isClosed(LocalDate date) {
        return closedWeekdays.contains(date.getDayOfWeek()) || holidays.contains(date);
    }
}
