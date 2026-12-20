package com.cinema.apigateway;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.any;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.testcontainers.containers.GenericContainer;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "gateway.jwt.secret=" + GatewayIT.SECRET,
        "gateway.booking-rate=1",
        "gateway.booking-burst=2",
        "management.server.port=0"})
class GatewayIT {

    static final String SECRET = "gateway-test-secret-gateway-test-secret";
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);
    static final WireMockServer BACKEND = new WireMockServer(WireMockConfiguration.options().dynamicPort());

    static {
        REDIS.start();
        BACKEND.start();
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("spring.data.redis.host", REDIS::getHost);
        r.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        r.add("gateway.search-uri", BACKEND::baseUrl);
        r.add("gateway.reservation-uri", BACKEND::baseUrl);
    }

    @Autowired
    WebTestClient client;

    @BeforeEach
    void stubs() {
        BACKEND.resetAll();
        BACKEND.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200).withHeader("Content-Type", "application/json")
                .withBody("{}")));
    }

    static String token(String subject, List<String> roles) throws Exception {
        JWTClaimsSet claims = new JWTClaimsSet.Builder().subject(subject).issuer("cinema-booking-dev").claim("roles", roles)
                .issueTime(new Date()).expirationTime(Date.from(Instant.now().plusSeconds(600))).build();
        SignedJWT jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), claims);
        jwt.sign(new MACSigner(SECRET.getBytes(StandardCharsets.UTF_8)));
        return jwt.serialize();
    }

    @Test
    void publicCatalogReadsAreRoutedWithACorrelationId() {
        client.get().uri("/api/v1/movies?q=star").header("X-Correlation-Id", "abc-123").exchange()
                .expectStatus().isOk()
                .expectHeader().valueEquals("X-Correlation-Id", "abc-123");
        BACKEND.verify(getRequestedFor(urlPathEqualTo("/api/v1/movies")).withHeader("X-Correlation-Id", equalTo("abc-123")));
    }

    @Test
    void unsafeCorrelationIdIsReplaced() {
        String id = client.get().uri("/api/v1/movies").header("X-Correlation-Id", "<script>alert(1)</script>").exchange()
                .expectStatus().isOk().returnResult(String.class).getResponseHeaders().getFirst("X-Correlation-Id");
        assertThat(id).doesNotContain("script").matches("[0-9a-f-]{36}");
    }

    @Test
    void reservationsRequireAValidToken() throws Exception {
        client.get().uri("/api/v1/reservations").exchange().expectStatus().isUnauthorized();
        client.get().uri("/api/v1/reservations").header("Authorization", "Bearer not-a-jwt").exchange()
                .expectStatus().isUnauthorized();
        client.get().uri("/api/v1/reservations").header("Authorization", "Bearer " + token("u1", List.of("USER")))
                .exchange().expectStatus().isOk();
    }

    @Test
    void adminRoutesRequireAdminRole() throws Exception {
        client.post().uri("/api/v1/admin/jobs/reconcile").header("Authorization", "Bearer " + token("u1", List.of("USER")))
                .exchange().expectStatus().isForbidden();
        client.post().uri("/api/v1/admin/jobs/reconcile").header("Authorization", "Bearer " + token("a1", List.of("ADMIN")))
                .exchange().expectStatus().isOk();
    }

    @Test
    void internalApisAreNeverRoutedAndInternalTokenIsStripped() throws Exception {
        String jwt = token("u2", List.of("USER"));
        client.get().uri("/internal/screenings/x/seats").header("Authorization", "Bearer " + jwt).exchange()
                .expectStatus().value(s -> assertThat(s).isIn(403, 404));
        client.get().uri("/api/v1/reservations").header("Authorization", "Bearer " + jwt)
                .header("X-Internal-Token", "forged").exchange().expectStatus().isOk();
        BACKEND.verify(0, anyRequestedFor(anyUrl()).withHeader("X-Internal-Token", equalTo("forged")));
    }

    @Test
    void actuatorIsNotExposedOnThePublicPort() {
        client.get().uri("/actuator/prometheus").exchange().expectStatus().value(s -> assertThat(s).isNotEqualTo(200));
        client.get().uri("/actuator/gateway/routes").exchange().expectStatus().value(s -> assertThat(s).isNotEqualTo(200));
    }

    @Test
    void bookingBurstBeyondTheBucketIsRejectedWith429() throws Exception {
        String jwt = token("burst-user", List.of("USER"));
        int tooMany = 0;
        for (int i = 0; i < 6; i++) {
            int status = client.post().uri("/api/v1/reservations").header("Authorization", "Bearer " + jwt)
                    .header("Content-Type", "application/json").bodyValue("{}").exchange()
                    .returnResult(String.class).getStatus().value();
            if (status == 429) {
                tooMany++;
            }
        }
        assertThat(tooMany).as("burst 2, rate 1/s: most of 6 immediate requests are limited").isGreaterThanOrEqualTo(3);
    }
}
