package com.flashbook.booking;

import com.flashbook.shared.ApiException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.ObjectMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Arrays;

import static com.flashbook.booking.BookingDtos.*;

@Repository
class BookingQueries {
    private final JdbcClient db;
    private final ObjectMapper json;

    BookingQueries(JdbcClient db, ObjectMapper json) {
        this.db = db;
        this.json = json;
    }

    // A single statement keeps ticket lines and financial history on the same snapshot.
    // Aggregate separately so multiple attempts never multiply the number of seats.
    private static final String SUMMARY = """
            SELECT b.id, b.event_id, b.total_paise, b.created_at, b.expires_at, b.confirmed_at, b.closed_at,
              CASE WHEN b.status='HELD' AND b.expires_at<=statement_timestamp()
                   THEN 'EXPIRED' ELSE b.status END AS effective_status,
              (SELECT jsonb_agg(jsonb_build_object('seatId',s.id,'pricePaise',bs.price_paise,
                   'label',concat(s.section_label,'-',s.row_label,s.seat_number)) ORDER BY s.id)
               FROM booking_seats bs JOIN seats s ON s.id=bs.seat_id WHERE bs.booking_id=b.id) AS lines,
              coalesce((SELECT jsonb_agg(jsonb_build_object('paymentId',p.id,'bookingId',p.booking_id,
                   'amountPaise',p.amount_paise,'status',p.status,'createdAt',p.created_at) ORDER BY p.id)
               FROM payments p WHERE p.booking_id=b.id), '[]'::jsonb) AS charges,
              coalesce((SELECT jsonb_agg(jsonb_build_object('refundId',r.id,'paymentId',p.id,'amountPaise',p.amount_paise,
                   'reason',r.reason,'status',r.status,'createdAt',r.created_at) ORDER BY r.id)
               FROM payments p JOIN refunds r ON r.payment_id=p.id WHERE p.booking_id=b.id), '[]'::jsonb) AS refunds
            FROM bookings b WHERE b.customer_id=?
            """;

    Booking find(long customer, long booking) {
        return db.sql(SUMMARY + " AND b.id=?").params(customer, booking)
                .query(this::map).optional().orElseThrow(ApiException::missing);
    }

    History history(long customer, int page, int size) {
        if (page < 0 || size < 1 || size > 100) {
            throw ApiException.invalid("Page must be nonnegative and size must be 1 to 100.");
        }
        var items = db.sql(SUMMARY + " ORDER BY b.created_at DESC,b.id DESC LIMIT ? OFFSET ?")
                .params(customer, size + 1, (long) page * size).query(this::map).list();
        return new History(items.subList(0, Math.min(size, items.size())), page, size, items.size() > size);
    }

    private Booking map(ResultSet rs, int index) throws SQLException {
        var confirmed = rs.getTimestamp("confirmed_at");
        var closed = rs.getTimestamp("closed_at");
        return new Booking(rs.getLong("id"), rs.getLong("event_id"), rs.getString("effective_status"),
                rs.getLong("total_paise"), rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("expires_at").toInstant(), confirmed == null ? null : confirmed.toInstant(),
                closed == null ? null : closed.toInstant(),
                Arrays.asList(json.readValue(rs.getString("lines"), TicketLine[].class)),
                Arrays.asList(json.readValue(rs.getString("charges"), Payment[].class)),
                Arrays.asList(json.readValue(rs.getString("refunds"), Refund[].class)));
    }
}
