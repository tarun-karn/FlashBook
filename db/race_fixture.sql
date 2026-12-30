-- One-time setup on a disposable copy after V1 and checks.sql.
-- Only for the two-session exercise in DATABASE_DESIGN.md.
BEGIN;
INSERT INTO users(id,email,password_hash,role) OVERRIDING SYSTEM VALUE VALUES
    (-1,'admin@example.invalid','disabled','ADMIN'),
    (-2,'first@example.invalid','disabled','CUSTOMER'),
    (-3,'second@example.invalid','disabled','CUSTOMER');
INSERT INTO venues(id,name,address,city,country,timezone) OVERRIDING SYSTEM VALUE VALUES
    (-1,'Demo','Demo','Delhi','IN','Asia/Kolkata');
INSERT INTO halls(id,venue_id,name) OVERRIDING SYSTEM VALUE VALUES(-1,-1,'Main');
INSERT INTO seats(id,hall_id,row_label,seat_number) OVERRIDING SYSTEM VALUE VALUES
    (-1,-1,'A',1),(-2,-1,'A',2),(-3,-1,'A',3);
INSERT INTO events(id,hall_id,created_by,name,sales_open_at,sales_close_at,starts_at,ends_at,status)
    OVERRIDING SYSTEM VALUE VALUES
    (-1,-1,-1,'Demo',now()-interval '1 hour',now()+interval '1 day',now()+interval '1 day',now()+interval '2 days','PUBLISHED');
INSERT INTO pricing_categories(id,event_id,name,price_paise) OVERRIDING SYSTEM VALUE VALUES(-1,-1,'Gold',50000);
INSERT INTO event_seats(event_id,seat_id,hall_id,category_id) VALUES(-1,-1,-1,-1),(-1,-2,-1,-1),(-1,-3,-1,-1);
COMMIT;
