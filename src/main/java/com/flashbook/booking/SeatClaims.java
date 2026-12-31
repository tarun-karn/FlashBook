package com.flashbook.booking;

import com.flashbook.shared.ApiException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
class SeatClaims {
    enum Strategy { PESSIMISTIC, OPTIMISTIC }
    record Price(long seatId, long pricePaise, long version, boolean blocked) {}

    private final JdbcClient db;
    private final Strategy strategy;

    SeatClaims(JdbcClient db, @Value("${flashbook.booking.strategy:PESSIMISTIC}") Strategy strategy) {
        this.db = db;
        this.strategy = strategy;
    }

    List<Price> acquire(long event, long hall, List<Long> ids) {
        // Lock physical condition first, in the same order as every other hold.
        var conditions = db.sql("""
                SELECT status FROM seats WHERE hall_id=:hall AND id IN (:ids)
                ORDER BY id FOR SHARE
                """).param("hall", hall).param("ids", ids).query(String.class).list();
        if (conditions.size() != ids.size()) throw invalidSelection();
        if (conditions.stream().anyMatch(s -> !"ACTIVE".equals(s))) throw unavailable();

        String lock = strategy == Strategy.PESSIMISTIC ? " FOR UPDATE OF es" : "";
        var prices = db.sql("""
                SELECT es.seat_id,p.price_paise,es.version,es.is_blocked AS blocked
                FROM event_seats es JOIN pricing_categories p ON p.id=es.category_id
                WHERE es.event_id=:event AND es.seat_id IN (:ids) ORDER BY es.seat_id
                """ + lock).param("event", event).param("ids", ids).query(Price.class).list();
        if (prices.size() != ids.size()) throw invalidSelection();

        for (Price price : prices) {
            if (price.blocked()) throw unavailable();
            // Without FOR UPDATE, only a writer whose observed version still matches can proceed.
            int updated = db.sql("""
                    UPDATE event_seats SET version=version+1
                    WHERE event_id=? AND seat_id=? AND version=?
                    """).params(event, price.seatId(), price.version()).update();
            if (updated != 1) throw unavailable();
        }

        // Old claims stay indexed until the original group's header is closed.
        // Lock all affected headers in a stable order, then check time after the wait.
        var owners = db.sql("""
                SELECT b.id FROM bookings b JOIN booking_seats bs ON b.id=bs.booking_id
                WHERE bs.event_id=:event AND bs.seat_id IN (:ids) AND bs.released_at IS NULL
                ORDER BY b.id FOR UPDATE OF b
                """).param("event", event).param("ids", ids).query(Long.class).list();
        if (!owners.isEmpty()) {
            db.sql("""
                    UPDATE bookings SET status='EXPIRED',closed_at=clock_timestamp(),close_reason='TIMEOUT'
                    WHERE id IN (:owners) AND status='HELD' AND expires_at<=clock_timestamp()
                    """).param("owners", owners).update();
            if (db.sql("""
                    SELECT EXISTS (SELECT FROM booking_seats
                      WHERE event_id=:event AND seat_id IN (:ids) AND released_at IS NULL)
                    """).param("event", event).param("ids", ids).query(Boolean.class).single()) {
                throw unavailable();
            }
        }
        return prices;
    }

    static ApiException invalidSelection() {
        return new ApiException(400, "INVALID_SEAT_SELECTION", "Choose distinct seats offered for this show.");
    }

    static ApiException unavailable() {
        return new ApiException(409, "SEAT_UNAVAILABLE", "At least one seat is unavailable. No seats were reserved.");
    }
}
