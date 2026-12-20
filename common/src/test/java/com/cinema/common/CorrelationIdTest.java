package com.cinema.common;

import static org.assertj.core.api.Assertions.assertThat;

import com.cinema.common.web.CorrelationId;
import org.junit.jupiter.api.Test;

class CorrelationIdTest {

    @Test
    void acceptsSafeIds() {
        assertThat(CorrelationId.isValid("3f2a-11.abc_X")).isTrue();
    }

    @Test
    void rejectsLogInjectionAndOversizedValues() {
        assertThat(CorrelationId.isValid("abc\nFAKE LOG LINE")).isFalse();
        assertThat(CorrelationId.isValid("a".repeat(65))).isFalse();
        assertThat(CorrelationId.isValid("")).isFalse();
        assertThat(CorrelationId.isValid(null)).isFalse();
    }
}
