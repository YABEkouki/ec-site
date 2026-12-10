package com.example.ecsite.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestBuilders.formLogin;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.security.test.web.servlet.response.SecurityMockMvcResultMatchers.authenticated;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.example.ecsite.entity.AdminRole;
import com.example.ecsite.support.TestPostgres;

/**
 * Feature163: the three administrator roles (V124) — database rules, the screens each role may open, the role
 * read again on every request, and the account screen recording who changed a role.
 */
@SpringBootTest(properties = {"app.payment.discrepancy-audit.notification.enabled=false",
        "app.payment.discrepancy-audit.enabled=false", "app.payment.reconciliation.enabled=false",
        "spring.jpa.hibernate.ddl-auto=validate", "spring.jpa.show-sql=false"})
@AutoConfigureMockMvc
@Testcontainers
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class AdminRolesPostgresTest {

    @Container static final PostgreSQLContainer POSTGRES = TestPostgres.container();

    @DynamicPropertySource static void database(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        r.add("spring.datasource.username", POSTGRES::getUsername);
        r.add("spring.datasource.password", POSTGRES::getPassword);
        r.add("spring.flyway.url", POSTGRES::getJdbcUrl);
        r.add("spring.flyway.user", POSTGRES::getUsername);
        r.add("spring.flyway.password", POSTGRES::getPassword);
    }

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired PasswordEncoder passwordEncoder;
    @Autowired TransactionTemplate tx;

    private long account(AdminRole role) {
        return account(role, false);
    }

    private long account(AdminRole role, boolean emergency) {
        return jdbc.queryForObject("""
                insert into admin_accounts(username,password,enabled,created_at,updated_at,role,emergency_shipping_allowed)
                values (?,'{noop}unused',true,localtimestamp,localtimestamp,?,?) returning id
                """, Long.class, role.name().toLowerCase() + "-" + UUID.randomUUID(), role.name(), emergency);
    }

    private RequestPostProcessor as(long id, AdminRole role) {
        String username = jdbc.queryForObject("select username from admin_accounts where id=?", String.class, id);
        return user(new AdminUserDetails(id, username, "unused", true, role.authorities()));
    }

    // ---- database (V124) ----------------------------------------------------------------------------------

    @Test
    void anAccountInsertedWithoutARoleIsAnOperatorAndItsCreationIsRecorded() {
        long id = jdbc.queryForObject("""
                insert into admin_accounts(username,password,enabled,created_at,updated_at)
                values (?,'x',true,localtimestamp,localtimestamp) returning id
                """, Long.class, "plain-" + UUID.randomUUID());
        assertThat(jdbc.queryForObject("select role from admin_accounts where id=?", String.class, id))
                .isEqualTo("OPERATOR");
        Map<String, Object> history = jdbc.queryForMap(
                "select * from admin_role_histories where admin_account_id=?", id);
        assertThat(history.get("role")).isEqualTo("OPERATOR");
        assertThat(history.get("changed_by_admin_account_id")).isNull();
        assertThat(history.get("changed_by_db_user")).isEqualTo(POSTGRES.getUsername());
    }

    @Test
    void anOperatorCannotHoldTheEmergencyShippingPermission() {
        long id = account(AdminRole.OPERATOR);
        assertThatThrownBy(() -> jdbc.update(
                "update admin_accounts set emergency_shipping_allowed=true where id=?", id))
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("admin_accounts_emergency_role_check");
        long admin = account(AdminRole.ADMIN, true);
        assertThatThrownBy(() -> jdbc.update("update admin_accounts set role='OPERATOR' where id=?", admin))
                .hasMessageContaining("admin_accounts_emergency_role_check");
        long plain = account(AdminRole.ADMIN);
        assertThatThrownBy(() -> jdbc.update("update admin_accounts set role='OWNER' where id=?", plain))
                .hasMessageContaining("admin_accounts_role_check");
    }

    @Test
    void roleAndPermissionChangesNameTheActingAdministratorOnlyWhenTheApplicationSaysSo() {
        long actor = account(AdminRole.SYSTEM_ADMIN);
        long target = account(AdminRole.OPERATOR);
        tx.executeWithoutResult(s -> {
            jdbc.queryForObject("select set_config('ecsite.actor_admin_account_id', ?, true)", String.class,
                    String.valueOf(actor));
            jdbc.update("update admin_accounts set role='ADMIN', emergency_shipping_allowed=true where id=?", target);
        });
        jdbc.update("update admin_accounts set role='SYSTEM_ADMIN' where id=?", target);

        List<Map<String, Object>> roles = jdbc.queryForList(
                "select role, changed_by_admin_account_id from admin_role_histories where admin_account_id=? order by id",
                target);
        assertThat(roles).extracting(r -> r.get("role")).containsExactly("OPERATOR", "ADMIN", "SYSTEM_ADMIN");
        assertThat(roles).extracting(r -> r.get("changed_by_admin_account_id")).containsExactly(null, actor, null);
        assertThat(jdbc.queryForObject("""
                select changed_by_admin_account_id from admin_emergency_shipping_permission_histories
                where admin_account_id=? and allowed
                """, Long.class, target)).isEqualTo(actor);
    }

    @Test
    void roleHistoryIsWrittenByTheTriggerOnlyAndIsAppendOnly() {
        long id = account(AdminRole.ADMIN);
        assertThatThrownBy(() -> jdbc.update("""
                insert into admin_role_histories(admin_account_id,role,changed_at,changed_by_db_user)
                values (?,'SYSTEM_ADMIN',localtimestamp,'me')
                """, id)).hasMessageContaining("append-only");
        assertThatThrownBy(() -> jdbc.update("update admin_role_histories set role='SYSTEM_ADMIN' where admin_account_id=?", id))
                .hasMessageContaining("append-only");
        assertThatThrownBy(() -> jdbc.update("delete from admin_role_histories where admin_account_id=?", id))
                .hasMessageContaining("append-only");
        assertThatThrownBy(() -> jdbc.execute("truncate admin_role_histories cascade"))
                .hasMessageContaining("append-only");
    }

    @Test
    void theLastEnabledSystemAdministratorCannotBeDemotedDisabledOrDeleted() {
        long last = account(AdminRole.SYSTEM_ADMIN);
        jdbc.update("update admin_accounts set role='ADMIN' where role='SYSTEM_ADMIN' and id<>?", last);

        assertThatThrownBy(() -> jdbc.update("update admin_accounts set role='ADMIN' where id=?", last))
                .hasMessageContaining("At least one enabled SYSTEM_ADMIN");
        assertThatThrownBy(() -> jdbc.update("update admin_accounts set enabled=false where id=?", last))
                .hasMessageContaining("At least one enabled SYSTEM_ADMIN");
        // Deleting is refused as well (the role history keeps the account; the trigger would refuse it too).
        assertThatThrownBy(() -> jdbc.update("delete from admin_accounts where id=?", last))
                .isInstanceOf(DataAccessException.class);

        long second = account(AdminRole.SYSTEM_ADMIN);
        jdbc.update("update admin_accounts set role='ADMIN' where id=?", last);
        assertThat(jdbc.queryForObject("select count(*) from admin_accounts where role='SYSTEM_ADMIN' and enabled",
                Integer.class)).isEqualTo(1);
        jdbc.update("update admin_accounts set role='SYSTEM_ADMIN' where id=?", last);
        assertThat(second).isPositive();
    }

    // ---- login and screens ---------------------------------------------------------------------------------

    @Test
    void loginGivesTheRoleAndEveryLowerRole() throws Exception {
        String username = "login-" + UUID.randomUUID();
        jdbc.update("""
                insert into admin_accounts(username,password,enabled,created_at,updated_at,role)
                values (?,?,true,localtimestamp,localtimestamp,'ADMIN')
                """, username, passwordEncoder.encode("password123"));
        mvc.perform(formLogin("/admin/login").user(username).password("password123"))
                .andExpect(authenticated().withAuthentication(a -> assertThat(a.getAuthorities())
                        .extracting(org.springframework.security.core.GrantedAuthority::getAuthority)
                        .filteredOn(name -> name.startsWith("ROLE_"))
                        .containsExactlyInAnyOrder("ROLE_OPERATOR", "ROLE_ADMIN")));
    }

    static final String[] OPERATOR_PAGES = {"/admin", "/admin/orders", "/admin/orders/action-required",
            "/admin/order-holds", "/admin/unpaid-orders", "/admin/emergency-shipments", "/admin/warehouse-exports",
            "/admin/products", "/admin/categories", "/admin/customers", "/admin/customer-notifications",
            "/admin/announcements", "/admin/order-status-histories", "/admin/user-enabled-histories",
            "/admin/account"};

    static final String[] BUSINESS_ADMIN_PAGES = {"/admin/payment-discrepancies", "/admin/payment-discrepancy-audits",
            "/admin/payment-audit-notifications", "/admin/operations", "/admin/business-calendar", "/admin/sales",
            "/admin/warehouse-shipments"};

    static final String[] SYSTEM_ADMIN_PAGES = {"/admin/accounts", "/admin/accounts/new"};

    @Test
    void eachRoleOpensItsOwnScreensAndIsRefusedTheOthers() throws Exception {
        long operator = account(AdminRole.OPERATOR);
        long admin = account(AdminRole.ADMIN);
        long system = account(AdminRole.SYSTEM_ADMIN);
        for (String page : OPERATOR_PAGES) {
            mvc.perform(get(page).with(as(operator, AdminRole.OPERATOR))).andExpect(status().isOk());
        }
        for (String page : BUSINESS_ADMIN_PAGES) {
            mvc.perform(get(page).with(as(operator, AdminRole.OPERATOR))).andExpect(status().isForbidden());
            mvc.perform(get(page).with(as(admin, AdminRole.ADMIN))).andExpect(status().isOk());
        }
        for (String page : SYSTEM_ADMIN_PAGES) {
            mvc.perform(get(page).with(as(operator, AdminRole.OPERATOR))).andExpect(status().isForbidden());
            mvc.perform(get(page).with(as(admin, AdminRole.ADMIN))).andExpect(status().isForbidden());
            mvc.perform(get(page).with(as(system, AdminRole.SYSTEM_ADMIN))).andExpect(status().isOk());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"/admin/orders/1/capture-and-ship", "/admin/orders/1/cancel",
            "/admin/orders/1/cancel-expired-authorization", "/admin/orders/1/close-unpaid",
            "/admin/orders/1/close-unfinished-change", "/admin/orders/1/close-expired-change",
            "/admin/orders/1/confirm-abort-cancel", "/admin/orders/1/capture/requery",
            "/admin/orders/1/start-shipping-preparation", "/admin/orders/1/stop-shipment",
            "/admin/orders/1/stop-shipment/recheck", "/admin/orders/1/stop-shipment/withdraw",
            "/admin/customers/1/enabled", "/admin/warehouse-shipments", "/admin/business-calendar/holidays",
            "/admin/payment-discrepancies/1/recheck", "/admin/accounts"})
    void anOperatorCannotPostPaymentMovingOrSettingsActions(String url) throws Exception {
        long operator = account(AdminRole.OPERATOR);
        mvc.perform(post(url).with(as(operator, AdminRole.OPERATOR)).with(csrf())).andExpect(status().isForbidden());
    }

    @Test
    void theHeaderShowsEachRoleOnlyItsMenus() throws Exception {
        String operator = mvc.perform(get("/admin").with(as(account(AdminRole.OPERATOR), AdminRole.OPERATOR)))
                .andReturn().getResponse().getContentAsString();
        assertThat(operator).contains("（運用担当者）", "<summary>注文・出荷</summary>", "/admin/warehouse-exports")
                .doesNotContain("<summary>決済</summary>", "<summary>運用・設定</summary>",
                        "href=\"/admin/warehouse-shipments\"", "href=\"/admin/accounts\"",
                        "href=\"/admin/payment-discrepancies\"");

        String admin = mvc.perform(get("/admin").with(as(account(AdminRole.ADMIN), AdminRole.ADMIN)))
                .andReturn().getResponse().getContentAsString();
        assertThat(admin).contains("（業務管理者）", "<summary>決済</summary>", "<summary>運用・設定</summary>",
                "href=\"/admin/warehouse-shipments\"").doesNotContain("href=\"/admin/accounts\"");

        String system = mvc.perform(get("/admin").with(as(account(AdminRole.SYSTEM_ADMIN), AdminRole.SYSTEM_ADMIN)))
                .andReturn().getResponse().getContentAsString();
        assertThat(system).contains("（システム管理者）", "href=\"/admin/accounts\"");
    }

    // ---- the role is read again on every request -------------------------------------------------------------

    @Test
    void aDemotionTakesEffectOnTheNextRequestWithoutSigningInAgain() throws Exception {
        long id = account(AdminRole.ADMIN);
        RequestPostProcessor signedIn = as(id, AdminRole.ADMIN);
        mvc.perform(get("/admin/sales").with(signedIn)).andExpect(status().isOk());

        jdbc.update("update admin_accounts set role='OPERATOR' where id=?", id);
        mvc.perform(get("/admin/sales").with(signedIn)).andExpect(status().isForbidden());
        mvc.perform(get("/admin/orders").with(signedIn)).andExpect(status().isOk());

        jdbc.update("update admin_accounts set role='SYSTEM_ADMIN' where id=?", id);
        mvc.perform(get("/admin/accounts").with(signedIn)).andExpect(status().isOk());
    }

    @Test
    void aDisabledAdministratorIsSignedOutAtOnce() throws Exception {
        long id = account(AdminRole.ADMIN);
        RequestPostProcessor signedIn = as(id, AdminRole.ADMIN);
        jdbc.update("update admin_accounts set enabled=false where id=?", id);
        mvc.perform(get("/admin/orders").with(signedIn)).andExpect(redirectedUrl("/admin/login?disabled"));
        mvc.perform(get("/admin/login").param("disabled", ""))
                .andExpect(status().isOk());
    }

    // ---- the account screen ----------------------------------------------------------------------------------

    @Test
    void aSystemAdministratorCreatesAnAccountWithARoleAndThePermission() throws Exception {
        long actor = account(AdminRole.SYSTEM_ADMIN);
        String username = "made-" + UUID.randomUUID().toString().substring(0, 8);
        mvc.perform(post("/admin/accounts").with(as(actor, AdminRole.SYSTEM_ADMIN)).with(csrf())
                        .param("username", username).param("password", "password123")
                        .param("confirmPassword", "password123").param("role", "ADMIN")
                        .param("emergencyShippingAllowed", "true"))
                .andExpect(redirectedUrl("/admin/accounts"));

        Map<String, Object> row = jdbc.queryForMap(
                "select id, role, emergency_shipping_allowed from admin_accounts where username=?", username);
        assertThat(row.get("role")).isEqualTo("ADMIN");
        assertThat(row.get("emergency_shipping_allowed")).isEqualTo(true);
        long id = ((Number) row.get("id")).longValue();
        assertThat(jdbc.queryForObject("select changed_by_admin_account_id from admin_role_histories where admin_account_id=?",
                Long.class, id)).isEqualTo(actor);
        assertThat(jdbc.queryForObject("""
                select changed_by_admin_account_id from admin_emergency_shipping_permission_histories
                where admin_account_id=?
                """, Long.class, id)).isEqualTo(actor);
    }

    @Test
    void anOperatorCannotBeGivenThePermissionOnTheScreen() throws Exception {
        long actor = account(AdminRole.SYSTEM_ADMIN);
        String username = "op-" + UUID.randomUUID().toString().substring(0, 8);
        String body = mvc.perform(post("/admin/accounts").with(as(actor, AdminRole.SYSTEM_ADMIN)).with(csrf())
                        .param("username", username).param("password", "password123")
                        .param("confirmPassword", "password123").param("role", "OPERATOR")
                        .param("emergencyShippingAllowed", "true"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(body).contains("運用担当者には緊急出荷の権限を付けられません。");
        assertThat(jdbc.queryForObject("select count(*) from admin_accounts where username=?", Integer.class, username))
                .isZero();
    }

    @Test
    void aSystemAdministratorChangesAnotherAccountsRoleButNotTheirOwn() throws Exception {
        long actor = account(AdminRole.SYSTEM_ADMIN);
        long target = account(AdminRole.ADMIN, true);
        String targetName = jdbc.queryForObject("select username from admin_accounts where id=?", String.class, target);
        mvc.perform(post("/admin/accounts/" + target + "/edit").with(as(actor, AdminRole.SYSTEM_ADMIN)).with(csrf())
                        .param("username", targetName).param("enabled", "true").param("role", "OPERATOR"))
                .andExpect(redirectedUrl("/admin/accounts"));
        Map<String, Object> row = jdbc.queryForMap(
                "select role, emergency_shipping_allowed from admin_accounts where id=?", target);
        assertThat(row.get("role")).isEqualTo("OPERATOR");
        assertThat(row.get("emergency_shipping_allowed")).isEqualTo(false);
        assertThat(jdbc.queryForObject("""
                select changed_by_admin_account_id from admin_role_histories
                where admin_account_id=? order by id desc limit 1
                """, Long.class, target)).isEqualTo(actor);

        String actorName = jdbc.queryForObject("select username from admin_accounts where id=?", String.class, actor);
        String body = mvc.perform(post("/admin/accounts/" + actor + "/edit").with(as(actor, AdminRole.SYSTEM_ADMIN))
                        .with(csrf()).param("username", actorName).param("enabled", "true").param("role", "ADMIN"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(body).contains("ログイン中の管理者アカウントの権限と緊急出荷の権限は変更できません。");
        assertThat(jdbc.queryForObject("select role from admin_accounts where id=?", String.class, actor))
                .isEqualTo("SYSTEM_ADMIN");
    }
}
