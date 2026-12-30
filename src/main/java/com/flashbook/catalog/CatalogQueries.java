package com.flashbook.catalog;

import com.flashbook.shared.ApiException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static com.flashbook.catalog.CatalogDtos.*;

@Repository
class CatalogQueries {
    private final JdbcClient db;

    CatalogQueries(JdbcClient db) {
        this.db = db;
    }

    private static final String EVENTS = """
            SELECT e.id event_id, e.hall_id, e.name, e.description,
                   e.sales_open_at, e.sales_close_at, e.starts_at, e.ends_at,
                   e.status, v.name venue_name, h.name hall_name, v.city, v.timezone,
                   (e.status='PUBLISHED' AND v.status='ACTIVE' AND e.sales_open_at <= statement_timestamp()
                    AND statement_timestamp() < e.sales_close_at) sales_open
            FROM events e JOIN halls h ON h.id=e.hall_id JOIN venues v ON v.id=h.venue_id
            """;

    private static final String SEATS = """
            SELECT s.id seat_id, s.section_label AS section, s.row_label AS "row",
                   s.seat_number AS number, s.seat_type AS type, s.hall_id, s.status
            FROM seats s
            """;

    private static final String OFFERS = """
            SELECT * FROM (
              SELECT s.id seat_id, s.section_label AS section, s.row_label AS "row",
                     s.seat_number AS number, s.seat_type AS type, p.name category, p.price_paise,
                     (v.status='ACTIVE' AND s.status='ACTIVE' AND NOT es.is_blocked
                      AND e.sales_open_at <= statement_timestamp() AND statement_timestamp() < e.sales_close_at
                      AND (b.id IS NULL OR (b.status='HELD' AND b.expires_at <= statement_timestamp()))) available
              FROM event_seats es
              JOIN events e ON e.id=es.event_id
              JOIN halls h ON h.id=e.hall_id
              JOIN venues v ON v.id=h.venue_id
              JOIN seats s ON s.id=es.seat_id
              JOIN pricing_categories p ON p.id=es.category_id
              LEFT JOIN booking_seats bs ON bs.event_id=es.event_id AND bs.seat_id=es.seat_id
                                        AND bs.released_at IS NULL
              LEFT JOIN bookings b ON b.id=bs.booking_id
              WHERE es.event_id=? AND e.status='PUBLISHED'
            ) offers WHERE true
            """;

    private <T> Page<T> page(String sql, List<?> args, Class<T> type, Window window) {
        var params = new ArrayList<Object>(args);
        params.add(window.size() + 1);
        params.add(window.offset());
        return window.slice(db.sql(sql + " LIMIT ? OFFSET ?").params(params).query(type).list());
    }

    EventView event(long id, boolean publishedOnly) {
        return db.sql(EVENTS + " WHERE e.id=?" + (publishedOnly ? " AND e.status='PUBLISHED'" : ""))
                .param(id).query(EventView.class).optional().orElseThrow(ApiException::missing);
    }

    Page<EventView> events(boolean publicList, Status status, String city, Instant from, Instant until, Window w) {
        if (from != null && until != null && !from.isBefore(until)) {
            throw ApiException.invalid("from must precede until.");
        }
        String sql = EVENTS + " WHERE true";
        List<Object> args = new ArrayList<>();
        if (publicList) sql += " AND e.status='PUBLISHED' AND e.starts_at > statement_timestamp()";
        if (status != null) {
            sql += " AND e.status=?";
            args.add(status.name());
        }
        if (city != null) {
            sql += " AND lower(v.city)=lower(?)";
            args.add(city.strip());
        }
        if (from != null) {
            sql += " AND e.starts_at>=?";
            args.add(Timestamp.from(from));
        }
        if (until != null) {
            sql += " AND e.starts_at<?";
            args.add(Timestamp.from(until));
        }
        return page(sql + " ORDER BY e.starts_at,e.id", args, EventView.class, w);
    }

    Page<SeatOffer> offers(long eventId, String section, boolean availableOnly, Window w) {
        event(eventId, true);
        String sql = OFFERS;
        List<Object> args = new ArrayList<>();
        args.add(eventId);
        if (section != null) {
            sql += " AND section=?";
            args.add(section);
        }
        if (availableOnly) sql += " AND available";
        return page(sql + " ORDER BY section,\"row\",number", args, SeatOffer.class, w);
    }

    Page<Hall> halls(Window w) {
        return page("""
                SELECT v.id venue_id, v.name venue_name, h.id hall_id, h.name hall_name, v.city, v.timezone
                FROM venues v JOIN halls h ON h.venue_id=v.id ORDER BY h.id
                """, List.of(), Hall.class, w);
    }

    void requireHall(long id) {
        if (!db.sql("SELECT EXISTS (SELECT FROM halls WHERE id=?)").param(id).query(Boolean.class).single()) {
            throw ApiException.missing();
        }
    }

    Page<PhysicalSeat> seats(long hallId, Window w) {
        requireHall(hallId);
        return page(SEATS + " WHERE hall_id=? ORDER BY section_label,row_label,seat_number",
                List.of(hallId), PhysicalSeat.class, w);
    }

    PhysicalSeat seat(long id) {
        return db.sql(SEATS + " WHERE s.id=?").param(id).query(PhysicalSeat.class)
                .optional().orElseThrow(ApiException::missing);
    }

    Page<ReviewItem> reviews(Window w) {
        return page("""
                SELECT bs.booking_id,bs.event_id,bs.seat_id,s.status AS condition
                FROM booking_seats bs JOIN seats s ON s.id=bs.seat_id
                JOIN bookings b ON b.id=bs.booking_id
                WHERE b.status='CONFIRMED' AND bs.released_at IS NULL AND s.status<>'ACTIVE'
                ORDER BY bs.booking_id,bs.seat_id
                """, List.of(), ReviewItem.class, w);
    }

    Inventory inventory(long eventId) {
        event(eventId, false);
        var categories = db.sql("""
                SELECT p.name,p.price_paise,array_agg(es.seat_id ORDER BY es.seat_id) ids
                FROM pricing_categories p JOIN event_seats es ON es.category_id=p.id
                WHERE p.event_id=? GROUP BY p.id ORDER BY p.id
                """).param(eventId).query((rs, i) -> new Category(rs.getString("name"),
                        rs.getLong("price_paise"), List.of((Long[]) rs.getArray("ids").getArray()))).list();
        return new Inventory(categories);
    }
}
