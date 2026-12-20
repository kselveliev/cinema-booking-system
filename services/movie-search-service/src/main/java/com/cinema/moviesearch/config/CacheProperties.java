package com.cinema.moviesearch.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** All cache TTLs and stampede settings are externalized (application.yml / env). */
@ConfigurationProperties(prefix = "catalog.cache")
public record CacheProperties(
        Duration movieTtl,
        Duration searchTtl,
        Duration cinemaTtl,
        Duration screeningTtl,
        Duration availabilityTtl,
        Duration availabilityStaleTtl,
        double ttlJitter,
        Duration lockTtl,
        Duration lockWaitMax,
        Duration lockPollInterval) {
}
