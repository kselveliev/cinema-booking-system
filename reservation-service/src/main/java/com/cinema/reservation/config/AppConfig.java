package com.cinema.reservation.config;

import com.cinema.common.security.InternalApiTokenFilter;
import com.cinema.reservation.payment.PaymentProviderProperties;
import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.ThreadPoolExecutor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpHeaders;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;

@Configuration
public class AppConfig {

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    /**
     * Bounded executor for saga steps: the thread-pool bulkhead between HTTP request threads and slow payment
     * calls. AbortPolicy: when it is full we shed work. The reservation stays "due" and the recovery job picks
     * it up later, so nothing is lost.
     */
    @Bean(name = "sagaExecutor")
    ThreadPoolTaskExecutor sagaExecutor(@Value("${booking.saga-executor.core-size}") int core,
                                        @Value("${booking.saga-executor.max-size}") int max,
                                        @Value("${booking.saga-executor.queue-capacity}") int queue) {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setThreadNamePrefix("saga-");
        executor.setCorePoolSize(core);
        executor.setMaxPoolSize(max);
        executor.setQueueCapacity(queue);
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(20);
        executor.initialize();
        return executor;
    }

    /** Short transaction with a hard timeout for the seat-hold path. */
    @Bean(name = "bookingTx")
    TransactionTemplate bookingTx(PlatformTransactionManager txManager,
                                  @Value("${booking.hold-tx-timeout-seconds}") int timeoutSeconds) {
        TransactionTemplate template = new TransactionTemplate(txManager);
        template.setTimeout(timeoutSeconds);
        return template;
    }

    @Bean
    @Primary
    TransactionTemplate transactionTemplate(PlatformTransactionManager txManager) {
        return new TransactionTemplate(txManager);
    }

    /**
     * Connect timeout plus per-attempt response timeout. Note: a local timeout does not cancel the remote
     * operation. The provider may still complete it, which is why timeouts lead to UNKNOWN, not FAILED.
     */
    @Bean
    RestClient paymentProviderRestClient(RestClient.Builder builder, PaymentProviderProperties props) {
        return builder.clone()
                .baseUrl(props.baseUrl())
                .requestFactory(factory(props.connectTimeout(), props.readTimeout()))
                .defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + props.apiKey())
                .build();
    }

    @Bean
    RestClient notificationRestClient(RestClient.Builder builder,
                                      @Value("${notification.base-url}") String baseUrl,
                                      @Value("${notification.connect-timeout}") Duration connectTimeout,
                                      @Value("${notification.read-timeout}") Duration readTimeout,
                                      @Value("${cinema.internal-api.token}") String internalToken) {
        return builder.clone()
                .baseUrl(baseUrl)
                .requestFactory(factory(connectTimeout, readTimeout))
                .defaultHeader(InternalApiTokenFilter.HEADER, internalToken)
                .build();
    }

    private static JdkClientHttpRequestFactory factory(Duration connectTimeout, Duration readTimeout) {
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(connectTimeout)
                .version(HttpClient.Version.HTTP_1_1)
                .build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(client);
        factory.setReadTimeout(readTimeout);
        return factory;
    }
}
