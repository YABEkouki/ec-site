package com.example.ecsite.config;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.http.MediaType.APPLICATION_JSON;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;

import com.example.ecsite.security.AdminUserDetails;

@SpringBootTest
@AutoConfigureMockMvc
class SecurityConfigTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private org.springframework.jdbc.core.JdbcTemplate jdbc;

    @Test
    void unauthenticatedUserIsRedirectedToAdminLoginForAdminPage()
            throws Exception {

        mockMvc.perform(get("/admin"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl(
                        "/admin/login"));
    }

    @Test
    void unauthenticatedUserIsRedirectedToCustomerLoginForCustomerPage()
            throws Exception {

        mockMvc.perform(get("/orders"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl(
                        "/login"));
    }

    @Test
    void customerCannotAccessAdminPage()
            throws Exception {

        mockMvc.perform(
                get("/admin")
                        .with(user("user1")
                                .roles("USER")))
                .andExpect(status().isForbidden());
    }

    @Test
    void adminCannotAccessCustomerPage()
            throws Exception {

        mockMvc.perform(
                get("/orders")
                        .with(user("admin")
                                .roles("ADMIN")))
                .andExpect(status().isForbidden());
    }

    @Test
    void adminLoginPageIsAccessibleWithoutAuthentication()
            throws Exception {

        mockMvc.perform(get("/admin/login"))
                .andExpect(status().isOk());
    }

    @Test
    void customerLoginPageIsAccessibleWithoutAuthentication()
            throws Exception {

        mockMvc.perform(get("/login"))
                .andExpect(status().isOk());
    }

    @Test
    void unauthenticatedUserIsRedirectedToAdminLoginForAdminAccountPage()
            throws Exception {

        mockMvc.perform(get("/admin/accounts"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl(
                        "/admin/login"));
    }

    @Test
    void customerCannotAccessAdminAccountPage()
            throws Exception {

        mockMvc.perform(
                get("/admin/accounts")
                        .with(user("user1")
                                .roles("USER")))
                .andExpect(status().isForbidden());
    }

    @Test
    void adminCanAccessAdminAccountPage()
            throws Exception {

        // Feature163: a real システム管理者 (the role is read from the database on every admin request).
        String username = "security-" + java.util.UUID.randomUUID();
        long id = jdbc.queryForObject("""
                insert into admin_accounts(username,password,enabled,created_at,updated_at,role)
                values (?,'unused',true,localtimestamp,localtimestamp,'SYSTEM_ADMIN') returning id
                """, Long.class, username);
        AdminUserDetails adminUserDetails = new AdminUserDetails(
                id,
                username,
                "encoded-password",
                true,
                List.of(
                        new SimpleGrantedAuthority(
                                "ROLE_SYSTEM_ADMIN")));

        mockMvc.perform(
                get("/admin/accounts")
                        .with(user(adminUserDetails)))
                .andExpect(status().isOk());
    }

    @Test
    void unauthenticatedUserIsRedirectedToCustomerLoginForPasswordChangePage()
            throws Exception {

        mockMvc.perform(
                get("/mypage/password/edit"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl(
                        "/login"));
    }

    @Test
    void unauthenticatedUserIsRedirectedToCustomerLoginForPasswordChangePost()
            throws Exception {

        mockMvc.perform(
                post("/mypage/password")
                        .with(csrf())
                        .param(
                                "currentPassword",
                                "current-password")
                        .param(
                                "newPassword",
                                "new-password")
                        .param(
                                "confirmPassword",
                                "new-password"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl(
                        "/login"));
    }

    @Test
    void passwordChangePostWithoutCsrfIsForbidden()
            throws Exception {

        mockMvc.perform(
                post("/mypage/password")
                        .with(user("user1")
                                .roles("USER"))
                        .param(
                                "currentPassword",
                                "current-password")
                        .param(
                                "newPassword",
                                "new-password")
                        .param(
                                "confirmPassword",
                                "new-password"))
                .andExpect(status().isForbidden());
    }

    @Test
    void payJpWebhookPostIsPublicAndDoesNotRequireCsrf()
            throws Exception {

        mockMvc.perform(
                post("/webhooks/payjp")
                        .header(
                                "X-Payjp-Webhook-Token",
                                "wh_test_dummy")
                        .contentType(APPLICATION_JSON)
                        .content("""
                                {
                                  "id": "evt_test_123",
                                  "type": "payment_flow.succeeded",
                                  "data": {
                                    "id": "pf_test_123"
                                  }
                                }
                                """))
                .andExpect(status().isOk());
    }

    @Test
    void unauthenticatedUserCanViewHomePage()
            throws Exception {

        // Feature173-B: guests may browse the top page.
        mockMvc.perform(get("/"))
                .andExpect(status().isOk());
    }

    @Test
    void unauthenticatedUserCanViewAnnouncementPage()
            throws Exception {

        // Feature173-B: guests may read announcements.
        mockMvc.perform(get("/announcements"))
                .andExpect(status().isOk());
    }

    @Test
    void unauthenticatedUserIsRedirectedToCustomerLoginForCartPage()
            throws Exception {

        mockMvc.perform(get("/cart"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl(
                        "/login"));
    }

}
