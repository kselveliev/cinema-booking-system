package com.cinema.reservation.exception;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.SQLTransientConnectionException;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Pool exhaustion found in the k6 contention run (docs/LOAD_TESTING.md) must be a retryable 503, not a 500. */
class OverloadMappingTest {

    @RestController
    static class Saturated {
        @GetMapping("/saturated")
        String call() {
            throw new CannotGetJdbcConnectionException("pool exhausted",
                    new SQLTransientConnectionException("HikariPool-1 - Connection is not available"));
        }
    }

    @Test
    void connectionPoolExhaustionIsAShedding503WithRetryAfter() throws Exception {
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new Saturated())
                .setControllerAdvice(new GlobalExceptionHandler()).build();
        mvc.perform(get("/saturated"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().string("Retry-After", "1"))
                .andExpect(jsonPath("$.type").value(org.hamcrest.Matchers.endsWith("/overloaded")));
    }
}
