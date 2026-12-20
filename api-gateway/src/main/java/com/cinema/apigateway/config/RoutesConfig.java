package com.cinema.apigateway.config;

import java.security.Principal;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.cloud.gateway.filter.ratelimit.KeyResolver;
import org.springframework.cloud.gateway.filter.ratelimit.RedisRateLimiter;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.cloud.gateway.route.builder.RouteLocatorBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import reactor.core.publisher.Mono;

/**
 * Routes are explicit allow-listed path prefixes. {@code /internal/**} (service-to-service APIs) is never routed,
 * so it is unreachable from outside; the services also require an internal token.
 */
@Configuration
public class RoutesConfig {

    /** Rate-limit key: the authenticated subject, otherwise the client IP. */
    @Bean
    @Primary
    KeyResolver userOrIpKeyResolver() {
        return exchange -> exchange.getPrincipal()
                .map(Principal::getName)
                .map(name -> "user:" + name)
                .switchIfEmpty(Mono.fromSupplier(() -> "ip:" + Optional.ofNullable(exchange.getRequest().getRemoteAddress())
                        .map(a -> a.getAddress().getHostAddress()).orElse("unknown")));
    }

    @Bean
    @Primary
    RedisRateLimiter readRateLimiter(GatewayProperties props) {
        return new RedisRateLimiter(props.readRate(), props.readBurst(), 1);
    }

    @Bean
    RedisRateLimiter bookingRateLimiter(GatewayProperties props) {
        return new RedisRateLimiter(props.bookingRate(), props.bookingBurst(), 1);
    }

    @Bean
    RouteLocator routes(RouteLocatorBuilder builder, GatewayProperties props, KeyResolver keyResolver,
                        @Qualifier("readRateLimiter") RedisRateLimiter readRateLimiter,
                        @Qualifier("bookingRateLimiter") RedisRateLimiter bookingRateLimiter) {
        // Explicit qualifiers: @Primary would otherwise win over parameter-name matching.
        return builder.routes()
                .route("reservation-create", r -> r.path("/api/v1/reservations").and().method(HttpMethod.POST)
                        .filters(f -> f.requestRateLimiter(c -> c.setRateLimiter(bookingRateLimiter)
                                .setKeyResolver(keyResolver).setStatusCode(HttpStatus.TOO_MANY_REQUESTS)))
                        .uri(props.reservationUri()))
                .route("reservations", r -> r.path("/api/v1/reservations", "/api/v1/reservations/**")
                        .filters(f -> f.requestRateLimiter(c -> c.setRateLimiter(readRateLimiter)
                                .setKeyResolver(keyResolver).setStatusCode(HttpStatus.TOO_MANY_REQUESTS)))
                        .uri(props.reservationUri()))
                .route("payment-webhooks", r -> r.path("/api/v1/payments/webhooks").and().method(HttpMethod.POST)
                        .uri(props.reservationUri()))
                .route("reservation-admin", r -> r.path("/api/v1/admin/outbox/**", "/api/v1/admin/jobs/**")
                        .uri(props.reservationUri()))
                .route("catalog", r -> r.path("/api/v1/movies/**", "/api/v1/movies", "/api/v1/cinemas/**",
                                "/api/v1/cinemas", "/api/v1/screenings/**", "/api/v1/screenings", "/api/v1/admin/movies/**")
                        .filters(f -> f.requestRateLimiter(c -> c.setRateLimiter(readRateLimiter)
                                .setKeyResolver(keyResolver).setStatusCode(HttpStatus.TOO_MANY_REQUESTS)))
                        .uri(props.searchUri()))
                .build();
    }
}
