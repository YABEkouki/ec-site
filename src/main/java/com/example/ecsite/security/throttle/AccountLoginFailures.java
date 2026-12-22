package com.example.ecsite.security.throttle;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Feature182: failed logins per account (V127 columns on users / admin_accounts). Times are Asia/Tokyo local time
 * from the shared clock. Deleted administrator rows are frozen by V125 and are never touched here.
 */
@Component
public class AccountLoginFailures {

    public enum Kind {
        CUSTOMER("users", ""),
        ADMIN("admin_accounts", " AND deleted_at IS NULL");

        final String table;
        final String alive;

        Kind(String table, String alive) {
            this.table = table;
            this.alive = alive;
        }
    }

    /** An account that this failure has just locked. */
    public record Lock(long id, LocalDateTime until) {}

    private final NamedParameterJdbcTemplate jdbc;
    private final Clock clock;
    private final int maxFailures;
    private final Duration window;
    private final Duration lock;

    public AccountLoginFailures(
            NamedParameterJdbcTemplate jdbc,
            Clock clock,
            @Value("${app.login-throttle.account.max-failures:5}") int maxFailures,
            @Value("${app.login-throttle.account.window:15m}") Duration window,
            @Value("${app.login-throttle.account.lock:15m}") Duration lock) {
        if (maxFailures < 1 || window.isNegative() || window.isZero() || lock.isNegative() || lock.isZero()) {
            throw new IllegalArgumentException("Login throttle settings must be positive");
        }
        this.jdbc = jdbc;
        this.clock = clock;
        this.maxFailures = maxFailures;
        this.window = window;
        this.lock = lock;
    }

    public Duration lockDuration() {
        return lock;
    }

    /**
     * Counts one failed password for {@code username}. Nothing happens while the account is locked (the lock is not
     * extended) or when there is no such account.
     *
     * @return the lock when this failure reached the limit, otherwise null
     */
    public Lock recordFailure(Kind kind, String username, LocalDateTime now) {
        String fresh = "(login_failure_started_at IS NULL OR login_failure_started_at <= :windowStart)";
        String n = "(CASE WHEN " + fresh + " THEN 1 ELSE login_failure_count + 1 END)";
        var params = new MapSqlParameterSource()
                .addValue("username", username)
                .addValue("now", now)
                .addValue("windowStart", now.minus(window))
                .addValue("lockUntil", now.plus(lock))
                .addValue("max", maxFailures);
        List<Lock> locked = jdbc.query(
                "UPDATE " + kind.table + " SET"
                        + " login_locked_until = CASE WHEN " + n + " >= :max THEN :lockUntil ELSE login_locked_until END,"
                        + " login_failure_started_at = CASE WHEN " + n + " >= :max THEN NULL"
                        + "   WHEN " + fresh + " THEN :now ELSE login_failure_started_at END,"
                        + " login_failure_count = CASE WHEN " + n + " >= :max THEN 0 ELSE " + n + " END"
                        + " WHERE username = :username" + kind.alive
                        + " AND (login_locked_until IS NULL OR login_locked_until <= :now)"
                        + " RETURNING id, login_failure_count, login_locked_until",
                params,
                (rs, i) -> rs.getInt("login_failure_count") == 0
                        ? new Lock(rs.getLong("id"), rs.getTimestamp("login_locked_until").toLocalDateTime())
                        : null);
        return locked.isEmpty() ? null : locked.getFirst();
    }

    public boolean isLocked(Kind kind, String username, LocalDateTime now) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM " + kind.table + " WHERE username = :username" + kind.alive
                        + " AND login_locked_until > :now)",
                new MapSqlParameterSource("username", username).addValue("now", now),
                Boolean.class));
    }

    /** A successful login: the count starts again. Writes only when something is recorded. */
    public void recordSuccess(Kind kind, String username) {
        jdbc.update(
                "UPDATE " + kind.table + " SET login_failure_count = 0, login_failure_started_at = NULL,"
                        + " login_locked_until = NULL WHERE username = :username" + kind.alive
                        + " AND (login_failure_count > 0 OR login_locked_until IS NOT NULL)",
                new MapSqlParameterSource("username", username));
    }

    /** Customer password reset or a システム管理者's unlock. @return whether the account was locked at {@code now} */
    public boolean unlock(Kind kind, long id, LocalDateTime now) {
        var params = new MapSqlParameterSource("id", id).addValue("now", now);
        List<Boolean> was = jdbc.query(
                "WITH old AS (SELECT id, login_locked_until > :now AS locked FROM " + kind.table
                        + " WHERE id = :id" + kind.alive + " FOR UPDATE)"
                        + " UPDATE " + kind.table + " t SET login_failure_count = 0, login_failure_started_at = NULL,"
                        + " login_locked_until = NULL FROM old WHERE t.id = old.id"
                        + " AND (t.login_failure_count > 0 OR t.login_locked_until IS NOT NULL)"
                        + " RETURNING coalesce(old.locked, false)",
                params,
                (rs, i) -> rs.getBoolean(1));
        return !was.isEmpty() && was.getFirst();
    }

    /** @return the end of the lock, or null when the account is not locked at {@code now} */
    public LocalDateTime lockedUntil(Kind kind, long id, LocalDateTime now) {
        List<LocalDateTime> until = jdbc.query(
                "SELECT login_locked_until FROM " + kind.table + " WHERE id = :id AND login_locked_until > :now",
                new MapSqlParameterSource("id", id).addValue("now", now),
                (rs, i) -> rs.getTimestamp(1).toLocalDateTime());
        return until.isEmpty() ? null : until.getFirst();
    }

    /** For the admin screens: {@link #unlock(Kind, long, LocalDateTime)} at the clock's now. */
    public boolean unlock(Kind kind, long id) {
        return unlock(kind, id, LocalDateTime.now(clock));
    }

    /** For the admin screens: {@link #lockedUntil(Kind, long, LocalDateTime)} at the clock's now. */
    public LocalDateTime lockedUntil(Kind kind, long id) {
        return lockedUntil(kind, id, LocalDateTime.now(clock));
    }

    /** For the admin screens: {@link #locked(Kind, LocalDateTime)} at the clock's now. */
    public Map<Long, LocalDateTime> locked(Kind kind) {
        return locked(kind, LocalDateTime.now(clock));
    }

    /** Every account locked at {@code now}: id → end of the lock. */
    public Map<Long, LocalDateTime> locked(Kind kind, LocalDateTime now) {
        var result = new LinkedHashMap<Long, LocalDateTime>();
        jdbc.query(
                "SELECT id, login_locked_until FROM " + kind.table + " WHERE login_locked_until > :now ORDER BY id",
                new MapSqlParameterSource("now", now),
                rs -> {
                    result.put(rs.getLong(1), rs.getTimestamp(2).toLocalDateTime());
                });
        return result;
    }
}
