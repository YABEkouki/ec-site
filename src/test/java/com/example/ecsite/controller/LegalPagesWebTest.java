package com.example.ecsite.controller;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.view;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;

/** Feature173: legal pages for guests, footer on guest pages, consent on signup. */
@SpringBootTest
@AutoConfigureMockMvc
class LegalPagesWebTest {

    @Autowired
    private MockMvc mockMvc;

    @Test
    void tokushohoShowsTheSellerFactsAndThePurchaseTermsWithoutLogin() throws Exception {
        mockMvc.perform(get("/legal/tokushoho"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("特定商取引法に基づく表記")))
                .andExpect(content().string(containsString("（開発用）販売事業者名")))
                .andExpect(content().string(containsString("（開発用）所在地")))
                .andExpect(content().string(containsString("（開発用）電話番号")))
                .andExpect(content().string(containsString("contact@ec-site.local")))
                .andExpect(content().string(containsString("550")))
                .andExpect(content().string(containsString("5,000")))
                .andExpect(content().string(containsString("14:00")))
                .andExpect(content().string(containsString("到着から 7 日以内")))
                .andExpect(content().string(containsString("href=\"/legal/privacy\"")));
    }

    @Test
    void privacyAndTermsAreOpenToGuests() throws Exception {
        mockMvc.perform(get("/legal/privacy"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("プライバシーポリシー")))
                .andExpect(content().string(containsString("PAY.JP")));
        mockMvc.perform(get("/legal/terms"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("利用規約")))
                .andExpect(content().string(containsString("地方裁判所")));
    }

    @Test
    void theLoginPageCarriesTheFooter() throws Exception {
        mockMvc.perform(get("/login"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("href=\"/legal/tokushoho\"")))
                .andExpect(content().string(containsString("href=\"/legal/terms\"")));
    }

    @Test
    void signupAsksForTheConsent() throws Exception {
        mockMvc.perform(get("/signup"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("name=\"agreed\"")));
    }

    @Test
    void signupWithoutTheConsentIsRefusedBeforeAnythingIsStored() throws Exception {
        mockMvc.perform(post("/signup").with(csrf())
                        .param("username", "legal-consent-test")
                        .param("email", "legal-consent-test@example.com")
                        .param("password", "password123")
                        .param("confirmPassword", "password123"))
                .andExpect(status().isOk())
                .andExpect(view().name("users/signup"))
                .andExpect(content().string(containsString("利用規約とプライバシーポリシーへの同意が必要です。")));
    }

    @Test
    void otherPathsUnderLegalAreNotFoundRatherThanOpenPages() throws Exception {
        mockMvc.perform(get("/legal/unknown"))
                .andExpect(status().isNotFound())
                .andExpect(content().string(not(containsString("（開発用）所在地"))));
    }
}
