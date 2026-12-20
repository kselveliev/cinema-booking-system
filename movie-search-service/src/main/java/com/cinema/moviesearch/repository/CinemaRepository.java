package com.cinema.moviesearch.repository;

import com.cinema.moviesearch.model.Cinema;
import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface CinemaRepository extends JpaRepository<Cinema, UUID> {
    List<Cinema> findAllByOrderByNameAsc();

    List<Cinema> findByCityIgnoreCaseOrderByNameAsc(String city);
}
