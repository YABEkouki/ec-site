package com.example.ecsite.controller;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import com.example.ecsite.security.CustomUserDetails;

/** Feature173-B: guests browse the top page, the catalog and the announcements; buying stays for members. */
@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class GuestCatalogWebTest {

    private static final String NAME = "f173b-guest-catalog";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbc;

    private long productId;

    @BeforeEach
    void product() {
        productId = jdbc.queryForObject("insert into products(name,price,stock,category_id,tax_category_id) "
                + "select ?,4321,7,(select min(id) from categories),(select min(id) from tax_categories) returning id",
                Long.class, NAME);
    }

    @Test
    void theTopPageIsOpenAndOffersLoginAndSignup() throws Exception {
        mockMvc.perform(get("/"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("href=\"/login\"")))
                .andExpect(content().string(containsString("href=\"/signup\"")))
                .andExpect(content().string(not(containsString("action=\"/logout\""))))
                .andExpect(content().string(not(containsString("href=\"/cart\""))));
    }

    @Test
    void theCatalogListsTheProductForGuests() throws Exception {
        mockMvc.perform(get("/products").param("keyword", NAME))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString(NAME)))
                .andExpect(content().string(containsString("4,321")));
    }

    @Test
    void theDetailShowsPriceAndAsksGuestsToLogInInsteadOfBuying() throws Exception {
        mockMvc.perform(get("/products/{id}", productId))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString(NAME)))
                .andExpect(content().string(containsString("4,321")))
                .andExpect(content().string(containsString("ご購入・お気に入りへの追加には、ログインが必要です。")))
                .andExpect(content().string(not(containsString("action=\"/cart/add\""))))
                .andExpect(content().string(not(containsString("/favorites"))))
                .andExpect(content().string(not(containsString("/reviews\""))));
    }

    @Test
    void reviewerNamesAreHiddenFromGuestsButShownToMembers() throws Exception {
        String reviewer = "f173b-reviewer-name";
        long user = jdbc.queryForObject("insert into users(username,password,created_at,updated_at) "
                + "values(?,'unused',localtimestamp,localtimestamp) returning id", Long.class, reviewer);
        jdbc.update("insert into reviews(product_id,user_id,rating,comment,created_at,updated_at) "
                + "values(?,?,4,'f173b review',localtimestamp,localtimestamp)", productId, user);

        mockMvc.perform(get("/products/{id}", productId))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("f173b review")))
                .andExpect(content().string(containsString("会員")))
                .andExpect(content().string(not(containsString(reviewer))));

        mockMvc.perform(get("/products/{id}", productId).with(user(new CustomUserDetails(user, reviewer, "unused", true,
                        List.of(new SimpleGrantedAuthority("ROLE_USER"))))))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString(reviewer)));
    }

    @Test
    void announcementsAreOpenToGuests() throws Exception {
        mockMvc.perform(get("/announcements")).andExpect(status().isOk());
    }

    @Test
    void buyingAndMemberPagesStillNeedALogin() throws Exception {
        mockMvc.perform(post("/cart/add").with(csrf()).param("productId", String.valueOf(productId)).param("quantity", "1"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/login"));
        mockMvc.perform(post("/products/{id}/favorites", productId).with(csrf()))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/login"));
        mockMvc.perform(post("/products/{id}/reviews", productId).with(csrf()).param("rating", "5"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/login"));
        for (String path : new String[] {"/cart", "/favorites", "/orders", "/mypage", "/checkout"}) {
            mockMvc.perform(get(path))
                    .andExpect(status().is3xxRedirection())
                    .andExpect(redirectedUrl("/login"));
        }
    }
}
