package com.cinema.moviesearch.config;

import com.cinema.common.security.InternalApiTokenFilter;
import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

@Configuration
public class AppConfig {

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    /** Short timeouts: browsing must stay fast even if the reservation service is slow. */
    @Bean
    RestClient reservationRestClient(RestClient.Builder builder,
                                     @Value("${catalog.reservation-service.base-url}") String baseUrl,
                                     @Value("${catalog.reservation-service.connect-timeout}") Duration connectTimeout,
                                     @Value("${catalog.reservation-service.read-timeout}") Duration readTimeout,
                                     @Value("${cinema.internal-api.token}") String internalToken) {
        HttpClient httpClient = HttpClient.newBuilder().connectTimeout(connectTimeout).build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(httpClient);
        factory.setReadTimeout(readTimeout);
        return builder.baseUrl(baseUrl)
                .requestFactory(factory)
                .defaultHeader(InternalApiTokenFilter.HEADER, internalToken)
                .build();
    }
}
