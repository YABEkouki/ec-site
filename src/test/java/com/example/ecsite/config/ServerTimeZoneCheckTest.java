package com.example.ecsite.config;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.ZoneId;
import java.time.ZoneOffset;

import org.junit.jupiter.api.Test;

class ServerTimeZoneCheckTest {
    @Test void tokyoPassesWhenRequired() {
        assertThatCode(() -> ServerTimeZoneCheck.check(true, ZoneId.of("Asia/Tokyo"))).doesNotThrowAnyException();
    }

    @Test void utcAndOtherNamesForTokyoTimeAreRefusedWhenRequired() {
        for (ZoneId zone : new ZoneId[] {ZoneOffset.UTC, ZoneId.of("Etc/UTC"), ZoneId.of("Japan"), ZoneOffset.ofHours(9)})
            assertThatThrownBy(() -> ServerTimeZoneCheck.check(true, zone))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Asia/Tokyo")
                    .hasMessageContaining(zone.getId());
    }

    @Test void anyZonePassesWhenNotRequired() {
        assertThatCode(() -> ServerTimeZoneCheck.check(false, ZoneOffset.UTC)).doesNotThrowAnyException();
    }
}
