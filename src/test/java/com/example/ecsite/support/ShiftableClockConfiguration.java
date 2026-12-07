package com.example.ecsite.support;

import java.time.Clock;
import java.time.ZoneId;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

/**
 * Feature157-E4b: the application {@link Clock} moved with the test class's {@link ShiftableClockPostgres} database
 * (the one registered last). In production the Java clock and the database clock agree, and the payment code
 * compares them (for example the capture POST window); import this next to
 * {@link ShiftableClockPostgres#register}.
 */
@TestConfiguration(proxyBeanMethods = false)
public class ShiftableClockConfiguration {
    @Bean
    @Primary
    Clock movedClock() {
        return ShiftableClockPostgres.applicationClock(ShiftableClockPostgres.registered(), ZoneId.of("Asia/Tokyo"));
    }
}
