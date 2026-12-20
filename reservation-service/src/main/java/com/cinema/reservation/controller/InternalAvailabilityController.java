package com.cinema.reservation.controller;

import com.cinema.reservation.repository.SeatInventoryRepository.SeatRow;
import com.cinema.reservation.repository.SeatInventoryRepository;
import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/** Service-to-service endpoint used by movie-search-service. Requires X-Internal-Token. */
@RestController
public class InternalAvailabilityController {

    public record AvailabilityResponse(UUID screeningId, List<SeatRow> seats) {
    }

    private final SeatInventoryRepository seats;

    public InternalAvailabilityController(SeatInventoryRepository seats) {
        this.seats = seats;
    }

    @GetMapping("/internal/screenings/{screeningId}/seats")
    public AvailabilityResponse availability(@PathVariable UUID screeningId) {
        return new AvailabilityResponse(screeningId, seats.availability(screeningId));
    }
}
