package com.example.ecsite.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.InputStream;
import java.util.Properties;
import java.util.TimeZone;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.example.ecsite.support.TestPostgres;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

/** Feature161: the pool's init SQL gives every session Tokyo time even when the JVM runs in UTC. */
class DatabaseSessionTimeZonePostgresTest {
    static PostgreSQLContainer db;

    @BeforeAll static void start() { db = TestPostgres.container(); db.start(); }
    @AfterAll static void stop() { if (db != null) db.stop(); }

    static String configuredInitSql() throws Exception {
        var properties = new Properties();
        try (InputStream in = DatabaseSessionTimeZonePostgresTest.class.getResourceAsStream("/application.properties")) {
            properties.load(in);
        }
        return properties.getProperty("spring.datasource.hikari.connection-init-sql");
    }

    static HikariDataSource pool(String initSql) {
        var config = new HikariConfig();
        config.setJdbcUrl(db.getJdbcUrl());
        config.setUsername(db.getUsername());
        config.setPassword(db.getPassword());
        config.setMaximumPoolSize(1);
        if (initSql != null) config.setConnectionInitSql(initSql);
        return new HikariDataSource(config);
    }

    @Test void theConfiguredPoolWorksInTokyoTimeUnderAUtcJvm() throws Exception {
        String initSql = configuredInitSql();
        assertThat(initSql).isEqualTo("SET TIME ZONE 'Asia/Tokyo'");
        TimeZone original = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
        try (var plain = pool(null); var configured = pool(initSql)) {
            // Without the init SQL the driver hands the session the JVM zone: the case being guarded.
            assertThat(new JdbcTemplate(plain).queryForObject("select current_setting('TimeZone')", String.class))
                    .isEqualTo("UTC");
            var jdbc = new JdbcTemplate(configured);
            assertThat(jdbc.queryForObject("select current_setting('TimeZone')", String.class)).isEqualTo("Asia/Tokyo");
            assertThat(jdbc.queryForObject(
                    "select localtimestamp = (now() at time zone 'Asia/Tokyo') and current_date = (now() at time zone 'Asia/Tokyo')::date",
                    Boolean.class)).isTrue();
            jdbc.execute("create temporary table f161_t (at timestamp not null default now())");
            jdbc.execute("insert into f161_t default values");
            assertThat(jdbc.queryForObject(
                    "select at = (transaction_timestamp() at time zone 'Asia/Tokyo') or abs(extract(epoch from at - (now() at time zone 'Asia/Tokyo'))) < 60 from f161_t",
                    Boolean.class)).isTrue();
            assertThatCode(() -> new DatabaseTimeZoneCheck(jdbc, true).afterPropertiesSet()).doesNotThrowAnyException();
            assertThatThrownBy(() -> new DatabaseTimeZoneCheck(new JdbcTemplate(plain), true).afterPropertiesSet())
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("found UTC");
        } finally {
            TimeZone.setDefault(original);
        }
    }

    @Test void theCheckOnlyWarnsOffAServer() {
        assertThatCode(() -> DatabaseTimeZoneCheck.check(false, "UTC")).doesNotThrowAnyException();
        assertThatCode(() -> DatabaseTimeZoneCheck.check(true, "Asia/Tokyo")).doesNotThrowAnyException();
        assertThatThrownBy(() -> DatabaseTimeZoneCheck.check(true, null)).isInstanceOf(IllegalStateException.class);
    }

}
