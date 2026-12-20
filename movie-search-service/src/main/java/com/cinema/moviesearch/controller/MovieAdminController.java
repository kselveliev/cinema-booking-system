package com.cinema.moviesearch.controller;

import com.cinema.moviesearch.dto.CatalogDtos.MovieDto;
import com.cinema.moviesearch.service.CatalogService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.UUID;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Demonstrates cache invalidation on write. Requires ROLE_ADMIN (see SecurityConfig). */
@RestController
@RequestMapping("/api/v1/admin/movies")
@Tag(name = "Catalog admin")
@SecurityRequirement(name = "bearer")
public class MovieAdminController {

    private final CatalogService catalog;

    public MovieAdminController(CatalogService catalog) {
        this.catalog = catalog;
    }

    public record UpdateMovieRequest(@NotBlank @Size(max = 200) String title,
                                     @NotBlank @Size(max = 2000) String description) {
    }

    @PutMapping("/{movieId}")
    @Operation(summary = "Update a movie and invalidate its cache entries")
    public MovieDto update(@PathVariable UUID movieId, @Valid @RequestBody UpdateMovieRequest request) {
        return catalog.updateMovie(movieId, request.title(), request.description());
    }
}
