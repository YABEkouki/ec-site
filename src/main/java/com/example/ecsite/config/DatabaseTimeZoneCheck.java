package com.example.ecsite.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Feature161: the application's database sessions must work in Tokyo time. Session-local SQL time
 * ({@code localtimestamp}, {@code current_date}, {@code now()} stored in a {@code timestamp} column, comparisons
 * between {@code timestamptz} and {@code timestamp}) follows the session time zone, which the pool sets with
 * {@code spring.datasource.hikari.connection-init-sql}. Checked once while the context starts, before any
 * scheduled work runs. On a server ({@code app.server.require-tokyo-time-zone}) a different zone stops the start;
 * elsewhere it is logged.
 */
@Component
public class DatabaseTimeZoneCheck implements InitializingBean {
    private static final Logger log = LoggerFactory.getLogger(DatabaseTimeZoneCheck.class);
    private final JdbcTemplate jdbc;
    private final boolean required;

    public DatabaseTimeZoneCheck(
            JdbcTemplate jdbc,
            @Value("${app.server.require-tokyo-time-zone:false}") boolean required) {
        this.jdbc = jdbc;
        this.required = required;
    }

    @Override
    public void afterPropertiesSet() {
        check(required, jdbc.queryForObject("select current_setting('TimeZone')", String.class));
    }

    static void check(boolean required, String sessionZone) {
        if (TokyoTime.ZONE.getId().equals(sessionZone)) return;
        String message = "The database session time zone must be Asia/Tokyo (found " + sessionZone
                + "). Check spring.datasource.hikari.connection-init-sql.";
        if (required) throw new IllegalStateException(message);
        log.warn(message);
    }
}
