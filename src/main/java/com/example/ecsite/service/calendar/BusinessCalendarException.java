package com.example.ecsite.service.calendar;

/** Feature150-A: a business calendar change refused with a message for the administrator. */
public class BusinessCalendarException extends RuntimeException {
    public BusinessCalendarException(String message) {
        super(message);
    }
}
