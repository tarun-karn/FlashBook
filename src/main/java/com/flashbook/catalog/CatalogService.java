package com.flashbook.catalog;

import com.flashbook.shared.ApiException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.HashSet;
import java.util.Locale;

import static com.flashbook.catalog.CatalogDtos.*;

@Service
@Transactional
class CatalogService {
    private final EventRepository events;
    private final CatalogQueries read;
    private final JdbcClient db;

    CatalogService(EventRepository events, CatalogQueries read, JdbcClient db) {
        this.events = events;
        this.read = read;
        this.db = db;
    }

    private Event lock(long id) {
        return events.lockById(id).orElseThrow(ApiException::missing);
    }

    private Instant now() {
        return db.sql("SELECT clock_timestamp()").query(Timestamp.class).single().toInstant();
    }

    EventView create(Draft draft, long adminId) {
        read.requireHall(draft.hallId());
        Event saved = events.saveAndFlush(new Event(draft, adminId));
        return read.event(saved.id(), false);
    }

    EventView edit(long id, Draft draft) {
        Event event = lock(id);
        event.requireDraft();
        if (event.hallId() != draft.hallId()) {
            read.requireHall(draft.hallId());
            if (!read.inventory(id).categories().isEmpty()) {
                throw ApiException.conflict("Clear inventory before changing halls.");
            }
        }
        event.edit(draft);
        events.flush();
        return read.event(id, false);
    }

    Inventory replaceInventory(long id, Inventory input) {
        Event event = lock(id);
        event.requireDraft();
        var names = new HashSet<String>();
        var seats = new HashSet<Long>();
        for (var group : input.categories()) {
            if (!names.add(group.name().strip().toLowerCase(Locale.ROOT))) {
                throw ApiException.invalid("Duplicate category name.");
            }
            for (long seat : group.seatIds()) {
                if (!seats.add(seat)) throw invalidSeats("A seat can belong to only one category.");
            }
        }

        db.sql("DELETE FROM event_seats WHERE event_id=?").param(id).update();
        db.sql("DELETE FROM pricing_categories WHERE event_id=?").param(id).update();
        for (var group : input.categories()) {
            long category = db.sql("""
                    INSERT INTO pricing_categories(event_id,name,price_paise) VALUES(?,?,?) RETURNING id
                    """).params(id, group.name().strip(), group.pricePaise()).query(Long.class).single();
            int count = db.sql("""
                    INSERT INTO event_seats(event_id,seat_id,hall_id,category_id)
                    SELECT :event,id,hall_id,:category FROM seats
                    WHERE hall_id=:hall AND id IN (:ids) AND status='ACTIVE'
                    """).param("event", id).param("category", category)
                    .param("hall", event.hallId()).param("ids", group.seatIds()).update();
            if (count != group.seatIds().size()) {
                // Throwing rolls back the old inventory deletion and every group already inserted.
                throw invalidSeats("Choose active seats belonging to this event's hall.");
            }
        }
        return read.inventory(id);
    }

    private ApiException invalidSeats(String detail) {
        return new ApiException(400, "INVALID_SEAT_SELECTION", detail);
    }

    EventView publish(long id) {
        Event event = lock(id);
        if (event.status() != Status.PUBLISHED) {
            event.requireDraft();
            if (db.sql("""
                    SELECT s.id FROM event_seats es JOIN seats s ON s.id=es.seat_id
                    JOIN halls h ON h.id=es.hall_id JOIN venues v ON v.id=h.venue_id
                    WHERE es.event_id=? AND NOT es.is_blocked AND s.status='ACTIVE' AND v.status='ACTIVE'
                    ORDER BY s.id LIMIT 1 FOR SHARE OF s,v
                    """).param(id).query(Long.class).optional().isEmpty()) {
                throw ApiException.conflict("Add at least one usable seat before publishing.");
            }
            event.publish(now());
            // Force the PostgreSQL hall-overlap constraint before reading the response via JDBC.
            events.flush();
        }
        return read.event(id, false);
    }

    EventView cancel(long id) {
        Event event = lock(id);
        if (event.status() != Status.CANCELLED) {
            event.cancel(now());
            events.flush();
            // Closing each booking fires the V1 trigger that releases its entire seat group.
            db.sql("""
                    UPDATE bookings SET status='CANCELLED',closed_at=clock_timestamp(),close_reason='EVENT'
                    WHERE event_id=? AND status IN ('HELD','CONFIRMED')
                    """).param(id).update();
        }
        // A settlement may have committed while the UPDATE waited on a booking.
        // READ COMMITTED gives this second statement a fresh payment snapshot.
        // Repeating cancellation can also repair a previously missed refund.
        db.sql("""
                INSERT INTO refunds(payment_id,refund_ref,reason)
                SELECT p.id,gen_random_uuid(),'EVENT' FROM payments p JOIN bookings b ON b.id=p.booking_id
                WHERE b.event_id=? AND b.status='CANCELLED' AND b.close_reason='EVENT'
                  AND p.status='SUCCEEDED' AND NOT EXISTS (SELECT FROM refunds r WHERE r.payment_id=p.id)
                ON CONFLICT (payment_id) DO NOTHING
                """).param(id).update();
        return read.event(id, false);
    }

    PhysicalSeat condition(long id, Condition status) {
        if (db.sql("UPDATE seats SET status=? WHERE id=?").params(status.name(),id).update() == 0) {
            throw ApiException.missing();
        }
        if (status != Condition.ACTIVE) {
            db.sql("""
                    UPDATE bookings SET status='CANCELLED',closed_at=clock_timestamp(),close_reason='MAINTENANCE'
                    WHERE status='HELD' AND id IN
                        (SELECT booking_id FROM booking_seats WHERE seat_id=? AND released_at IS NULL)
                    """).param(id).update();
        }
        return read.seat(id);
    }
}
