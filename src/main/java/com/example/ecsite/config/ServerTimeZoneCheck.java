package com.example.ecsite.config;

import java.time.ZoneId;

import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.core.env.ConfigurableEnvironment;

/**
 * Feature158-A: a deployed server must run the JVM in Asia/Tokyo.
 *
 * <p>Some code still reads the Java clock directly (LocalDateTime.now() and the like) instead of the shared
 * {@link java.time.Clock}, and the database works in Tokyo time. A server in UTC (the AWS default) would shift
 * those times by nine hours, so the application refuses to start there. Turned on by the "server" profile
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
