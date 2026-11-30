package com.example.ecsite.service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.example.ecsite.service.calendar.BusinessDays;
import com.example.ecsite.service.calendar.BusinessDaysReader;

@Component
public class OrderDeadlineCalculator {

    /** V116 keeps every closure at 30 days or less; V117 searches the same 31 days. */
    static final int SEARCH_DAYS = 31;

    private final LocalTime changeDeadlineTime;
    private final BusinessDaysReader calendar;

    /** Without a calendar: every day is a business day (unit tests). */
    public OrderDeadlineCalculator(LocalTime changeDeadlineTime) {
        this(changeDeadlineTime, null);
    }

    @Autowired
    public OrderDeadlineCalculator(
            @Value("${app.order.change-deadline-time}")
            LocalTime changeDeadlineTime,
            BusinessDaysReader calendar) {
        this.changeDeadlineTime = changeDeadlineTime;
        this.calendar = calendar;
    }

    /** The deadline under the current calendar, read without a lock (display and tests). */
    public LocalDateTime calculate(LocalDateTime acceptedAt) {
        LocalDate day = acceptedAt.toLocalDate();
        return calculate(acceptedAt, calendar == null ? BusinessDays.ALL_OPEN : calendar.read(day, day.plusDays(SEARCH_DAYS)));
    }

    /**
     * Formal acceptance: called with the Order lock held; share-locks the calendar before reading it
     * (lock order Order, then calendar). V117 checks the same rule when the deadline is stored.
     */
    public LocalDateTime calculateForAcceptance(LocalDateTime acceptedAt) {
        LocalDate day = acceptedAt.toLocalDate();
        return calculate(acceptedAt, calendar == null ? BusinessDays.ALL_OPEN : calendar.readLocked(day, day.plusDays(SEARCH_DAYS)));
    }

    /**
     * Change deadline from the formal acceptance time (Asia/Tokyo wall clock): accepted on a business day
     * before the deadline time -> that day; otherwise the first business day after the acceptance day.
     */
    public LocalDateTime calculate(LocalDateTime acceptedAt, BusinessDays days) {
        LocalDate day = acceptedAt.toLocalDate();
        if (acceptedAt.isBefore(day.atTime(changeDeadlineTime)) && !days.isClosed(day)) {
            return day.atTime(changeDeadlineTime);
        }
        for (int i = 1; i <= SEARCH_DAYS; i++) {
            LocalDate next = day.plusDays(i);
            if (!days.isClosed(next)) {
                return next.atTime(changeDeadlineTime);
            }
        }
        throw new IllegalStateException("No business day within " + SEARCH_DAYS + " days after " + day);
    }
}
