package com.example.ecsite.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestBuilders.formLogin;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.security.test.web.servlet.response.SecurityMockMvcResultMatchers.unauthenticated;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.flash;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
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
import com.example.ecsite.entity.OrderHandlingStatus;
import com.example.ecsite.service.AdminAccountDeletionService;
import com.example.ecsite.service.OrderService;
import com.example.ecsite.support.TestPostgres;

/**
 * Feature164: deleting administrator accounts (V125) — only a システム管理者 deletes, never a システム管理者 account;
 * the row stays disabled and frozen, its username stays taken and its orders are unassigned with history.
 */
@SpringBootTest(properties = {"app.payment.discrepancy-audit.notification.enabled=false",
        "app.payment.discrepancy-audit.enabled=false", "app.payment.reconciliation.enabled=false",
        "spring.jpa.hibernate.ddl-auto=validate", "spring.jpa.show-sql=false"})
@AutoConfigureMockMvc
@Testcontainers
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class AdminAccountDeletionPostgresTest {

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
    @Autowired AdminAccountDeletionService deletion;
    @Autowired OrderService orderService;

    private long account(AdminRole role) {
        return account(role, false);
    }

    private long account(AdminRole role, boolean emergency) {
        return jdbc.queryForObject("""
                insert into admin_accounts(username,password,enabled,created_at,updated_at,role,emergency_shipping_allowed)
                values (?,?,true,localtimestamp,localtimestamp,?,?) returning id
                """, Long.class, role.name().toLowerCase() + "-" + UUID.randomUUID(),
                passwordEncoder.encode("password123"), role.name(), emergency);
    }

    private String username(long id) {
        return jdbc.queryForObject("select username from admin_accounts where id=?", String.class, id);
    }

    private RequestPostProcessor as(long id, AdminRole role) {
        return user(new AdminUserDetails(id, username(id), "unused", true, role.authorities()));
    }

    private long orderAssignedTo(long adminId) {
        long user = jdbc.queryForObject("""
                insert into users(username,password,created_at,updated_at)
                values(?,'unused',localtimestamp,localtimestamp) returning id
                """, Long.class, "customer-" + UUID.randomUUID());
        long order = jdbc.queryForObject("""
                insert into orders(acceptance_mode,user_id,total_amount,change_deadline_at)
                values('LEGACY',?,100,localtimestamp) returning id
                """, Long.class, user);
        jdbc.update("update orders set handling_status='IN_PROGRESS', assigned_admin_account_id=? where id=?",
                adminId, order);
        return order;
    }

    // ---- service and database ------------------------------------------------------------------------------

    @ParameterizedTest
    @EnumSource(value = AdminRole.class, names = {"ADMIN", "OPERATOR"})
    void aSystemAdministratorDeletesABusinessAdministratorOrAnOperator(AdminRole role) {
        long actor = account(AdminRole.SYSTEM_ADMIN);
        long target = account(role, role == AdminRole.ADMIN);

        var result = deletion.delete(target, actor, username(actor));

        assertThat(result.username()).isEqualTo(username(target));
        Map<String, Object> row = jdbc.queryForMap("select * from admin_accounts where id=?", target);
        assertThat(row.get("enabled")).isEqualTo(false);
        assertThat(row.get("emergency_shipping_allowed")).isEqualTo(false);
        assertThat(row.get("role")).isEqualTo(role.name());
        assertThat(row.get("deleted_at")).isNotNull();
        assertThat(row.get("deleted_by_admin_account_id")).isEqualTo(actor);
        if (role == AdminRole.ADMIN) {
            assertThat(jdbc.queryForObject("""
                    select changed_by_admin_account_id from admin_emergency_shipping_permission_histories
                    where admin_account_id=? and not allowed
                    """, Long.class, target)).isEqualTo(actor);
        }
    }

    @Test
    void aSystemAdministratorAccountCannotBeDeletedUntilDemoted() {
        long actor = account(AdminRole.SYSTEM_ADMIN);
        long target = account(AdminRole.SYSTEM_ADMIN);

        assertThatThrownBy(() -> deletion.delete(target, actor, username(actor)))
                .hasMessage(AdminAccountDeletionService.SYSTEM_ADMIN_MESSAGE);
        assertThatThrownBy(() -> jdbc.update("""
                update admin_accounts set enabled=false, deleted_at=localtimestamp, deleted_by_admin_account_id=?
                where id=?
                """, actor, target))
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("admin_accounts_deleted_state_check");

        jdbc.update("update admin_accounts set role='OPERATOR' where id=?", target);
        deletion.delete(target, actor, username(actor));
        assertThat(jdbc.queryForObject("select deleted_at is not null from admin_accounts where id=?",
                Boolean.class, target)).isTrue();
    }

    @Test
    void nobodyDeletesTheirOwnAccountAndADeletionHappensOnce() {
        long actor = account(AdminRole.SYSTEM_ADMIN);
        long target = account(AdminRole.OPERATOR);
        assertThatThrownBy(() -> deletion.delete(actor, actor, username(actor)))
                .hasMessage(AdminAccountDeletionService.SELF_MESSAGE);
        deletion.delete(target, actor, username(actor));
        assertThatThrownBy(() -> deletion.delete(target, actor, username(actor)))
                .hasMessage(AdminAccountDeletionService.ALREADY_DELETED_MESSAGE);
    }

    @Test
    void aDeletedAccountIsFrozenAndItsUsernameStaysTaken() {
        long actor = account(AdminRole.SYSTEM_ADMIN);
        long target = account(AdminRole.OPERATOR);
        String name = username(target);
        deletion.delete(target, actor, username(actor));

        for (String change : List.of("enabled=true, deleted_at=null, deleted_by_admin_account_id=null",
                "username='renamed-" + UUID.randomUUID() + "'", "password='x'", "role='ADMIN'",
                "last_login_at=localtimestamp")) {
            assertThatThrownBy(() -> jdbc.update("update admin_accounts set " + change + " where id=?", target))
                    .as(change)
                    .isInstanceOf(DataAccessException.class)
                    .hasMessageContaining("deleted administrator account cannot be changed");
        }
        assertThatThrownBy(() -> jdbc.update("delete from admin_accounts where id=?", target))
                .isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> jdbc.update("""
                insert into admin_accounts(username,password,enabled,created_at,updated_at)
                values (?,'x',true,localtimestamp,localtimestamp)
                """, name))
                .isInstanceOf(DataAccessException.class);
    }

    @Test
    void theDeletedAdministratorsOrdersAreUnassignedWithHistory() {
        long actor = account(AdminRole.SYSTEM_ADMIN);
        long target = account(AdminRole.ADMIN);
        long other = account(AdminRole.ADMIN);
        long first = orderAssignedTo(target);
        long second = orderAssignedTo(target);
        long kept = orderAssignedTo(other);

        var result = deletion.delete(target, actor, username(actor));

        assertThat(result.unassignedOrderCount()).isEqualTo(2);
        assertThat(jdbc.queryForList("select id from orders where assigned_admin_account_id is null and id in (?,?)",
                Long.class, first, second)).containsExactlyInAnyOrder(first, second);
        assertThat(jdbc.queryForObject("select assigned_admin_account_id from orders where id=?", Long.class, kept))
                .isEqualTo(other);
        List<Map<String, Object>> histories = jdbc.queryForList("""
                select order_id, from_admin_account_id, from_admin_username, to_admin_account_id,
                       changed_by_account_id, changed_by_username
                from order_assignee_histories where from_admin_account_id=? order by order_id
                """, target);
        assertThat(histories).extracting(h -> h.get("order_id")).containsExactly(first, second);
        assertThat(histories).allSatisfy(h -> {
            assertThat(h.get("from_admin_username")).isEqualTo(username(target));
            assertThat(h.get("to_admin_account_id")).isNull();
            assertThat(h.get("changed_by_account_id")).isEqualTo(actor);
            assertThat(h.get("changed_by_username")).isEqualTo(username(actor));
        });
    }

    @Test
    void noOrderCanBeAssignedToADeletedAdministrator() {
        long actor = account(AdminRole.SYSTEM_ADMIN);
        long target = account(AdminRole.ADMIN);
        long other = account(AdminRole.ADMIN);
        long order = orderAssignedTo(other);
        deletion.delete(target, actor, username(actor));

        assertThatThrownBy(() -> jdbc.update("update orders set assigned_admin_account_id=? where id=?", target, order))
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("cannot be assigned to a deleted administrator");
        assertThatThrownBy(() -> orderService.changeHandlingStatus(order, OrderHandlingStatus.IN_PROGRESS, target,
                actor, username(actor)))
                .isInstanceOf(IllegalArgumentException.class);
        // An ordinary order update that keeps its assignee is not affected.
        jdbc.update("update orders set handling_status='NEEDS_ACTION' where id=?", order);
    }

    // ---- login and screens ---------------------------------------------------------------------------------

    @Test
    void aDeletedAdministratorCannotLogInAndASignedInOneIsSignedOut() throws Exception {
        long actor = account(AdminRole.SYSTEM_ADMIN);
        long target = account(AdminRole.OPERATOR);
        var login = mvc.perform(formLogin("/admin/login").user(username(target)).password("password123"))
                .andReturn();
        MockHttpSession session = (MockHttpSession) login.getRequest().getSession(false);
        mvc.perform(get("/admin").session(session)).andExpect(status().isOk());

        deletion.delete(target, actor, username(actor));

        mvc.perform(get("/admin").session(session)).andExpect(redirectedUrl("/admin/login?disabled"));
        mvc.perform(formLogin("/admin/login").user(username(target)).password("password123"))
                .andExpect(unauthenticated());
    }

    @ParameterizedTest
    @EnumSource(value = AdminRole.class, names = {"ADMIN", "OPERATOR"})
    void onlyASystemAdministratorMayDelete(AdminRole role) throws Exception {
        long actor = account(role);
        long target = account(AdminRole.OPERATOR);
        mvc.perform(post("/admin/accounts/{id}/delete", target).with(csrf()).with(as(actor, role)))
                .andExpect(status().isForbidden());
        assertThat(jdbc.queryForObject("select deleted_at is null from admin_accounts where id=?",
                Boolean.class, target)).isTrue();
    }

    @Test
    void theScreenDeletesAndTheListHidesDeletedAccountsUnlessAsked() throws Exception {
        long actor = account(AdminRole.SYSTEM_ADMIN);
        long target = account(AdminRole.OPERATOR);
        String name = username(target);

        String edit = mvc.perform(get("/admin/accounts/{id}/edit", target).with(as(actor, AdminRole.SYSTEM_ADMIN)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(edit).contains("このアカウントを削除する");

        mvc.perform(post("/admin/accounts/{id}/delete", target).with(csrf()).with(as(actor, AdminRole.SYSTEM_ADMIN)))
                .andExpect(redirectedUrl("/admin/accounts"))
                .andExpect(flash().attribute("successMessage",
                        "管理者アカウント「" + name + "」を削除しました。担当を外した注文: 0 件"));

        // Accounts are listed 10 per page in id order; the newest ones are on the last page.
        int lastPage = (jdbc.queryForObject("select count(*) from admin_accounts", Integer.class) - 1) / 10;
        int lastVisiblePage = (jdbc.queryForObject("select count(*) from admin_accounts where deleted_at is null",
                Integer.class) - 1) / 10;
        String hidden = mvc.perform(get("/admin/accounts").param("page", String.valueOf(lastVisiblePage))
                        .with(as(actor, AdminRole.SYSTEM_ADMIN)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(hidden).doesNotContain(name).contains(username(actor)).contains("削除済みも表示する");
        String shown = mvc.perform(get("/admin/accounts").param("page", String.valueOf(lastPage))
                        .param("includeDeleted", "true").with(as(actor, AdminRole.SYSTEM_ADMIN)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(shown).contains(name).contains("削除済み（")
                .doesNotContain("/admin/accounts/" + target + "/edit");

        mvc.perform(get("/admin/accounts/{id}/edit", target).with(as(actor, AdminRole.SYSTEM_ADMIN)))
                .andExpect(redirectedUrl("/admin/accounts"))
                .andExpect(flash().attribute("errorMessage", "削除済みの管理者アカウントは編集できません。"));
    }

    @Test
    void theScreenOffersNoDeletionForASystemAdministratorAndRefusesIt() throws Exception {
        long actor = account(AdminRole.SYSTEM_ADMIN);
        long target = account(AdminRole.SYSTEM_ADMIN);
        String edit = mvc.perform(get("/admin/accounts/{id}/edit", target).with(as(actor, AdminRole.SYSTEM_ADMIN)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(edit).doesNotContain("このアカウントを削除する").contains("システム管理者は削除できません。");

        mvc.perform(post("/admin/accounts/{id}/delete", target).with(csrf()).with(as(actor, AdminRole.SYSTEM_ADMIN)))
                .andExpect(redirectedUrl("/admin/accounts/" + target + "/edit"))
                .andExpect(flash().attribute("errorMessage", AdminAccountDeletionService.SYSTEM_ADMIN_MESSAGE));
        assertThat(jdbc.queryForObject("select deleted_at is null from admin_accounts where id=?",
                Boolean.class, target)).isTrue();
    }

    @Test
    void thePagingLinksKeepTheChoice() throws Exception {
        long actor = account(AdminRole.SYSTEM_ADMIN);
        for (int i = 0; i < 11; i++) {
            account(AdminRole.OPERATOR);
        }
        String page = mvc.perform(get("/admin/accounts").param("includeDeleted", "true")
                        .with(as(actor, AdminRole.SYSTEM_ADMIN)))
                .andReturn().getResponse().getContentAsString();
        assertThat(page).contains("includeDeleted=true");
    }
}
