package com.example.ecsite.exception;

/** Feature184-A: no inquiry with that number (shown as the common 404 page). */
public class ContactInquiryNotFoundException extends RuntimeException {
    public ContactInquiryNotFoundException(long id) {
        super("contact inquiry not found: " + id);
    }
}
