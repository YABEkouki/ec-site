package com.example.ecsite.service.contact;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Feature184-A: at most {@code max} inquiries per client IP in a sliding {@code window}. Memory only (one app
 * instance), so a restart forgets it; a bounded map keeps a flood of addresses from growing it without limit.
 */
@Component
public class ContactRateLimit {
    static final int MAX_ENTRIES = 10_000;

    private final Clock clock;
    private final int max;
    private final Duration window;
    private final Map<String, Deque<Instant>> sent = new HashMap<>();

    public ContactRateLimit(Clock clock,
            @Value("${app.contact.rate-limit.max:5}") int max,
            @Value("${app.contact.rate-limit.window:1h}") Duration window) {
        this.clock = clock;
        this.max = max;
        this.window = window;
    }

    /** Counts one inquiry from {@code ip}; false (and nothing counted) when the limit is already reached. */
    public synchronized boolean tryAcquire(String ip) {
        Instant now = clock.instant();
        String key = ip == null ? "" : ip;
        Deque<Instant> times = sent.get(key);
        if (times != null) drop(times, now);
        if (times != null && times.size() >= max) return false;
        if (times == null) {
            if (sent.size() >= MAX_ENTRIES) purge(now);
            if (sent.size() >= MAX_ENTRIES) return false;
            times = new ArrayDeque<>();
            sent.put(key, times);
        }
        times.addLast(now);
        return true;
    }

    private void drop(Deque<Instant> times, Instant now) {
        while (!times.isEmpty() && !times.peekFirst().plus(window).isAfter(now)) times.removeFirst();
    }

    private void purge(Instant now) {
        sent.values().forEach(times -> drop(times, now));
        sent.values().removeIf(Deque::isEmpty);
    }

    synchronized int size() {
        return sent.size();
    }
}
