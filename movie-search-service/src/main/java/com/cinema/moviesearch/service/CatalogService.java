package com.cinema.moviesearch.service;

import com.cinema.moviesearch.config.CacheProperties;
import com.cinema.moviesearch.dto.CatalogDtos.CinemaDto;
import com.cinema.moviesearch.dto.CatalogDtos.MovieDto;
import com.cinema.moviesearch.dto.CatalogDtos.PageDto;
import com.cinema.moviesearch.dto.CatalogDtos.ScreeningDto;
import com.cinema.moviesearch.exception.NotFoundException;
import com.cinema.moviesearch.model.Movie;
import com.cinema.moviesearch.model.Screening;
import com.cinema.moviesearch.repository.CinemaRepository;
import com.cinema.moviesearch.repository.MovieRepository;
import com.cinema.moviesearch.repository.ScreeningRepository;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Read side of the catalog: every query is cache-aside with an explicit TTL.
 * Deliberately <b>not</b> {@code @Transactional}: a transaction would hold a pooled DB connection
 * during Redis round trips and stampede-lock waits. Each repository call runs in its own short transaction.
 */
@Service
public class CatalogService {

    static final String SEARCH_NAMESPACE = "movies:search";

    private final MovieRepository movies;
    private final CinemaRepository cinemas;
    private final ScreeningRepository screenings;
    private final CacheAside cache;
    private final CacheProperties ttl;
    private final Clock clock;
    private final TransactionTemplate tx;

    public CatalogService(MovieRepository movies, CinemaRepository cinemas, ScreeningRepository screenings,
                          CacheAside cache, CacheProperties ttl, Clock clock, TransactionTemplate tx) {
        this.tx = tx;
        this.movies = movies;
        this.cinemas = cinemas;
        this.screenings = screenings;
        this.cache = cache;
        this.ttl = ttl;
        this.clock = clock;
    }

    public PageDto<MovieDto> searchMovies(String name, int page, int size) {
        String normalized = name == null ? "" : name.trim().toLowerCase(Locale.ROOT);
        long generation = cache.generation(SEARCH_NAMESPACE);
        String key = SEARCH_NAMESPACE + ":v" + generation + ":" + normalized + ":" + page + ":" + size;
        return cache.get(key, ttl.searchTtl(), cache.parametric(PageDto.class, MovieDto.class), () -> {
            String pattern = "%" + escapeLike(normalized) + "%";
            List<MovieDto> items = movies.searchByTitle(pattern, size, page * size).stream().map(MovieDto::from).toList();
            return new PageDto<>(items, page, size, movies.countByTitle(pattern));
        });
    }

    public MovieDto getMovie(UUID id) {
        return cache.get(movieKey(id), ttl.movieTtl(), cache.type(MovieDto.class),
                () -> movies.findById(id).map(MovieDto::from).orElseThrow(() -> new NotFoundException("Movie", id)));
    }

    public List<CinemaDto> listCinemas(String city) {
        String key = "cinemas:" + (city == null ? "*" : city.toLowerCase(Locale.ROOT));
        return cache.get(key, ttl.cinemaTtl(), cache.listOf(CinemaDto.class), () ->
                (city == null ? cinemas.findAllByOrderByNameAsc() : cinemas.findByCityIgnoreCaseOrderByNameAsc(city))
                        .stream().map(CinemaDto::from).toList());
    }

    public List<ScreeningDto> listScreenings(UUID movieId, UUID cinemaId, LocalDate date) {
        LocalDate day = date != null ? date : LocalDate.now(clock);
        String key = "screenings:" + day + ":" + movieId + ":" + cinemaId;
        return cache.get(key, ttl.screeningTtl(), cache.listOf(ScreeningDto.class), () -> {
            var from = day.atStartOfDay().toInstant(ZoneOffset.UTC);
            var to = day.plusDays(1).atStartOfDay().toInstant(ZoneOffset.UTC);
            List<Screening> result;
            if (movieId != null && cinemaId != null) {
                result = screenings.findBetweenForMovieAndCinema(from, to, movieId, cinemaId);
            } else if (movieId != null) {
                result = screenings.findBetweenForMovie(from, to, movieId);
            } else if (cinemaId != null) {
                result = screenings.findBetweenForCinema(from, to, cinemaId);
            } else {
                result = screenings.findBetween(from, to);
            }
            return result.stream().map(ScreeningDto::from).toList();
        });
    }

    public ScreeningDto getScreening(UUID id) {
        return cache.get("screening:" + id, ttl.screeningTtl(), cache.type(ScreeningDto.class),
                () -> screenings.findDetailedById(id).map(ScreeningDto::from)
                        .orElseThrow(() -> new NotFoundException("Screening", id)));
    }

    /**
     * Admin update: commit to the DB first (source of truth), then invalidate the cache <em>after</em> the
     * transaction. No Redis I/O happens while a DB connection is held. If eviction fails, TTL bounds staleness.
     */
    public MovieDto updateMovie(UUID id, String title, String description) {
        MovieDto dto = tx.execute(status -> {
            Movie movie = movies.findById(id).orElseThrow(() -> new NotFoundException("Movie", id));
            movie.update(title, description, clock.instant());
            return MovieDto.from(movie);
        });
        cache.evict(movieKey(id));
        cache.bumpGeneration(SEARCH_NAMESPACE);
        return dto;
    }

    static String movieKey(UUID id) {
        return "movie:" + id;
    }

    /** Escapes LIKE wildcards so user input is matched literally. */
    static String escapeLike(String input) {
        return input.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }
}
