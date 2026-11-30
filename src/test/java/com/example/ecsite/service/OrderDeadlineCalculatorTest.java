package com.example.ecsite.service;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import com.example.ecsite.service.calendar.BusinessDays;

class OrderDeadlineCalculatorTest {

    private final OrderDeadlineCalculator calculator =
            new OrderDeadlineCalculator(LocalTime.of(14, 0));

    @Test
    void calculate_締切時刻より前なら当日の締切時刻を返す() {

        LocalDateTime orderedAt =
                LocalDateTime.of(2026, 9, 28, 13, 59, 59);

        LocalDateTime result = calculator.calculate(orderedAt);

        assertEquals(
                LocalDateTime.of(2026, 9, 28, 14, 0),
                result);
    }

    @Test
    void calculate_締切時刻ちょうどなら翌日の締切時刻を返す() {

        LocalDateTime orderedAt =
                LocalDateTime.of(2026, 9, 28, 14, 0);

        LocalDateTime result = calculator.calculate(orderedAt);

        assertEquals(
                LocalDateTime.of(2026, 9, 29, 14, 0),
                result);
    }

    @Test
    void calculate_締切時刻より後なら翌日の締切時刻を返す() {

        LocalDateTime orderedAt =
                LocalDateTime.of(2026, 9, 28, 14, 0, 1);

        LocalDateTime result = calculator.calculate(orderedAt);

        assertEquals(
                LocalDateTime.of(2026, 9, 29, 14, 0),
                result);
    }

    /**
     * Feature150-B: Saturdays and Sundays closed, the 2026-12-29..2027-01-03 year-end closure,
     * and 2026-12-23 (Wednesday) as a holiday. 2026-12-18 is a Friday.
     */
    private static final BusinessDays CALENDAR = calendar();

    private static BusinessDays calendar() {
        Set<LocalDate> holidays = new HashSet<>();
        holidays.add(LocalDate.of(2026, 12, 23));
        for (LocalDate d = LocalDate.of(2026, 12, 29); !d.isAfter(LocalDate.of(2027, 1, 3)); d = d.plusDays(1)) holidays.add(d);
        return new BusinessDays(EnumSet.of(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY), holidays);
    }

    @ParameterizedTest
    @CsvSource({
        // a business day before and after 14:00
        "2026-12-17T13:59:59.999999999,2026-12-17T14:00",
        "2026-12-17T14:00,2026-12-18T14:00",
        // Friday after 14:00 skips the weekend; any time on the weekend goes to Monday
        "2026-12-18T14:00,2026-12-21T14:00",
        "2026-12-19T09:00,2026-12-21T14:00",
        "2026-12-20T23:59,2026-12-21T14:00",
        // the day before a holiday, and the holiday itself before 14:00
        "2026-12-22T15:00,2026-12-24T14:00",
        "2026-12-23T10:00,2026-12-24T14:00",
        // the last business day before the year-end closure, which crosses the year and a weekend
        "2026-12-28T13:00,2026-12-28T14:00",
        "2026-12-28T14:00,2027-01-04T14:00",
        "2027-01-02T10:00,2027-01-04T14:00"
    })
    void followsTheBusinessCalendar(LocalDateTime acceptedAt, LocalDateTime expected) {
        assertEquals(expected, calculator.calculate(acceptedAt, CALENDAR));
    }

    @Test
    void anEmptyCalendarIsTheRuleBeforeFeature150() {
        for (LocalDateTime at = LocalDateTime.of(2026, 12, 18, 0, 0); at.isBefore(LocalDateTime.of(2027, 1, 5, 0, 0)); at = at.plusMinutes(30)) {
            assertEquals(calculator.calculate(at), calculator.calculate(at, BusinessDays.ALL_OPEN));
        }
    }

    @Test
    void aClosureOfThirtyDaysStillFindsABusinessDayButMoreFails() {
        LocalDate start = LocalDate.of(2027, 2, 1);
        Set<LocalDate> thirty = new HashSet<>();
        for (int i = 1; i <= 30; i++) thirty.add(start.plusDays(i));
        assertEquals(start.plusDays(31).atTime(14, 0),
                calculator.calculate(start.atTime(15, 0), new BusinessDays(Set.of(), thirty)));
        Set<LocalDate> longer = new HashSet<>(thirty);
        longer.add(start.plusDays(31));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                () -> calculator.calculate(start.atTime(15, 0), new BusinessDays(Set.of(), longer)));
    }
}
