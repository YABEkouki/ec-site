package com.example.ecsite.controller;

import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

/** Feature176: by default every response says noindex, and /robots.txt is open to everyone. */
@SpringBootTest
@AutoConfigureMockMvc
class SearchEngineIndexingWebTest {

    @Autowired
    private MockMvc mockMvc;

    @Test
    void everyKindOfResponseCarriesNoindexByDefault() throws Exception {
        for (String path : new String[] {"/", "/login", "/products", "/legal/terms", "/css/style.css",
                "/admin/login", "/cart", "/no-such-page", "/robots.txt"}) {
            mockMvc.perform(get(path))
                    .andExpect(header().string("X-Robots-Tag", "noindex, nofollow"));
        }
    }

    @Test
    void robotsTxtIsOpenAndKeepsCrawlersOutOfMemberAndAdminPagesOnly() throws Exception {
        mockMvc.perform(get("/robots.txt"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_PLAIN))
                .andExpect(content().string(containsString("User-agent: *")))
                .andExpect(content().string(containsString("Disallow: /admin\n")))
                .andExpect(content().string(containsString("Disallow: /checkout\n")))
                .andExpect(content().string(org.hamcrest.Matchers.not(containsString("Disallow: /\n"))));
    }
}
