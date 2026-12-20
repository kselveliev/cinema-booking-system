package com.cinema.moviesearch.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "movie")
public class Movie {
    @Id
    private UUID id;
    private String title;
    private String genre;
    @Column(name = "duration_minutes")
    private int durationMinutes;
    @Column(name = "age_rating")
    private String ageRating;
    private String description;
    @Column(name = "updated_at")
    private Instant updatedAt;

    protected Movie() {
    }

    public UUID getId() {
        return id;
    }

    public String getTitle() {
        return title;
    }

    public String getGenre() {
        return genre;
    }

    public int getDurationMinutes() {
        return durationMinutes;
    }

    public String getAgeRating() {
        return ageRating;
    }

    public String getDescription() {
        return description;
    }

    public void update(String newTitle, String newDescription, Instant now) {
        this.title = newTitle;
        this.description = newDescription;
        this.updatedAt = now;
    }
}
