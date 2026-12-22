package com.example.ecsite.service.operations;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Properties;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.info.BuildProperties;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;

/** Feature181: build-info commit and time, newest migration, process start. */
class ReleaseInfoServiceTest {
    static final Instant START = Instant.parse("2026-12-22T01:31:02Z");

    @SuppressWarnings("unchecked")
    static ReleaseInfoService service(BuildProperties build, JdbcTemplate jdbc) {
        ObjectProvider<BuildProperties> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(build);
        return new ReleaseInfoService(provider, jdbc, () -> START);
    }

    static BuildProperties build(String commit) {
        var p = new Properties();
        p.setProperty("time", "2026-12-22T01:05:01Z");
        p.setProperty("commit", commit);
        return new BuildProperties(p);
    }

    @SuppressWarnings("unchecked")
    static JdbcTemplate jdbc(String migration) {
        var jdbc = mock(JdbcTemplate.class);
        when(jdbc.query(anyString(), any(ResultSetExtractor.class))).thenReturn(migration);
        return jdbc;
    }

    @Test void releaseBuildShowsTheShortCommitInTokyoTime() {
        var r = service(build("8dad1ddbcd08efa39feca6a8bb42a49e3d363182"), jdbc("V126")).read();
        assertThat(r.commit()).isEqualTo("8dad1ddbcd08");
        assertThat(r.builtAt()).isEqualTo(LocalDateTime.of(2026, 12, 22, 10, 5, 1));
        assertThat(r.migration()).isEqualTo("V126");
        assertThat(r.migrationReadable()).isTrue();
        assertThat(r.startedAt()).isEqualTo(LocalDateTime.of(2026, 12, 22, 10, 31, 2));
    }

    @Test void developmentBuildHasNoCommit() {
        assertThat(service(build("unrecorded"), jdbc("V126")).read().commit()).isNull();
        assertThat(service(build("8dad1dd"), jdbc("V126")).read().commit()).isNull();
        var none = service(null, jdbc(null)).read();
        assertThat(none.commit()).isNull();
        assertThat(none.builtAt()).isNull();
        assertThat(none.migration()).isNull();
        assertThat(none.migrationReadable()).isTrue();
    }

    @SuppressWarnings("unchecked")
    @Test void unreadableMigrationHistoryIsReportedNotThrown() {
        var jdbc = mock(JdbcTemplate.class);
        when(jdbc.query(anyString(), any(ResultSetExtractor.class))).thenThrow(new DataAccessResourceFailureException("down"));
        var r = service(build("8dad1ddbcd08efa39feca6a8bb42a49e3d363182"), jdbc).read();
        assertThat(r.migrationReadable()).isFalse();
        assertThat(r.migration()).isNull();
        assertThat(r.commit()).isEqualTo("8dad1ddbcd08");
    }
}
