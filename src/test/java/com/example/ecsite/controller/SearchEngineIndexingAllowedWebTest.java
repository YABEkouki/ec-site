package com.example.ecsite.controller;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;

/** Feature176: with app.search-engines.allow-indexing=true (production) no X-Robots-Tag is sent. */
@SpringBootTest(properties = "app.search-engines.allow-indexing=true")
@AutoConfigureMockMvc
class SearchEngineIndexingAllowedWebTest {

    @Autowired
    private MockMvc mockMvc;

    @Test
    void noHeaderWhenIndexingIsAllowed() throws Exception {
        for (String path : new String[] {"/", "/products", "/robots.txt"}) {
            mockMvc.perform(get(path))
                    .andExpect(status().isOk())
                    .andExpect(header().doesNotExist("X-Robots-Tag"));
        }
    }
}
