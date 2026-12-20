package com.cinema.reservation.support;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.http.Fault;

/** WireMock stubs that mimic the mock-payment-provider API contract. */
public final class ProviderStubs {

    public static final String AUTH_PATH = "/v1/payments/authorizations";

    private final WireMockServer server;

    public ProviderStubs(WireMockServer server) {
        this.server = server;
    }

    public static String paymentJson(String paymentId, String reference, String status) {
        return "{\"paymentId\":\"" + paymentId + "\",\"merchantReference\":\"" + reference + "\",\"status\":\"" + status
                + "\",\"amountMinor\":1200,\"currency\":\"EUR\"}";
    }

    private static ResponseDefinitionBuilder json(int status, String body) {
        return aResponse().withStatus(status).withHeader("Content-Type", "application/json").withBody(body);
    }

    /** Authorization succeeds; echoes the merchant reference from the request body. */
    public void authorizeOk() {
        server.stubFor(post(urlPathEqualTo(AUTH_PATH)).willReturn(json(201,
                "{\"paymentId\":\"pay_{{randomValue length=12 type='ALPHANUMERIC'}}\","
                        + "\"merchantReference\":\"{{jsonPath request.body '$.merchantReference'}}\","
                        + "\"status\":\"AUTHORIZED\",\"amountMinor\":{{jsonPath request.body '$.amountMinor'}},"
                        + "\"currency\":\"EUR\"}")));
    }

    public void authorizeDeclined() {
        server.stubFor(post(urlPathEqualTo(AUTH_PATH))
                .willReturn(json(402, "{\"error\":\"card_declined\",\"message\":\"Insufficient funds\"}")));
    }

    public void authorizeStatus(int status) {
        server.stubFor(post(urlPathEqualTo(AUTH_PATH)).willReturn(json(status, "{\"error\":\"unavailable\"}")));
    }

    public void authorizeDelayedMs(int delayMs) {
        server.stubFor(post(urlPathEqualTo(AUTH_PATH)).willReturn(json(201, "{}").withFixedDelay(delayMs)));
    }

    public void authorizeFault(Fault fault) {
        server.stubFor(post(urlPathEqualTo(AUTH_PATH)).willReturn(aResponse().withFault(fault)));
    }

    public void captureOk() {
        server.stubFor(post(urlPathMatching("/v1/payments/[^/]+/capture")).willReturn(json(200,
                "{\"paymentId\":\"{{request.pathSegments.[2]}}\",\"merchantReference\":\"n/a\","
                        + "\"status\":\"CAPTURED\",\"amountMinor\":1200,\"currency\":\"EUR\"}")));
    }

    public void captureRejected() {
        server.stubFor(post(urlPathMatching("/v1/payments/[^/]+/capture"))
                .willReturn(json(409, "{\"error\":\"invalid_state\",\"message\":\"Authorization expired\"}")));
    }

    public void cancelOk() {
        server.stubFor(post(urlPathMatching("/v1/payments/[^/]+/cancel")).willReturn(json(200,
                "{\"paymentId\":\"{{request.pathSegments.[2]}}\",\"merchantReference\":\"n/a\","
                        + "\"status\":\"CANCELLED\",\"amountMinor\":1200,\"currency\":\"EUR\"}")));
    }

    public void refundOk() {
        server.stubFor(post(urlPathMatching("/v1/payments/[^/]+/refunds")).willReturn(json(200,
                "{\"paymentId\":\"{{request.pathSegments.[2]}}\",\"merchantReference\":\"n/a\","
                        + "\"status\":\"REFUNDED\",\"amountMinor\":1200,\"currency\":\"EUR\"}")));
    }

    public void refundFails() {
        server.stubFor(post(urlPathMatching("/v1/payments/[^/]+/refunds")).willReturn(json(500, "{\"error\":\"internal\"}")));
    }

    public void lookupReturns(String reference, String paymentId, String status) {
        server.stubFor(get(urlPathEqualTo("/v1/payments")).withQueryParam("merchantReference", equalTo(reference))
                .willReturn(json(200, paymentJson(paymentId, reference, status))));
    }

    public void lookupNotFound(String reference) {
        server.stubFor(get(urlPathEqualTo("/v1/payments")).withQueryParam("merchantReference", equalTo(reference))
                .willReturn(json(404, "{\"error\":\"not_found\"}")));
    }

    public void happyPath() {
        authorizeOk();
        captureOk();
        cancelOk();
        refundOk();
    }
}
