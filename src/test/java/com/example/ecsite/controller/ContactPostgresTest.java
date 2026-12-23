package com.example.ecsite.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.flash;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.model;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.view;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.example.ecsite.security.AdminUserDetails;
import com.example.ecsite.security.CustomUserDetails;
import com.example.ecsite.support.TestPostgres;

/** Feature184-A: the contact form (guests and members), its guards, and the admin screens. */
@SpringBootTest(properties = {"app.payment.discrepancy-audit.notification.enabled=false",
        "app.payment.discrepancy-audit.enabled=false", "app.payment.reconciliation.enabled=false",
        "spring.jpa.hibernate.ddl-auto=validate", "spring.jpa.show-sql=false"})
@AutoConfigureMockMvc
@Testcontainers
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ContactPostgresTest {

    @Container static final PostgreSQLContainer POSTGRES = TestPostgres.container();

    @DynamicPropertySource static void database(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        r.add("spring.datasource.username", POSTGRES::getUsername);
        r.add("spring.datasource.password", POSTGRES::getPassword);
        r.add("spring.flyway.url", POSTGRES::getJdbcUrl);
        r.add("spring.flyway.user", POSTGRES::getUsername);
        r.add("spring.flyway.password", POSTGRES::getPassword);
    }

    static final AtomicInteger IPS = new AtomicInteger(10);

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;

    /** Each test sends from its own address so the per-IP limit never mixes tests. */
    static String newIp() {
        return "203.0.113." + IPS.incrementAndGet();
    }

    static MockHttpServletRequestBuilder send(String ip, String marker) {
        return post("/contact").with(csrf()).with(r -> { r.setRemoteAddr(ip); return r; })
                .param("name", "山田 花子").param("email", "hanako@example.com").param("category", "ORDER")
                .param("orderNumber", "123").param("body", "届いた商品について " + marker).param("website", "");
    }

    long count(String marker) {
        return jdbc.queryForObject("select count(*) from contact_inquiries where body like ?", Long.class, "%" + marker + "%");
    }

    Map<String, Object> row(String marker) {
        return jdbc.queryForMap("select * from contact_inquiries where body like ?", "%" + marker + "%");
    }

    long customer(String email, String name) {
        long id = jdbc.queryForObject("""
                insert into users(username,password,enabled,created_at,updated_at,email)
                values (?, 'x', true, localtimestamp, localtimestamp, ?) returning id
                """, Long.class, "c-" + UUID.randomUUID(), email);
        if (name != null)
            jdbc.update("""
                    insert into user_profiles(user_id,name,postal_code,prefecture,city,address_line,phone,created_at,updated_at)
                    values (?, ?, '1000001', '東京都', '千代田区', '1-1', '0312345678', localtimestamp, localtimestamp)
                    """, id, name);
        return id;
    }

    static RequestPostProcessor member(long id) {
        return user(new CustomUserDetails(id, "member", "unused", true, List.of(new SimpleGrantedAuthority("ROLE_USER"))));
    }

    long adminAccount(String role, boolean deleted) {
        long id = jdbc.queryForObject("""
                insert into admin_accounts(username,password,enabled,created_at,updated_at,role)
                values (?, 'x', true, localtimestamp, localtimestamp, ?) returning id
                """, Long.class, "a-" + UUID.randomUUID(), role);
        if (deleted)
            jdbc.update("update admin_accounts set enabled=false, deleted_at=localtimestamp, deleted_by_admin_account_id=? where id=?",
                    adminAccount("SYSTEM_ADMIN", false), id);
        return id;
    }

    static RequestPostProcessor admin(long id, String role) {
        return user(new AdminUserDetails(id, "admin", "unused", true, List.of(new SimpleGrantedAuthority("ROLE_" + role))));
    }

    @Test void aGuestSendsAnInquiryAndGetsTheReceiptNumber() throws Exception {
        mvc.perform(get("/contact")).andExpect(status().isOk()).andExpect(view().name("contact/form"))
                .andExpect(content().string(containsString("name=\"website\"")));
        String marker = UUID.randomUUID().toString();
        var result = mvc.perform(send(newIp(), marker)).andExpect(redirectedUrl("/contact/done")).andReturn();
        var r = row(marker);
        assertThat(result.getFlashMap().get("receiptNumber")).isEqualTo(r.get("id"));
        assertThat(r.get("user_id")).isNull();
        assertThat(r).containsEntry("name", "山田 花子").containsEntry("email", "hanako@example.com")
                .containsEntry("category", "ORDER").containsEntry("order_number", "123")
                .containsEntry("status", "NEW").containsEntry("notification_state", "PENDING").containsEntry("version", 0);
        mvc.perform(get("/contact/done").flashAttr("receiptNumber", r.get("id")))
                .andExpect(content().string(containsString("受付番号：<strong>" + r.get("id") + "</strong>")));
    }

    @Test void aMembersFormIsPrefilledAndTheInquiryRecordsTheUser() throws Exception {
        long id = customer("member-" + UUID.randomUUID() + "@example.com", "会員 太郎");
        mvc.perform(get("/contact").with(member(id)))
                .andExpect(model().attribute("contactForm", org.hamcrest.Matchers.hasProperty("name", org.hamcrest.Matchers.is("会員 太郎"))))
                .andExpect(content().string(containsString("@example.com")));
        String marker = UUID.randomUUID().toString();
        mvc.perform(send(newIp(), marker).with(member(id))).andExpect(redirectedUrl("/contact/done"));
        assertThat(row(marker).get("user_id")).isEqualTo(id);
    }

    @Test void aMemberWithoutProfileOrAddressStillGetsTheForm() throws Exception {
        long id = jdbc.queryForObject("""
                insert into users(username,password,enabled,created_at,updated_at) values (?, 'x', true, localtimestamp, localtimestamp)
                returning id""", Long.class, "c-" + UUID.randomUUID());
        mvc.perform(get("/contact").with(member(id))).andExpect(status().isOk()).andExpect(view().name("contact/form"));
    }

    @Test void invalidInputStaysOnTheFormAndStoresNothing() throws Exception {
        String marker = UUID.randomUUID().toString();
        mvc.perform(post("/contact").with(csrf()).param("name", " ").param("email", "not-an-address")
                        .param("orderNumber", "12a").param("body", marker + "x".repeat(2000)))
                .andExpect(status().isOk()).andExpect(view().name("contact/form"))
                .andExpect(model().attributeHasFieldErrors("contactForm", "name", "email", "category", "orderNumber", "body"));
        assertThat(count(marker)).isZero();
    }

    @Test void withoutCsrfNothingIsStored() throws Exception {
        String marker = UUID.randomUUID().toString();
        mvc.perform(post("/contact").param("name", "a").param("email", "a@example.com").param("category", "OTHER")
                .param("body", marker)).andExpect(status().isForbidden());
        assertThat(count(marker)).isZero();
    }

    @Test void theHoneypotLooksLikeSuccessButStoresNothing() throws Exception {
        String marker = UUID.randomUUID().toString();
        mvc.perform(send(newIp(), marker).param("website", "https://spam.example"))
                .andExpect(redirectedUrl("/contact/done")).andExpect(flash().attributeCount(0));
        assertThat(count(marker)).isZero();
    }

    @Test void theSixthInquiryFromOneAddressWithinAnHourIsRefused() throws Exception {
        String ip = newIp();
        String marker = UUID.randomUUID().toString();
        for (int i = 0; i < 5; i++) mvc.perform(send(ip, marker + i)).andExpect(redirectedUrl("/contact/done"));
        mvc.perform(send(ip, marker + "6")).andExpect(status().isOk()).andExpect(view().name("contact/form"))
                .andExpect(content().string(containsString("短い時間に続けて送られたため")));
        assertThat(count(marker)).isEqualTo(5);
        // another address is not affected
        mvc.perform(send(newIp(), marker + "7")).andExpect(redirectedUrl("/contact/done"));
    }

    @Test void theAdminScreensAreForAdminsOnly() throws Exception {
        mvc.perform(get("/admin/contacts")).andExpect(redirectedUrl("/admin/login"));
        // a customer principal has no admin role
        mvc.perform(get("/admin/contacts").with(member(customer(null, null)))).andExpect(status().isForbidden());
    }

    @Test void anOperatorSeesTheListAndTheDetailWithTheTextEscaped() throws Exception {
        String marker = UUID.randomUUID().toString();
        mvc.perform(send(newIp(), marker).param("body", "<script>alert(1)</script> " + marker)).andExpect(redirectedUrl("/contact/done"));
        long id = ((Number) row(marker).get("id")).longValue();
        long operator = adminAccount("OPERATOR", false);
        mvc.perform(get("/admin/contacts").with(admin(operator, "OPERATOR"))).andExpect(status().isOk())
                .andExpect(content().string(containsString("/admin/contacts/" + id)));
        mvc.perform(get("/admin/contacts/" + id).with(admin(operator, "OPERATOR"))).andExpect(status().isOk())
                .andExpect(content().string(containsString("&lt;script&gt;alert(1)&lt;/script&gt;")))
                .andExpect(content().string(not(containsString("<script>alert(1)</script>"))))
                .andExpect(content().string(containsString("hanako@example.com")))
                .andExpect(content().string(containsString("この番号の注文はありません")));
        mvc.perform(get("/admin/contacts/999999999").with(admin(operator, "OPERATOR"))).andExpect(status().isNotFound());
    }

    @Test void theHandlingStateIsSavedAndALostUpdateIsRefused() throws Exception {
        String marker = UUID.randomUUID().toString();
        mvc.perform(send(newIp(), marker)).andExpect(redirectedUrl("/contact/done"));
        long id = ((Number) row(marker).get("id")).longValue();
        long operator = adminAccount("OPERATOR", false);
        long assignee = adminAccount("ADMIN", false);
        mvc.perform(post("/admin/contacts/" + id).with(csrf()).with(admin(operator, "OPERATOR"))
                        .param("status", "IN_PROGRESS").param("assigneeAdminAccountId", Long.toString(assignee))
                        .param("staffMemo", "返信しました").param("version", "0"))
                .andExpect(redirectedUrl("/admin/contacts/" + id)).andExpect(flash().attribute("successMessage", "対応状況を保存しました。"));
        var saved = row(marker);
        assertThat(saved).containsEntry("status", "IN_PROGRESS").containsEntry("staff_memo", "返信しました").containsEntry("version", 1);
        assertThat(((Number) saved.get("assignee_admin_account_id")).longValue()).isEqualTo(assignee);
        assertThat(((Number) saved.get("updated_by_admin_account_id")).longValue()).isEqualTo(operator);

        // a second screen still holding version 0
        mvc.perform(post("/admin/contacts/" + id).with(csrf()).with(admin(operator, "OPERATOR"))
                        .param("status", "DONE").param("version", "0"))
                .andExpect(redirectedUrl("/admin/contacts/" + id))
                .andExpect(flash().attribute("errorMessage", containsString("ほかの管理者が先に更新しました")));
        assertThat(row(marker)).containsEntry("status", "IN_PROGRESS").containsEntry("version", 1);

        // a deleted admin cannot be made the assignee
        mvc.perform(post("/admin/contacts/" + id).with(csrf()).with(admin(operator, "OPERATOR"))
                        .param("status", "DONE").param("assigneeAdminAccountId", Long.toString(adminAccount("OPERATOR", true)))
                        .param("version", "1"))
                .andExpect(flash().attribute("errorMessage", "選んだ担当者は、今は担当にできません。"));
        assertThat(row(marker)).containsEntry("status", "IN_PROGRESS").containsEntry("version", 1);
    }

    @Test void theListFiltersByStatus() throws Exception {
        String marker = UUID.randomUUID().toString();
        mvc.perform(send(newIp(), marker)).andExpect(redirectedUrl("/contact/done"));
        long id = ((Number) row(marker).get("id")).longValue();
        jdbc.update("update contact_inquiries set status='DONE' where id=?", id);
        long operator = adminAccount("OPERATOR", false);
        String link = "/admin/contacts/" + id + "\"";
        mvc.perform(get("/admin/contacts").with(admin(operator, "OPERATOR"))).andExpect(content().string(not(containsString(link))));
        mvc.perform(get("/admin/contacts").param("filter", "DONE").with(admin(operator, "OPERATOR"))).andExpect(content().string(containsString(link)));
        mvc.perform(get("/admin/contacts").param("filter", "ALL").with(admin(operator, "OPERATOR"))).andExpect(content().string(containsString(link)));
    }

    @Test void theFooterAndTheLegalPagesLinkToTheForm() throws Exception {
        mvc.perform(get("/legal/privacy")).andExpect(content().string(containsString("href=\"/contact\"")));
        mvc.perform(get("/legal/tokushoho")).andExpect(content().string(containsString("href=\"/contact\"")));
    }
}
