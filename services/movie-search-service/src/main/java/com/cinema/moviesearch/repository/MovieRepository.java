package com.cinema.moviesearch.repository;

import com.cinema.moviesearch.model.Movie;
import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface MovieRepository extends JpaRepository<Movie, UUID> {

    /** Parameterized, index-assisted (pg_trgm GIN on lower(title)) substring search. */
    @Query(value = """
            SELECT * FROM movie
            WHERE lower(title) LIKE :pattern ESCAPE '\\'
            ORDER BY title
            LIMIT :limit OFFSET :offset
            """, nativeQuery = true)
    List<Movie> searchByTitle(@Param("pattern") String pattern, @Param("limit") int limit, @Param("offset") int offset);

    @Query(value = "SELECT count(*) FROM movie WHERE lower(title) LIKE :pattern ESCAPE '\\'", nativeQuery = true)
    long countByTitle(@Param("pattern") String pattern);
}
