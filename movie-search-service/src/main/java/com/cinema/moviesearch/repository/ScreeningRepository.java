package com.cinema.moviesearch.repository;

import com.cinema.moviesearch.model.Screening;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/**
 * Explicit query per filter combination instead of "(:p IS NULL OR ...)" predicates: each one gets a
 * clean plan that uses the matching index.
 */
public interface ScreeningRepository extends JpaRepository<Screening, UUID> {

    String SELECT = """
            SELECT s FROM Screening s
            JOIN FETCH s.movie JOIN FETCH s.hall h JOIN FETCH h.cinema c
            WHERE s.startsAt >= :from AND s.startsAt < :to
            """;

    @Query(SELECT + " ORDER BY s.startsAt")
    List<Screening> findBetween(@Param("from") Instant from, @Param("to") Instant to);

    @Query(SELECT + " AND s.movie.id = :movieId ORDER BY s.startsAt")
    List<Screening> findBetweenForMovie(@Param("from") Instant from, @Param("to") Instant to,
                                        @Param("movieId") UUID movieId);

    @Query(SELECT + " AND c.id = :cinemaId ORDER BY s.startsAt")
    List<Screening> findBetweenForCinema(@Param("from") Instant from, @Param("to") Instant to,
                                         @Param("cinemaId") UUID cinemaId);

    @Query(SELECT + " AND s.movie.id = :movieId AND c.id = :cinemaId ORDER BY s.startsAt")
    List<Screening> findBetweenForMovieAndCinema(@Param("from") Instant from, @Param("to") Instant to,
                                                 @Param("movieId") UUID movieId, @Param("cinemaId") UUID cinemaId);

    @Query("""
            SELECT s FROM Screening s JOIN FETCH s.movie JOIN FETCH s.hall h JOIN FETCH h.cinema
            WHERE s.id = :id
            """)
    Optional<Screening> findDetailedById(@Param("id") UUID id);
}
