-- Deterministic demo data. IDs are md5-derived so reservation_db inventory uses identical IDs
-- (see reservation-service V2__seed_inventory.sql, which must stay in sync with this file).
-- 5 cinemas x 2 halls x (10 rows x 10 seats) ; 10 movies ; 3 screenings/hall/day for 14 days.

INSERT INTO movie (id, title, genre, duration_minutes, age_rating, description)
SELECT md5('movie-' || m)::uuid, t.title, t.genre, t.duration, t.rating, t.description
FROM (VALUES
    (1,  'The Last Horizon',      'Sci-Fi',    142, 'PG-13', 'A deep-space crew races to deliver a message before a star collapses.'),
    (2,  'Midnight in Lisbon',    'Romance',   118, 'PG',    'Two strangers share one night of tram rides and secrets.'),
    (3,  'Iron Valley',           'Action',    131, 'R',     'A retired engineer defends her town from a mining syndicate.'),
    (4,  'The Quiet Algorithm',   'Thriller',  124, 'PG-13', 'An AI auditor discovers her model is hiding a crime.'),
    (5,  'Paper Moons',           'Animation',  96, 'G',     'An origami fox sets out to find the moon it was folded from.'),
    (6,  'Saltwater Kings',       'Drama',     137, 'R',     'Three generations of fishermen fight to keep the family boat.'),
    (7,  'Echoes of Tomorrow',    'Sci-Fi',    128, 'PG-13', 'A physicist receives voicemails from her future self.'),
    (8,  'The Baker Street Heist','Comedy',    104, 'PG',    'A pastry chef and a retired detective plan the sweetest robbery.'),
    (9,  'Northern Lights',       'Documentary',89, 'G',     'A year with the scientists who chase the aurora borealis.'),
    (10, 'Shadow Protocol',       'Action',    139, 'PG-13', 'A cryptographer must break the cipher she designed.')
) AS t(m, title, genre, duration, rating, description);

INSERT INTO cinema (id, name, city, address)
SELECT md5('cinema-' || c)::uuid, t.name, t.city, t.address
FROM (VALUES
    (1, 'Grand Cinema Central',  'Sofia',    '1 Vitosha Blvd'),
    (2, 'Riverside Screens',     'Plovdiv',  '22 Maritsa Embankment'),
    (3, 'Seaside Picturehouse',  'Varna',    '5 Primorski Park'),
    (4, 'Old Town Cinematheque', 'Sofia',    '17 Rakovski St'),
    (5, 'Mountain View Cinema',  'Bansko',   '3 Pirin St')
) AS t(c, name, city, address);

-- hall_no 1..10: hall_no = (cinema - 1) * 2 + h
INSERT INTO hall (id, cinema_id, name, seat_rows, seats_per_row)
SELECT md5('hall-' || ((c - 1) * 2 + h))::uuid, md5('cinema-' || c)::uuid, 'Hall ' || h, 10, 10
FROM generate_series(1, 5) c, generate_series(1, 2) h;

-- rows A..J, seats 1..10; rows I and J are PREMIUM
INSERT INTO seat (id, hall_id, row_label, seat_number, seat_type)
SELECT md5('seat-' || hn || '-' || chr(64 + r) || '-' || n)::uuid,
       md5('hall-' || hn)::uuid,
       chr(64 + r),
       n,
       CASE WHEN r >= 9 THEN 'PREMIUM' ELSE 'STANDARD' END
FROM generate_series(1, 10) hn, generate_series(1, 10) r, generate_series(1, 10) n;

-- Screenings at 14:00, 17:30 and 21:00 UTC, days 0..13 from the migration date.
INSERT INTO screening (id, movie_id, hall_id, starts_at, ends_at, price_minor, currency)
SELECT md5('screening-' || hn || '-' || d || '-' || s)::uuid,
       md5('movie-' || (((hn + d + s) % 10) + 1))::uuid,
       md5('hall-' || hn)::uuid,
       (current_date + d)::timestamp AT TIME ZONE 'UTC' + interval '14 hours' + s * interval '210 minutes',
       (current_date + d)::timestamp AT TIME ZONE 'UTC' + interval '14 hours' + s * interval '210 minutes' + interval '3 hours',
       1200 + s * 200,
       'EUR'
FROM generate_series(1, 10) hn, generate_series(0, 13) d, generate_series(0, 2) s;
