package com.example.ecsite.security.throttle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestBuilders.formLogin;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.security.test.web.servlet.response.SecurityMockMvcResultMatchers.authenticated;
import static org.springframework.security.test.web.servlet.response.SecurityMockMvcResultMatchers.unauthenticated;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import org.hamcrest.Matchers;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import com.example.ecsite.security.throttle.AccountLoginFailures.Kind;
import com.example.ecsite.support.TestPostgres;

/** Feature182: the login forms lock an account after 5 failures and an IP after 8 (lowered for the test). */
@SpringBootTest(properties = {"app.payment.discrepancy-audit.notification.enabled=false",
        "app.payment.discrepancy-audit.enabled=false", "app.payment.reconciliation.enabled=false",
        "spring.jpa.hibernate.ddl-auto=validate", "spring.jpa.show-sql=false",
        "app.login-throttle.ip.max-failures=8"})
@AutoConfigureMockMvc
@Testcontainers
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class LoginThrottlePostgresTest {

    @Container static final PostgreSQLContainer POSTGRES = TestPostgres.container();

    @DynamicPropertySource static void database(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        r.add("spring.datasource.username", POSTGRES::getUsername);
        r.add("spring.datasource.password", POSTGRES::getPassword);
        r.add("spring.flyway.url", POSTGRES::getJdbcUrl);
        r.add("spring.flyway.user", POSTGRES::getUsername);
        r.add("spring.flyway.password", POSTGRES::getPassword);
    }

    static final String PASSWORD = "right-password-123";
    static final AtomicInteger IPS = new AtomicInteger(10);

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired PasswordEncoder passwordEncoder;
    @Autowired AccountLoginFailures failures;

    /** Each test logs in from its own address so the per-IP count never mixes tests. */
    static String newIp() {
        return "198.51.100." + IPS.incrementAndGet();
    }

    /** A form login sent from {@code ip}. */
    static org.springframework.test.web.servlet.RequestBuilder login(String page, String username, String password, String ip) {
        return context -> {
            var request = formLogin(page).user(username).password(password).buildRequest(context);
            request.setRemoteAddr(ip);
            return request;
        };
    }

    String customer() {
        String name = "c-" + UUID.randomUUID();
        jdbc.update("insert into users(username,password,enabled,created_at,updated_at) values (?,?,true,localtimestamp,localtimestamp)",
                name, passwordEncoder.encode(PASSWORD));
        return name;
    }

    long admin(String name) {
        return jdbc.queryForObject("""
                insert into admin_accounts(username,password,enabled,created_at,updated_at,role)
                values (?,?,true,localtimestamp,localtimestamp,'OPERATOR') returning id
                """, Long.class, name, passwordEncoder.encode(PASSWORD));
    }

    Map<String, Object> row(String table, String username) {
        return jdbc.queryForMap("select login_failure_count, login_failure_started_at, login_locked_until from " + table
                + " where username=?", username);
    }

    void wrong(String page, String username, String ip, String expected) throws Exception {
        mvc.perform(login(page, username, "wrong-password", ip))
                .andExpect(unauthenticated()).andExpect(redirectedUrl(expected));
    }

    @Test void customerIsLockedOnTheFifthFailureAndOnlyTheRightPasswordSeesIt() throws Exception {
        String name = customer();
        String ip = newIp();
        for (int i = 1; i <= 4; i++) {
            wrong("/login", name, ip, "/login?error");
            assertThat(row("users", name).get("login_failure_count")).isEqualTo(i);
        }
        wrong("/login", name, ip, "/login?error");   // the 5th failure still gets the usual message
        var locked = row("users", name);
        assertThat(locked.get("login_failure_count")).isEqualTo(0);
        assertThat(locked.get("login_failure_started_at")).isNull();
        assertThat(((java.sql.Timestamp) locked.get("login_locked_until")).toLocalDateTime())
                .isAfter(LocalDateTime.now(com.example.ecsite.config.TokyoTime.ZONE).plusMinutes(14)).isBefore(LocalDateTime.now(com.example.ecsite.config.TokyoTime.ZONE).plusMinutes(16));

        // while locked: a wrong password looks exactly like before and does not extend the lock
        wrong("/login", name, ip, "/login?error");
        assertThat(row("users", name)).isEqualTo(locked);
        // the right password is refused with the lock message
        mvc.perform(login("/login", name, PASSWORD, ip))
                .andExpect(unauthenticated()).andExpect(redirectedUrl("/login?locked"));
        assertThat(row("users", name)).isEqualTo(locked);
        mvc.perform(get("/login").param("locked", "")).andExpect(status().isOk())
                .andExpect(content().string(Matchers.containsString("しばらくログインできません")))
                .andExpect(content().string(Matchers.containsString("パスワードを再設定すると")));
    }

    @Test void theLockEndsByItselfAndASuccessClearsEverything() throws Exception {
        String name = customer();
        String ip = newIp();
        for (int i = 0; i < 5; i++) wrong("/login", name, ip, "/login?error");
        jdbc.update("update users set login_locked_until = localtimestamp - interval '1 second' where username=?", name);
        mvc.perform(login("/login", name, PASSWORD, ip)).andExpect(authenticated());
        var row = row("users", name);
        assertThat(row.get("login_failure_count")).isEqualTo(0);
        assertThat(row.get("login_locked_until")).isNull();
    }

    @Test void aSuccessResetsTheCountAndOldFailuresLeaveTheWindow() throws Exception {
        String name = customer();
        String ip = newIp();
        for (int i = 0; i < 3; i++) wrong("/login", name, ip, "/login?error");
        mvc.perform(login("/login", name, PASSWORD, ip)).andExpect(authenticated());
        assertThat(row("users", name).get("login_failure_count")).isEqualTo(0);

        String other = customer();
        String ip2 = newIp();
        for (int i = 0; i < 4; i++) wrong("/login", other, ip2, "/login?error");
        jdbc.update("update users set login_failure_started_at = localtimestamp - interval '16 minutes' where username=?", other);
        wrong("/login", other, ip2, "/login?error");   // the 4 old failures no longer count
        var row = row("users", other);
        assertThat(row.get("login_failure_count")).isEqualTo(1);
        assertThat(row.get("login_locked_until")).isNull();
    }

    @Test void unknownUsernamesAreCountedOnlyPerIp() throws Exception {
        String ip = newIp();
        for (int i = 0; i < 7; i++) wrong("/login", "nobody-" + UUID.randomUUID(), ip, "/login?error");
        String name = customer();
        wrong("/login", "nobody-" + UUID.randomUUID(), ip, "/login?error");   // the 8th failure blocks the IP
        mvc.perform(login("/login", name, PASSWORD, ip))
                .andExpect(unauthenticated()).andExpect(redirectedUrl("/login?locked"));
        assertThat(row("users", name).get("login_failure_count")).isEqualTo(0);   // the account is not touched
        mvc.perform(login("/login", name, PASSWORD, newIp())).andExpect(authenticated());
    }

    @Test void anAdministratorLockLogsErrorAndASystemAdminUnlockEndsIt() throws Exception {
        var logger = (Logger) LoggerFactory.getLogger(LoginThrottle.class);
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        String name = "a-" + UUID.randomUUID();
        long id = admin(name);
        String ip = newIp();
        try {
            for (int i = 0; i < 5; i++) wrong("/admin/login", name, ip, "/admin/login?error");
        } finally {
            logger.detachAppender(appender);
        }
        assertThat(appender.list).filteredOn(e -> e.getFormattedMessage().startsWith("LOGIN_ACCOUNT_LOCKED"))
                .singleElement().satisfies(e -> {
                    assertThat(e.getLevel()).isEqualTo(Level.ERROR);
                    assertThat(e.getFormattedMessage()).contains("adminAccountId=" + id).doesNotContain(name);
                });
        mvc.perform(login("/admin/login", name, PASSWORD, ip))
                .andExpect(unauthenticated()).andExpect(redirectedUrl("/admin/login?locked"));
        assertThat(failures.locked(Kind.ADMIN)).containsKey(id);

        // only a システム管理者 reaches the unlock
        mvc.perform(post("/admin/accounts/" + id + "/unlock").with(user("x").roles("ADMIN")).with(csrf()))
                .andExpect(status().isForbidden());
        assertThat(failures.unlock(Kind.ADMIN, id)).isTrue();
        assertThat(failures.unlock(Kind.ADMIN, id)).isFalse();
        mvc.perform(login("/admin/login", name, PASSWORD, ip)).andExpect(authenticated());
    }

    @Test void customerLockLogsWarnAndAdminAndCustomerNamesAreSeparate() throws Exception {
        var logger = (Logger) LoggerFactory.getLogger(LoginThrottle.class);
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        String name = customer();
        long adminId = admin(name);   // an administrator with the same name is a different account
        String ip = newIp();
        try {
            for (int i = 0; i < 5; i++) wrong("/login", name, ip, "/login?error");
        } finally {
            logger.detachAppender(appender);
        }
        assertThat(appender.list).filteredOn(e -> e.getFormattedMessage().startsWith("LOGIN_ACCOUNT_LOCKED"))
                .singleElement().satisfies(e -> assertThat(e.getLevel()).isEqualTo(Level.WARN));
        assertThat(failures.locked(Kind.ADMIN)).doesNotContainKey(adminId);
        mvc.perform(login("/admin/login", name, PASSWORD, ip)).andExpect(authenticated());
    }

    @Test void aDeletedAdministratorRowIsNeverWritten() {
        long keeper = admin("keeper-" + UUID.randomUUID());
        String name = "gone-" + UUID.randomUUID();
        long gone = admin(name);
        jdbc.update("update admin_accounts set enabled=false, deleted_at=localtimestamp, deleted_by_admin_account_id=? where id=?",
                keeper, gone);
        assertThat(failures.recordFailure(Kind.ADMIN, name, LocalDateTime.now(com.example.ecsite.config.TokyoTime.ZONE))).isNull();
        assertThat(failures.unlock(Kind.ADMIN, gone)).isFalse();
        assertThat(row("admin_accounts", name).get("login_failure_count")).isEqualTo(0);
    }

    @Test void passwordResetUnlockAndTheLoginPageNote() throws Exception {
        String name = customer();
        long id = jdbc.queryForObject("select id from users where username=?", Long.class, name);
        String ip = newIp();
        for (int i = 0; i < 5; i++) wrong("/login", name, ip, "/login?error");
        assertThat(failures.lockedUntil(Kind.CUSTOMER, id)).isNotNull();
        assertThat(failures.unlock(Kind.CUSTOMER, id)).isTrue();
        assertThat(failures.lockedUntil(Kind.CUSTOMER, id)).isNull();
        mvc.perform(login("/login", name, PASSWORD, ip)).andExpect(authenticated());
        mvc.perform(get("/login")).andExpect(content().string(Matchers.containsString("しばらくログインできなくなります")))
                .andExpect(content().string(Matchers.not(Matchers.containsString("id=\"login-locked\""))));
        mvc.perform(get("/admin/login")).andExpect(content().string(Matchers.containsString("しばらくログインできなくなります")));
    }
}
