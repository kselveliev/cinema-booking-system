package com.cinema.moviesearch.controller;

import com.cinema.moviesearch.dto.CatalogDtos.CinemaDto;
import com.cinema.moviesearch.dto.CatalogDtos.MovieDto;
import com.cinema.moviesearch.dto.CatalogDtos.PageDto;
import com.cinema.moviesearch.dto.CatalogDtos.ScreeningDto;
import com.cinema.moviesearch.dto.ScreeningSeatsDto;
import com.cinema.moviesearch.service.AvailabilityService;
import com.cinema.moviesearch.service.CatalogService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
@Validated
@Tag(name = "Catalog", description = "Movie, cinema and screening discovery (cached, eventually consistent)")
public class CatalogController {

    private final CatalogService catalog;
    private final AvailabilityService availability;

    public CatalogController(CatalogService catalog, AvailabilityService availability) {
        this.catalog = catalog;
        this.availability = availability;
    }

    @GetMapping("/movies")
    @Operation(summary = "Search movies by (partial) title")
    public PageDto<MovieDto> searchMovies(@RequestParam(defaultValue = "") @Size(max = 100) String name,
                                          @RequestParam(defaultValue = "0") @Min(0) @Max(1000) int page,
                                          @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        return catalog.searchMovies(name, page, size);
    }

    @GetMapping("/movies/{movieId}")
    @Operation(summary = "Get a movie by id")
    public MovieDto getMovie(@PathVariable UUID movieId) {
        return catalog.getMovie(movieId);
    }

    @GetMapping("/cinemas")
    @Operation(summary = "List cinemas, optionally filtered by city")
    public List<CinemaDto> listCinemas(@RequestParam(required = false) @Size(max = 100) String city) {
        return catalog.listCinemas(city);
    }

    @GetMapping("/screenings")
    @Operation(summary = "List screenings for a day (UTC), optionally filtered by movie and/or cinema")
    public List<ScreeningDto> listScreenings(@RequestParam(required = false) UUID movieId,
                                             @RequestParam(required = false) UUID cinemaId,
                                             @RequestParam(required = false)
                                             @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        return catalog.listScreenings(movieId, cinemaId, date);
    }

    @GetMapping("/screenings/{screeningId}")
    @Operation(summary = "Get a screening")
    public ScreeningDto getScreening(@PathVariable UUID screeningId) {
        return catalog.getScreening(screeningId);
    }

    @GetMapping("/screenings/{screeningId}/seats")
    @Operation(summary = "Seat availability (cached for ~2s; authoritative check happens at reservation time)")
    public ScreeningSeatsDto seats(@PathVariable UUID screeningId) {
        catalog.getScreening(screeningId); // 404 for unknown screenings before calling downstream
        return availability.seatsFor(screeningId);
    }
}
