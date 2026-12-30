-- Run in flashbook_bench after the HTTP benchmark, outside any timed wave.
\set ON_ERROR_STOP on
BEGIN;
DO $$
BEGIN
    IF current_database() <> 'flashbook_bench' THEN
        RAISE EXCEPTION 'Use the dedicated flashbook_bench database';
    END IF;
END $$;

INSERT INTO users(id,email,password_hash,role) OVERRIDING SYSTEM VALUE VALUES
    (-1,'plan-admin@example.invalid','disabled','ADMIN'),
    (-2,'plan-customer@example.invalid','disabled','CUSTOMER');
INSERT INTO venues(id,name,address,city,country,timezone) OVERRIDING SYSTEM VALUE VALUES
    (-1,'Plan','Demo','Delhi','IN','Asia/Kolkata');
INSERT INTO halls(id,venue_id,name) OVERRIDING SYSTEM VALUE VALUES(-1,-1,'Main');
INSERT INTO seats(id,hall_id,row_label,seat_number) OVERRIDING SYSTEM VALUE
    SELECT -n,-1,'A',n FROM generate_series(1,10000) n;
INSERT INTO events(id,hall_id,created_by,name,sales_open_at,sales_close_at,starts_at,ends_at,status)
    OVERRIDING SYSTEM VALUE VALUES
    (-1,-1,-1,'Plan',now()-interval '1 hour',now()+interval '1 day',now()+interval '1 day',now()+interval '2 days','PUBLISHED');
INSERT INTO pricing_categories(id,event_id,name,price_paise) OVERRIDING SYSTEM VALUE VALUES(-1,-1,'Gold',50000);
INSERT INTO event_seats(event_id,seat_id,hall_id,category_id)
    SELECT -1,-n,-1,-1 FROM generate_series(1,10000) n;
INSERT INTO bookings(id,customer_id,event_id,total_paise,expires_at) OVERRIDING SYSTEM VALUE
    SELECT -n,-2,-1,50000,now()+interval '5 minutes' FROM generate_series(1,5000) n;
INSERT INTO booking_seats(booking_id,event_id,seat_id,price_paise)
    SELECT -n,-1,-n,50000 FROM generate_series(1,5000) n;

ANALYZE event_seats, pricing_categories, bookings, booking_seats;

-- Single-seat probes from SeatClaims. No concurrent traffic in this exercise.
EXPLAIN (ANALYZE, BUFFERS)
SELECT es.seat_id,p.price_paise,es.version,es.is_blocked AS blocked
FROM event_seats es JOIN pricing_categories p ON p.id=es.category_id
WHERE es.event_id=-1 AND es.seat_id=-1234 ORDER BY es.seat_id FOR UPDATE OF es;

EXPLAIN (ANALYZE, BUFFERS)
SELECT b.id FROM bookings b JOIN booking_seats bs ON b.id=bs.booking_id
WHERE bs.event_id=-1 AND bs.seat_id=-1234 AND bs.released_at IS NULL
ORDER BY b.id FOR UPDATE OF b;

ROLLBACK;
