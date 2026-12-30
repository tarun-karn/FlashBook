package com.flashbook.booking;

import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

final class BenchmarkInventory implements AutoCloseable {
    private final JdbcTemplate db;
    private final String run = UUID.randomUUID().toString();
    private long hall;
    long event;
    List<Long> seats;
    List<Long> customers;

    BenchmarkInventory(JdbcTemplate db) {
        this.db = db;
        assertThat(db.queryForObject("SELECT current_database()", String.class)).isEqualTo("flashbook_bench");
    }

    void create(int clients) {
        customers = db.queryForList("""
                INSERT INTO users(email,password_hash,role)
                SELECT ? || n || '@example.invalid','disabled','CUSTOMER'
                FROM generate_series(1,?) n RETURNING id
                """, Long.class, run, clients);
        hall = db.queryForObject("""
                INSERT INTO halls(venue_id,name) SELECT id,? FROM venues
                WHERE name='FlashBook Demo' LIMIT 1 RETURNING id
                """, Long.class, run);
        event = db.queryForObject("""
                INSERT INTO events(hall_id,created_by,name,sales_open_at,sales_close_at,starts_at,ends_at,status)
                SELECT ?,id,?,now()-interval '1 hour',now()+interval '1 hour',
                       now()+interval '2 hours',now()+interval '3 hours','PUBLISHED'
                FROM users WHERE email='admin@flashbook.invalid' RETURNING id
                """, Long.class, hall, run);
        seats = db.queryForList("""
                INSERT INTO seats(hall_id,row_label,seat_number)
                SELECT ?,'A',n FROM generate_series(1,?) n ORDER BY n RETURNING id
                """, Long.class, hall, clients);
        db.update("""
                WITH price AS (INSERT INTO pricing_categories(event_id,name,price_paise)
                    VALUES (?,'Gold',50000) RETURNING id)
                INSERT INTO event_seats(event_id,seat_id,hall_id,category_id)
                SELECT ?,s.id,s.hall_id,p.id FROM seats s CROSS JOIN price p WHERE s.hall_id=?
                """, event, event, hall);
    }

    record Claim(long booking, long customer, long seat) {}

    void verify(List<Claim> winners) {
        assertThat(db.queryForObject("SELECT count(*) FROM bookings WHERE event_id=?", Long.class, event))
                .isEqualTo((long) winners.size());
        var actual = db.query("""
                SELECT b.id,b.customer_id,bs.seat_id FROM bookings b JOIN booking_seats bs ON b.id=bs.booking_id
                WHERE b.event_id=? AND b.status='HELD' AND bs.released_at IS NULL
                """, (rs, i) -> new Claim(rs.getLong(1), rs.getLong(2), rs.getLong(3)), event);
        assertThat(actual).containsExactlyInAnyOrderElementsOf(winners);
        assertThat(actual).extracting(Claim::seat).doesNotHaveDuplicates();
    }

    void reset() {
        db.update("DELETE FROM booking_seats WHERE event_id=?", event);
        db.update("DELETE FROM bookings WHERE event_id=?", event);
        db.update("UPDATE event_seats SET version=0 WHERE event_id=? AND version<>0", event);
        db.update("DELETE FROM idempotency_keys WHERE user_id IN (SELECT id FROM users WHERE email LIKE ?)",
                run + "%@example.invalid");
    }

    @Override
    public void close() {
        reset();
        db.update("DELETE FROM event_seats WHERE event_id=?", event);
        db.update("DELETE FROM pricing_categories WHERE event_id=?", event);
        db.update("DELETE FROM events WHERE id=?", event);
        db.update("DELETE FROM seats WHERE hall_id=?", hall);
        db.update("DELETE FROM halls WHERE id=?", hall);
        db.update("DELETE FROM users WHERE email LIKE ?", run + "%@example.invalid");
    }
}
