package com.cinema.moviesearch.exception;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

class OverloadMappingTest {

    @RestController
    static class Saturated {
        @GetMapping("/saturated")
        String call() {
            throw new DataAccessResourceFailureException("Unable to acquire JDBC Connection");
        }
    }

    @Test
    void poolExhaustionIsA503WithRetryAfter() throws Exception {
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new Saturated()).setControllerAdvice(new GlobalExceptionHandler()).build();
        mvc.perform(get("/saturated")).andExpect(status().isServiceUnavailable()).andExpect(header().string("Retry-After", "1"));
    }
}
