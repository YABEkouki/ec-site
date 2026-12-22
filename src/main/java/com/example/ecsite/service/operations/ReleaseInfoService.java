package com.example.ecsite.service.operations;

import java.lang.management.ManagementFactory;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.info.BuildProperties;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Feature181: which build is running, for the admin operations page only (never on public pages or /health).
 * The commit comes from META-INF/build-info.properties, written by deploy/bin/build-release.sh; development
 * builds record "unrecorded", shown as {@code commit == null}.
 */
@Service
public class ReleaseInfoService {
    private static final Logger log = LoggerFactory.getLogger(ReleaseInfoService.class);
    private static final ZoneId TOKYO = ZoneId.of("Asia/Tokyo");
    private static final Pattern COMMIT = Pattern.compile("[0-9a-f]{40}");

    /** Times are Asia/Tokyo local time; any field is null when it is not known. {@code commit} is 12 characters. */
    public record ReleaseInfo(String commit, LocalDateTime builtAt, String migration, boolean migrationReadable,
            LocalDateTime startedAt) {}

    private final ObjectProvider<BuildProperties> build;
    private final JdbcTemplate jdbc;
    private final Supplier<Instant> processStart;

    @Autowired
    public ReleaseInfoService(ObjectProvider<BuildProperties> build, JdbcTemplate jdbc) {
        this(build, jdbc, () -> Instant.ofEpochMilli(ManagementFactory.getRuntimeMXBean().getStartTime()));
    }

    ReleaseInfoService(ObjectProvider<BuildProperties> build, JdbcTemplate jdbc, Supplier<Instant> processStart) {
        this.build = build;
        this.jdbc = jdbc;
        this.processStart = processStart;
    }

    public ReleaseInfo read() {
        var b = build.getIfAvailable();
        String commit = b == null ? null : b.get("commit");
        commit = commit != null && COMMIT.matcher(commit).matches() ? commit.substring(0, 12) : null;
        var builtAt = b == null || b.getTime() == null ? null : LocalDateTime.ofInstant(b.getTime(), TOKYO);
        String migration = null;
        boolean readable = true;
        try {
            migration = jdbc.query(
                    "select version from flyway_schema_history where success and version is not null"
                            + " order by installed_rank desc limit 1",
                    rs -> rs.next() ? "V" + rs.getString(1) : null);
        } catch (DataAccessException e) {
            readable = false;
            log.warn("Could not read the newest migration: exceptionType={}", e.getClass().getName());
        }
        return new ReleaseInfo(commit, builtAt, migration, readable, LocalDateTime.ofInstant(processStart.get(), TOKYO));
    }
}
