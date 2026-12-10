package com.example.ecsite.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.Connection;
import java.sql.SQLException;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/** Feature168: the health check address for Route 53. */
@SpringBootTest
@AutoConfigureMockMvc
class HealthControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private DataSource dataSource;

    @Test
    void answersOkWithoutLoginAndWithoutASession() throws Exception {
        MvcResult result = mockMvc.perform(get("/health"))
                .andExpect(status().isOk())
                .andExpect(content().string("OK"))
                .andExpect(header().string("Cache-Control", "no-store"))
                .andReturn();
        assertThat(result.getResponse().getContentType()).startsWith("text/plain");
        assertThat(result.getRequest().getSession(false)).isNull();
        assertThat(result.getResponse().getCookie("JSESSIONID")).isNull();
    }

    @Test
    void otherMethodsAreNotOpened() throws Exception {
        // No CSRF token: the customer chain refuses the POST before it reaches the controller.
        mockMvc.perform(post("/health")).andExpect(status().isForbidden());
    }

    @Test
    void answersNgWhenTheDatabaseDoesNotAnswerAndOkWhenItIsBack() throws Exception {
        DataSource broken = mock(DataSource.class);
        when(broken.getConnection()).thenThrow(new SQLException("connection refused"));
        var unhealthy = new HealthController(broken).health();
        assertThat(unhealthy.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(unhealthy.getBody()).isEqualTo("NG");
        assertThat(unhealthy.getHeaders().getCacheControl()).isEqualTo("no-store");

        DataSource flaky = mock(DataSource.class);
        Connection real = dataSource.getConnection();
        try {
            when(flaky.getConnection())
                    .thenThrow(new SQLException("connection refused"))
                    .thenReturn(real);
            var controller = new HealthController(flaky);
            assertThat(controller.health().getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
            var recovered = controller.health();
            assertThat(recovered.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(recovered.getBody()).isEqualTo("OK");
        } finally {
            if (!real.isClosed()) real.close();
        }
    }
}
