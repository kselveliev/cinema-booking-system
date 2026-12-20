package com.cinema.apigateway.filter;

import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

/**
 * Runs before security so even rejected requests (401, 429) get a correlation id and an access-log line.
 * An inbound id is accepted only if it is short and safe (prevents log injection); otherwise a new one is generated.
 */
@Component
public class CorrelationAndAccessLogFilter implements WebFilter, Ordered {

    public static final String HEADER = "X-Correlation-Id";
    private static final Pattern SAFE = Pattern.compile("^[A-Za-z0-9._-]{1,64}$");
    private static final Logger ACCESS_LOG = LoggerFactory.getLogger("ACCESS");

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        String inbound = exchange.getRequest().getHeaders().getFirst(HEADER);
        String correlationId = inbound != null && SAFE.matcher(inbound).matches() ? inbound : UUID.randomUUID().toString();
        ServerHttpRequest request = exchange.getRequest().mutate()
                .headers(h -> {
                    h.set(HEADER, correlationId);
                    h.remove("X-Internal-Token"); // never forwarded from the outside world
                })
                .build();
        exchange.getResponse().getHeaders().set(HEADER, correlationId);
        long start = System.nanoTime();
        return chain.filter(exchange.mutate().request(request).build())
                .doFinally(signal -> ACCESS_LOG.info("method={} path={} status={} durationMs={} correlationId={}",
                        request.getMethod(), request.getPath().value(),
                        exchange.getResponse().getStatusCode() == null ? 0 : exchange.getResponse().getStatusCode().value(),
                        (System.nanoTime() - start) / 1_000_000, correlationId));
    }
}
