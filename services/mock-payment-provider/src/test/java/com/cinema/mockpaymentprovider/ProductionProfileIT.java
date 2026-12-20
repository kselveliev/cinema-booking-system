package com.cinema.mockpaymentprovider;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;

/** Without the dev profile the failure-injection endpoints do not exist at all. */
class ProductionProfileIT extends AbstractProviderIT {

    @Autowired
    TestRestTemplate http;

    @Test
    void adminEndpointsAreAbsentOutsideTheDevProfile() {
        var response = http.exchange("/admin/failure-mode", HttpMethod.POST,
                new HttpEntity<>("{\"mode\":\"OUTAGE\"}", headers(null)), JsonNode.class);
        assertThat(response.getStatusCode().value()).isEqualTo(404);
    }
}
