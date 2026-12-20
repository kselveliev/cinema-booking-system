package com.cinema.moviesearch.dto;

import com.cinema.moviesearch.model.Cinema;
import com.cinema.moviesearch.model.Movie;
import com.cinema.moviesearch.model.Screening;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** API response shapes. Records serialize cleanly to and from the Redis cache. */
public final class CatalogDtos {
    private CatalogDtos() {
    }

    public record MovieDto(UUID id, String title, String genre, int durationMinutes, String ageRating, String description) {
        public static MovieDto from(Movie m) {
            return new MovieDto(m.getId(), m.getTitle(), m.getGenre(), m.getDurationMinutes(), m.getAgeRating(),
                    m.getDescription());
        }
    }

    public record CinemaDto(UUID id, String name, String city, String address) {
        public static CinemaDto from(Cinema c) {
            return new CinemaDto(c.getId(), c.getName(), c.getCity(), c.getAddress());
        }
    }

    public record ScreeningDto(UUID id, UUID movieId, String movieTitle, UUID cinemaId, String cinemaName,
                               String hallName, Instant startsAt, Instant endsAt, long priceMinor, String currency) {
        public static ScreeningDto from(Screening s) {
            return new ScreeningDto(s.getId(), s.getMovie().getId(), s.getMovie().getTitle(),
                    s.getHall().getCinema().getId(), s.getHall().getCinema().getName(), s.getHall().getName(),
                    s.getStartsAt(), s.getEndsAt(), s.getPriceMinor(), s.getCurrency());
        }
    }

    public record PageDto<T>(List<T> items, int page, int size, long totalItems) {
    }
}
