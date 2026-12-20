package com.cinema.moviesearch.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import java.util.UUID;

@Entity
@Table(name = "hall")
public class Hall {
    @Id
    private UUID id;
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "cinema_id")
    private Cinema cinema;
    private String name;
    @Column(name = "seat_rows")
    private int seatRows;
    @Column(name = "seats_per_row")
    private int seatsPerRow;

    protected Hall() {
    }

    public UUID getId() {
        return id;
    }

    public Cinema getCinema() {
        return cinema;
    }

    public String getName() {
        return name;
    }

    public int getSeatRows() {
        return seatRows;
    }

    public int getSeatsPerRow() {
        return seatsPerRow;
    }
}
