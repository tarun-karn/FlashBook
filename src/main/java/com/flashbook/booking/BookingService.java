package com.flashbook.booking;

import com.flashbook.shared.ApiException;
import com.flashbook.shared.RequestReceipts;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static com.flashbook.booking.BookingDtos.*;

@Service
@Transactional(isolation = Isolation.READ_COMMITTED)
class BookingService {
    private static final Duration HOLD_TIME = Duration.ofMinutes(5);
    private final JdbcClient db;
    private final RequestReceipts receipts;
    private final SeatClaims claims;
    private final BookingQueries queries;

    BookingService(JdbcClient db, RequestReceipts receipts, SeatClaims claims, BookingQueries queries) {
        this.db = db;
        this.receipts = receipts;
        this.claims = claims;
        this.queries = queries;
    }

    Booking hold(long customer, String key, Hold input) {
        List<Long> ids = input.seatIds().stream().distinct().sorted().toList();
        if (ids.size() != input.seatIds().size()) throw SeatClaims.invalidSelection();
        String fingerprint = input.eventId() + ":" + ids;
        return receipts.once(customer, "HOLD", key, fingerprint, 201, Booking.class,
                () -> create(customer, input.eventId(), ids));
    }

    private record Show(long hallId, Instant opens, Instant closes, boolean active) {}

    private Booking create(long customer, long event, List<Long> ids) {
        boolean allowed = db.sql("""
                SELECT blocked_at IS NULL FROM users WHERE id=? AND role='CUSTOMER' FOR SHARE
                """).param(customer).query(Boolean.class).optional().orElse(false);
        if (!allowed) throw new ApiException(403, "ACCOUNT_BLOCKED", "Account cannot reserve seats.");

        var show = db.sql("""
                SELECT e.hall_id,e.sales_open_at,e.sales_close_at,v.status='ACTIVE'
                FROM events e JOIN halls h ON h.id=e.hall_id JOIN venues v ON v.id=h.venue_id
                WHERE e.id=? AND e.status='PUBLISHED' FOR SHARE OF e,v
                """).param(event).query((rs, i) -> new Show(rs.getLong(1),rs.getTimestamp(2).toInstant(),
                        rs.getTimestamp(3).toInstant(),rs.getBoolean(4))).optional().orElseThrow(ApiException::missing);

        var prices = claims.acquire(event, show.hallId(), ids);
        Instant now = db.sql("SELECT clock_timestamp()").query(Timestamp.class).single().toInstant();
        if (!show.active() || now.isBefore(show.opens()) || !now.isBefore(show.closes())) throw salesClosed();
        Instant deadline = now.plus(HOLD_TIME);
        if (deadline.isAfter(show.closes())) deadline = show.closes();

        long total = 0;
        for (var p : prices) {
            if (Long.MAX_VALUE - total < p.pricePaise()) throw ApiException.invalid("Total exceeds supported amount.");
            total += p.pricePaise();
        }
        long booking = db.sql("""
                INSERT INTO bookings(customer_id,event_id,total_paise,created_at,expires_at)
                VALUES (?,?,?,?,?) RETURNING id
                """).params(customer,event,total,Timestamp.from(now),Timestamp.from(deadline)).query(Long.class).single();

        insertLines(booking, event, ids);
        Booking result = queries.find(customer, booking);
        if (!"HELD".equals(result.status())) throw salesClosed();
        return result;
    }

    private void insertLines(long booking, long event, List<Long> ids) {
        try {
            int inserted = db.sql("""
                INSERT INTO booking_seats(booking_id,event_id,seat_id,price_paise)
                SELECT :booking,es.event_id,es.seat_id,p.price_paise FROM event_seats es
                JOIN pricing_categories p ON p.id=es.category_id
                WHERE es.event_id=:event AND es.seat_id IN (:ids) ORDER BY es.seat_id
                ON CONFLICT (event_id,seat_id) WHERE released_at IS NULL DO NOTHING
                """).param("booking",booking).param("event",event).param("ids",ids).update();
            if (inserted != ids.size()) throw SeatClaims.unavailable();
        } catch (DataIntegrityViolationException ex) {
            // A sales deadline can pass between creating the header and the V1 check_hold trigger.
            if (ex.getMostSpecificCause() instanceof SQLException sql && "23514".equals(sql.getSQLState())
                    && sql.getMessage().contains("needs a live hold")) throw salesClosed();
            throw ex;
        }
    }

    private ApiException salesClosed() {
        return new ApiException(409, "SALES_CLOSED", "Sales are closed for this show.");
    }

    Booking cancel(long customer, String key, long booking) {
        return receipts.once(customer, "CANCEL", key, Long.toString(booking), 200, Booking.class, () -> {
            long event = db.sql("SELECT event_id FROM bookings WHERE id=? AND customer_id=?")
                    .params(booking,customer).query(Long.class).optional().orElseThrow(ApiException::missing);
            Timestamp start = db.sql("SELECT starts_at FROM events WHERE id=? FOR SHARE")
                    .param(event).query(Timestamp.class).single();
            db.sql("SELECT id FROM bookings WHERE id=? FOR UPDATE").param(booking).query(Long.class).single();
            int closed = db.sql("""
                    UPDATE bookings SET status='CANCELLED',closed_at=clock_timestamp(),close_reason='CUSTOMER'
                    WHERE id=? AND status='CONFIRMED' AND clock_timestamp()<?
                    """).params(booking,start).update();
            if (closed != 1) throw ApiException.conflict("Only confirmed bookings before showtime can be cancelled.");
            db.sql("""
                    INSERT INTO refunds(payment_id,refund_ref,reason)
                    SELECT id,gen_random_uuid(),'CUSTOMER' FROM payments WHERE booking_id=? AND status='SUCCEEDED'
                    ON CONFLICT (payment_id) DO NOTHING
                    """).param(booking).update();
            return queries.find(customer, booking);
        });
    }
}
