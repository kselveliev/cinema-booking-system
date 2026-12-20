package com.cinema.moviesearch.client;

import com.cinema.moviesearch.dto.ScreeningSeatsDto.SeatDto;
import com.cinema.moviesearch.dto.ScreeningSeatsDto;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryRegistry;
import java.time.Clock;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/**
 * Calls the reservation service (the authority for seat state). The GET is idempotent, so a short bounded
 * retry is safe. A circuit breaker stops us from hammering a struggling reservation service.
 * Order: Retry(CircuitBreaker(call)); see docs/RESILIENCE_PATTERNS.md.
 */
@Component
public class ReservationAvailabilityClient {

    record InternalSeat(UUID seatId, String label, String status, long priceMinor, String currency) {
    }

    record InternalAvailability(UUID screeningId, List<InternalSeat> seats) {
    }

    private final RestClient reservationRestClient;
    private final CircuitBreaker breaker;
    private final Retry retry;
    private final Clock clock;

    public ReservationAvailabilityClient(RestClient reservationRestClient, CircuitBreakerRegistry breakers,
                                         RetryRegistry retries, Clock clock) {
        this.reservationRestClient = reservationRestClient;
        this.breaker = breakers.circuitBreaker("reservationService");
        this.retry = retries.retry("reservationService");
        this.clock = clock;
    }

    public ScreeningSeatsDto fetch(UUID screeningId) {
        Supplier<InternalAvailability> call = () -> reservationRestClient.get()
                .uri("/internal/screenings/{id}/seats", screeningId)
                .retrieve()
                .body(InternalAvailability.class);
        InternalAvailability result = Retry.decorateSupplier(retry, CircuitBreaker.decorateSupplier(breaker, call)).get();
        if (result == null) {
            throw new IllegalStateException("Empty availability response");
        }
        List<SeatDto> seats = result.seats().stream()
                .map(s -> new SeatDto(s.seatId(), s.label(), "FREE".equals(s.status()), s.priceMinor(), s.currency()))
                .toList();
        int available = (int) seats.stream().filter(SeatDto::available).count();
        return new ScreeningSeatsDto(screeningId, clock.instant(), false, available, seats);
    }
}
