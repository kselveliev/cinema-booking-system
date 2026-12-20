-- Catalog owned by movie-search-service. Read-heavy, rarely written.

CREATE TABLE movie (
    id               UUID PRIMARY KEY,
    title            VARCHAR(200) NOT NULL,
    genre            VARCHAR(50)  NOT NULL,
    duration_minutes INT          NOT NULL CHECK (duration_minutes > 0),
    age_rating       VARCHAR(10)  NOT NULL,
    description      TEXT         NOT NULL,
    created_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at       TIMESTAMPTZ  NOT NULL DEFAULT now()
);
-- Trigram index makes ILIKE '%term%' searches index-assisted instead of sequential scans.
CREATE INDEX ix_movie_title_trgm ON movie USING gin (lower(title) gin_trgm_ops);

CREATE TABLE cinema (
    id         UUID PRIMARY KEY,
    name       VARCHAR(200) NOT NULL UNIQUE,
    city       VARCHAR(100) NOT NULL,
    address    VARCHAR(300) NOT NULL,
    created_at TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ  NOT NULL DEFAULT now()
);
CREATE INDEX ix_cinema_city ON cinema (city);

CREATE TABLE hall (
    id            UUID PRIMARY KEY,
    cinema_id     UUID        NOT NULL REFERENCES cinema (id),
    name          VARCHAR(50) NOT NULL,
    seat_rows     INT         NOT NULL CHECK (seat_rows > 0),
    seats_per_row INT         NOT NULL CHECK (seats_per_row > 0),
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uq_hall_cinema_name UNIQUE (cinema_id, name)
);

CREATE TABLE seat (
    id          UUID PRIMARY KEY,
    hall_id     UUID       NOT NULL REFERENCES hall (id),
    row_label   VARCHAR(2) NOT NULL,
    seat_number INT        NOT NULL CHECK (seat_number > 0),
    seat_type   VARCHAR(16) NOT NULL DEFAULT 'STANDARD' CHECK (seat_type IN ('STANDARD', 'PREMIUM')),
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uq_seat_position UNIQUE (hall_id, row_label, seat_number)
);

CREATE TABLE screening (
    id          UUID PRIMARY KEY,
    movie_id    UUID        NOT NULL REFERENCES movie (id),
    hall_id     UUID        NOT NULL REFERENCES hall (id),
    starts_at   TIMESTAMPTZ NOT NULL,
    ends_at     TIMESTAMPTZ NOT NULL,
    price_minor BIGINT      NOT NULL CHECK (price_minor >= 0),
    currency    VARCHAR(3)     NOT NULL,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT ck_screening_time CHECK (ends_at > starts_at),
    CONSTRAINT uq_screening_hall_start UNIQUE (hall_id, starts_at)
);
CREATE INDEX ix_screening_movie_start ON screening (movie_id, starts_at);
CREATE INDEX ix_screening_start ON screening (starts_at);
