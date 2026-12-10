package com.example.ecsite.config;

import java.time.LocalDateTime;
import java.time.ZoneId;

/**
 * Feature160: the wall time of Asia/Tokyo for code that cannot receive the shared {@link java.time.Clock} bean
 * (entity lifecycle callbacks and entity getters used by templates). It does not depend on the JVM time zone.
 * Services take the {@code Clock} bean (TimeConfig) instead, so tests can move it.
 */
public final class TokyoTime {
    public static final ZoneId ZONE = ZoneId.of("Asia/Tokyo");

    private TokyoTime() {
    }

    public static LocalDateTime now() {
        return LocalDateTime.now(ZONE);
    }
}
