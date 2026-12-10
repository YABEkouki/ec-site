package com.example.ecsite.config;

import java.time.ZoneId;

import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.core.env.ConfigurableEnvironment;

/**
 * Feature158-A: a deployed server must run the JVM in Asia/Tokyo.
 *
 * <p>Java code takes Tokyo time from the shared {@link java.time.Clock} or {@link TokyoTime} (Feature160), and the
 * database sessions are set to Tokyo by the pool (Feature161, {@link DatabaseTimeZoneCheck}). The JVM zone is
 * still required on a server: the JDBC driver converts legacy {@code java.sql.Timestamp}/{@code Date} values and
 * the log timestamps with it, and a mismatch would be hard to notice. Turned on by the "server" profile
 * ({@code app.server.require-tokyo-time-zone}). Runs while the environment is prepared, before the database
 * is touched (registered in META-INF/spring.factories).
 */
public class ServerTimeZoneCheck implements EnvironmentPostProcessor {
    static final ZoneId TOKYO = ZoneId.of("Asia/Tokyo");

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        check(environment.getProperty("app.server.require-tokyo-time-zone", Boolean.class, false),
                ZoneId.systemDefault());
    }

    static void check(boolean required, ZoneId zone) {
        if (required && !TOKYO.getId().equals(zone.getId()))
            throw new IllegalStateException("The JVM time zone must be Asia/Tokyo (found " + zone.getId()
                    + "). Start it with -Duser.timezone=Asia/Tokyo.");
    }
}
