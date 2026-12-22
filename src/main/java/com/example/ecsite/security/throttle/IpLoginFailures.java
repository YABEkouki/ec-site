package com.example.ecsite.security.throttle;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Feature182: failed logins per client IP, admin and customer logins together. In memory only: a restart forgets
 * the counts, which is acceptable for a short block. The limit is loose because mobile networks share addresses.
 */
@Component
public class IpLoginFailures {
    /** Upper bound of remembered addresses; beyond it the expired ones are dropped, then the unlocked ones. */
    static final int MAX_ENTRIES = 10_000;

    private static final class Entry {
        int count;
        Instant started;
        Instant lockedUntil;
    }

    private final Clock clock;
    private final int maxFailures;
    private final Duration window;
    private final Duration lock;
    private final Map<String, Entry> entries = new HashMap<>();

    public IpLoginFailures(
            Clock clock,
            @Value("${app.login-throttle.ip.max-failures:30}") int maxFailures,
            @Value("${app.login-throttle.ip.window:10m}") Duration window,
            @Value("${app.login-throttle.ip.lock:10m}") Duration lock) {
        if (maxFailures < 1 || window.isNegative() || window.isZero() || lock.isNegative() || lock.isZero()) {
            throw new IllegalArgumentException("Login throttle settings must be positive");
        }
        this.clock = clock;
        this.maxFailures = maxFailures;
        this.window = window;
        this.lock = lock;
    }

    public synchronized boolean isBlocked(String ip) {
        Entry e = entries.get(ip);
        return e != null && e.lockedUntil != null && e.lockedUntil.isAfter(clock.instant());
    }

    /** @return the end of the block when this failure reached the limit, otherwise null */
    public synchronized Instant recordFailure(String ip) {
        Instant now = clock.instant();
        Entry e = entries.get(ip);
        if (e == null) {
            if (entries.size() >= MAX_ENTRIES) {
                purge(now);
            }
            e = new Entry();
            entries.put(ip, e);
        }
        if (e.lockedUntil != null && e.lockedUntil.isAfter(now)) {
            return null;
        }
        if (e.started == null || !e.started.isAfter(now.minus(window))) {
            e.started = now;
            e.count = 0;
        }
        e.count++;
        if (e.count < maxFailures) {
            return null;
        }
        e.count = 0;
        e.started = null;
        e.lockedUntil = now.plus(lock);
        return e.lockedUntil;
    }

    synchronized int size() {
        return entries.size();
    }

    private void purge(Instant now) {
        Instant windowStart = now.minus(window);
        entries.values().removeIf(e -> (e.lockedUntil == null || !e.lockedUntil.isAfter(now))
                && (e.started == null || !e.started.isAfter(windowStart)));
        if (entries.size() >= MAX_ENTRIES) {
            entries.values().removeIf(e -> e.lockedUntil == null || !e.lockedUntil.isAfter(now));
        }
    }
}
