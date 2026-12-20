-- Must stay in sync with movie-search-service V2__seed_catalog.sql (same deterministic md5 IDs).

-- Demo users: user1..user1000@example.com (ids md5('user-N')), plus one admin.
INSERT INTO app_user (id, email, display_name)
SELECT md5('user-' || u)::uuid, 'user' || u || '@example.com', 'Demo User ' || u
FROM generate_series(1, 1000) u;
INSERT INTO app_user (id, email, display_name)
VALUES (md5('admin-1')::uuid, 'admin@example.com', 'Demo Admin');

INSERT INTO screening (id, movie_title, cinema_name, hall_name, starts_at)
SELECT md5('screening-' || hn || '-' || d || '-' || s)::uuid,
       m.title,
       c.name,
       'Hall ' || (((hn - 1) % 2) + 1),
       (current_date + d)::timestamp AT TIME ZONE 'UTC' + interval '14 hours' + s * interval '210 minutes'
FROM generate_series(1, 10) hn
CROSS JOIN generate_series(0, 13) d
CROSS JOIN generate_series(0, 2) s
JOIN (VALUES
    (1, 'The Last Horizon'), (2, 'Midnight in Lisbon'), (3, 'Iron Valley'), (4, 'The Quiet Algorithm'),
    (5, 'Paper Moons'), (6, 'Saltwater Kings'), (7, 'Echoes of Tomorrow'), (8, 'The Baker Street Heist'),
    (9, 'Northern Lights'), (10, 'Shadow Protocol')) AS m(n, title) ON m.n = ((hn + d + s) % 10) + 1
JOIN (VALUES
    (1, 'Grand Cinema Central'), (2, 'Riverside Screens'), (3, 'Seaside Picturehouse'),
    (4, 'Old Town Cinematheque'), (5, 'Mountain View Cinema')) AS c(n, name) ON c.n = ((hn - 1) / 2) + 1;

-- Inventory: every seat of the hall for every screening. Premium rows (I, J) cost +3.00.
INSERT INTO screening_seat (screening_id, seat_id, seat_label, price_minor, currency)
SELECT md5('screening-' || hn || '-' || d || '-' || s)::uuid,
       md5('seat-' || hn || '-' || chr(64 + r) || '-' || n)::uuid,
       chr(64 + r) || n,
       1200 + s * 200 + CASE WHEN r >= 9 THEN 300 ELSE 0 END,
       'EUR'
FROM generate_series(1, 10) hn, generate_series(0, 13) d, generate_series(0, 2) s,
     generate_series(1, 10) r, generate_series(1, 10) n;
