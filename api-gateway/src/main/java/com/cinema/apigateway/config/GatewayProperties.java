package com.cinema.apigateway.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param searchUri      movie-search-service base URI
 * @param reservationUri reservation-service base URI
 * @param readRate       token-bucket refill per second for read traffic (per user, or per IP when anonymous)
 * @param readBurst      bucket capacity for reads
 * @param bookingRate    refill per second for reservation writes (per user)
 * @param bookingBurst   bucket capacity for reservation writes
 */
@ConfigurationProperties(prefix = "gateway")
public record GatewayProperties(String searchUri, String reservationUri, int readRate, int readBurst, int bookingRate,
                                int bookingBurst) {
}
