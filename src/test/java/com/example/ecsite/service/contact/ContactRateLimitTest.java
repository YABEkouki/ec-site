package com.example.ecsite.service.contact;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;

import org.junit.jupiter.api.Test;

/** Feature184-A: a sliding window per address, bounded memory. */
class ContactRateLimitTest {
    Instant now = Instant.parse("2026-12-23T00:00:00Z");
    Clock clock = new Clock() {
        @Override public ZoneId getZone() { return ZoneId.of("Asia/Tokyo"); }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    };
    ContactRateLimit limit = new ContactRateLimit(clock, 3, Duration.ofHours(1));

    @Test void theWindowSlides() {
        assertThat(limit.tryAcquire("a")).isTrue();
        now = now.plus(Duration.ofMinutes(20));
        assertThat(limit.tryAcquire("a")).isTrue();
        assertThat(limit.tryAcquire("a")).isTrue();
        assertThat(limit.tryAcquire("a")).isFalse();
        assertThat(limit.tryAcquire("b")).isTrue();      // per address
        now = now.plus(Duration.ofMinutes(40));            // the first one is an hour old now
        assertThat(limit.tryAcquire("a")).isTrue();
        assertThat(limit.tryAcquire("a")).isFalse();
    }

    @Test void aRefusedAttemptIsNotCounted() {
        for (int i = 0; i < 3; i++) limit.tryAcquire("a");
        for (int i = 0; i < 10; i++) assertThat(limit.tryAcquire("a")).isFalse();
        now = now.plus(Duration.ofHours(1));
        assertThat(limit.tryAcquire("a")).isTrue();
    }

    @Test void oldAddressesAreForgottenWhenTheMapIsFull() {
        for (int i = 0; i < ContactRateLimit.MAX_ENTRIES; i++) assertThat(limit.tryAcquire("10.0." + i)).isTrue();
        assertThat(limit.tryAcquire("new")).isFalse();     // full and nothing has expired: refuse rather than grow
        now = now.plus(Duration.ofHours(1));
        assertThat(limit.tryAcquire("new")).isTrue();
        assertThat(limit.size()).isEqualTo(1);
    }
}
