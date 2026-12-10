package com.example.ecsite.controller;

import java.util.concurrent.atomic.AtomicBoolean;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Feature168: the address the outside health check (Route 53) calls.
 * 200 "OK" when the application answers and the database answers a trivial query; 503 "NG" otherwise.
 * Nothing else is shown. A failure is logged once when the state changes, not on every call.
 */
@RestController
public class HealthController {

    static final String PATH = "/health";
    static final int QUERY_TIMEOUT_SECONDS = 3;

    private static final Logger log = LoggerFactory.getLogger(HealthController.class);

    private final JdbcTemplate jdbc;
    private final AtomicBoolean lastHealthy = new AtomicBoolean(true);

    public HealthController(DataSource dataSource) {
        this.jdbc = new JdbcTemplate(dataSource);
        this.jdbc.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
    }

    @GetMapping(value = PATH, produces = MediaType.TEXT_PLAIN_VALUE)
    public ResponseEntity<String> health() {
        boolean healthy;
        try {
            Integer one = jdbc.queryForObject("select 1", Integer.class);
            healthy = Integer.valueOf(1).equals(one);
            record(healthy, null);
        } catch (RuntimeException e) {
            healthy = false;
            record(false, e);
        }
        return ResponseEntity.status(healthy ? HttpStatus.OK : HttpStatus.SERVICE_UNAVAILABLE)
                .cacheControl(CacheControl.noStore())
                .body(healthy ? "OK" : "NG");
    }

    private void record(boolean healthy, RuntimeException cause) {
        boolean previous = lastHealthy.getAndSet(healthy);
        if (previous && !healthy) {
            log.warn("Health check: the database did not answer ({})",
                    cause == null ? "unexpected result" : cause.getClass().getSimpleName());
        } else if (!previous && healthy) {
            log.info("Health check: the database answers again");
        }
    }
}
