package com.cinema.reservation.web;

import com.cinema.reservation.booking.BookingModels.CreateReservationRequest;
import com.cinema.reservation.booking.BookingModels.CreateResult;
import com.cinema.reservation.booking.BookingModels.ReservationView;
import com.cinema.reservation.booking.BookingService;
import com.cinema.reservation.booking.ReservationRepository;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Pattern;
import java.net.URI;
import java.util.List;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/reservations")
@Validated
@Tag(name = "Reservations")
@SecurityRequirement(name = "bearer")
public class ReservationController {

    private final BookingService booking;

    public ReservationController(BookingService booking) {
        this.booking = booking;
    }

    @PostMapping
    @Operation(summary = "Hold seats and start asynchronous payment",
            description = "Returns 202 once seats are held. Poll GET /reservations/{id} for the payment outcome.")
    @ApiResponse(responseCode = "202", description = "Seats held; payment in progress")
    @ApiResponse(responseCode = "409", description = "A seat is unavailable or contended")
    @ApiResponse(responseCode = "422", description = "Invalid seats/screening, or Idempotency-Key reused with a different body")
    @ApiResponse(responseCode = "503", description = "Payments temporarily unavailable (circuit open)")
    public ResponseEntity<ReservationView> create(
            @AuthenticationPrincipal Jwt jwt,
            @Parameter(description = "Client-generated unique key; retries with the same key return the same reservation")
            @RequestHeader("Idempotency-Key") @Pattern(regexp = "^[A-Za-z0-9_-]{8,128}$") String idempotencyKey,
            @Valid @RequestBody CreateReservationRequest request) {
        booking.ensurePaymentsAvailable();
        CreateResult result = booking.create(userId(jwt), idempotencyKey, request);
        ReservationView view = result.reservation();
        return ResponseEntity.accepted()
                .location(URI.create("/api/v1/reservations/" + view.id()))
                .header("Idempotent-Replayed", String.valueOf(result.replayed()))
                .body(view);
    }

    @GetMapping("/{reservationId}")
    @Operation(summary = "Get reservation status (owner only)")
    public ReservationView get(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID reservationId) {
        return booking.get(userId(jwt), reservationId);
    }

    @GetMapping
    @Operation(summary = "List my recent reservations")
    public List<ReservationView> mine(@AuthenticationPrincipal Jwt jwt) {
        return booking.listMine(userId(jwt));
    }

    @GetMapping("/{reservationId}/transitions")
    @Operation(summary = "State transition history (audit trail of the saga)")
    public List<ReservationRepository.Transition> transitions(@AuthenticationPrincipal Jwt jwt,
                                                              @PathVariable UUID reservationId) {
        return booking.history(userId(jwt), reservationId);
    }

    @PostMapping("/{reservationId}/cancel")
    @Operation(summary = "Cancel a reservation (refunds completed bookings asynchronously)")
    public ResponseEntity<ReservationView> cancel(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID reservationId) {
        return ResponseEntity.accepted().body(booking.cancel(userId(jwt), reservationId));
    }

    static UUID userId(Jwt jwt) {
        return UUID.fromString(jwt.getSubject());
    }
}
