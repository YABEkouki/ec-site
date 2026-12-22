package com.example.ecsite.security.throttle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;

import org.junit.jupiter.api.Test;

/** Feature182: the in-memory per-IP count. */
class IpLoginFailuresTest {
    static final class MovingClock extends Clock {
        Instant now = Instant.parse("2026-12-22T01:00:00Z");

        @Override public ZoneId getZone() { return ZoneId.of("Asia/Tokyo"); }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }

        void plus(Duration d) { now = now.plus(d); }
    }

    final MovingClock clock = new MovingClock();
    final IpLoginFailures ips = new IpLoginFailures(clock, 3, Duration.ofMinutes(10), Duration.ofMinutes(10));

    @Test void blocksOnTheLimitUntilTheLockEnds() {
        assertThat(ips.recordFailure("a")).isNull();
        assertThat(ips.recordFailure("a")).isNull();
        assertThat(ips.recordFailure("a")).isEqualTo(clock.now.plus(Duration.ofMinutes(10)));
        assertThat(ips.isBlocked("a")).isTrue();
        assertThat(ips.isBlocked("b")).isFalse();
        assertThat(ips.recordFailure("a")).isNull();   // not extended while blocked
        clock.plus(Duration.ofMinutes(10));
        assertThat(ips.isBlocked("a")).isFalse();
        assertThat(ips.recordFailure("a")).isNull();   // counting starts again
    }

    @Test void oldFailuresLeaveTheWindow() {
        ips.recordFailure("a");
        ips.recordFailure("a");
        clock.plus(Duration.ofMinutes(10));
        assertThat(ips.recordFailure("a")).isNull();
        assertThat(ips.recordFailure("a")).isNull();
        assertThat(ips.recordFailure("a")).isNotNull();
    }

    @Test void theMapStaysBoundedAndKeepsBlockedAddresses() {
        ips.recordFailure("blocked");
        ips.recordFailure("blocked");
        ips.recordFailure("blocked");
        for (int i = 0; i < IpLoginFailures.MAX_ENTRIES + 5; i++) {
            ips.recordFailure("10.0." + (i / 250) + "." + (i % 250));
        }
        assertThat(ips.size()).isLessThanOrEqualTo(IpLoginFailures.MAX_ENTRIES);
        assertThat(ips.isBlocked("blocked")).isTrue();
    }

    @Test void refusesNonPositiveSettings() {
        assertThatThrownBy(() -> new IpLoginFailures(clock, 0, Duration.ofMinutes(1), Duration.ofMinutes(1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new IpLoginFailures(clock, 1, Duration.ZERO, Duration.ofMinutes(1)))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
