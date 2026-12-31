package com.flashbook.billing;

import com.flashbook.booking.BookingDtos.Payment;
import com.flashbook.shared.ApiException;
import com.flashbook.shared.RequestReceipts;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

@Service
class PaymentService {
    private final JdbcClient db;
    private final RequestReceipts receipts;

    PaymentService(JdbcClient db, RequestReceipts receipts) {
        this.db = db;
        this.receipts = receipts;
    }

    private record Hold(String status, long total, Instant expiry) {}

    @Transactional
    public Payment accept(long customer, long booking, String key) {
        return receipts.once(customer,"PAY",key,Long.toString(booking),202,Payment.class,() -> {
            boolean eligible = db.sql("SELECT blocked_at IS NULL FROM users WHERE id=? FOR SHARE")
                    .param(customer).query(Boolean.class).single();
            if (!eligible) throw new ApiException(403,"ACCOUNT_BLOCKED","Purchases are blocked.");
            var hold = db.sql("""
                    SELECT status,total_paise,expires_at FROM bookings
                    WHERE id=? AND customer_id=? FOR UPDATE
                    """).params(booking, customer).query((r,i) -> new Hold(r.getString(1),r.getLong(2),
                            r.getTimestamp(3).toInstant())).optional().orElseThrow(ApiException::missing);
            if ("EXPIRED".equals(hold.status()) || ("HELD".equals(hold.status()) &&
                    !db.sql("SELECT clock_timestamp()").query(Timestamp.class).single().toInstant().isBefore(hold.expiry()))) {
                throw new ApiException(410,"HOLD_EXPIRED","The reservation deadline has passed.");
            }
            if (!"HELD".equals(hold.status())) throw ApiException.conflict("Only a live hold can be paid.");
            // The V1 partial unique index prevents a second charge, even with another key.
            return db.sql("""
                    INSERT INTO payments(booking_id,amount_paise,attempt_ref)
                    VALUES(?,?,?) ON CONFLICT (booking_id) WHERE status IN ('PENDING','SUCCEEDED') DO NOTHING
                    RETURNING id,created_at
                    """).params(booking,hold.total(),UUID.randomUUID())
                    .query((r,i) -> new Payment(r.getLong(1),booking,"PENDING",hold.total(),r.getTimestamp(2).toInstant()))
                    .optional().orElseThrow(() -> new ApiException(409,"PAYMENT_EXISTS","A payment already exists."));
        });
    }

    // The gateway result is already durable when this transaction starts.
    @Transactional
    public void settle(long payment, Simulator.Result result) {
        if ("PENDING".equals(result.outcome())) return;
        long booking = db.sql("SELECT booking_id FROM payments WHERE id=?").param(payment).query(Long.class).single();
        db.sql("SELECT id FROM bookings WHERE id=? FOR UPDATE").param(booking).query(Long.class).single();
        int changed = db.sql("""
                UPDATE payments SET status=?, provider_ref=?, resolved_at=clock_timestamp()
                WHERE id=? AND status='PENDING'
                """).params(result.outcome(),result.reference(),payment).update();
        if (changed == 0) return;
        // Block, event cancellation, and maintenance all close the affected group under the same row lock.
        Instant now = db.sql("SELECT clock_timestamp()").query(Timestamp.class).single().toInstant();
        Timestamp decision = Timestamp.from(now);
        boolean paid = "SUCCEEDED".equals(result.outcome());
        if (paid && db.sql("""
                UPDATE bookings SET status='CONFIRMED',confirmed_at=?
                WHERE id=? AND status='HELD' AND expires_at>?
                """).params(decision,booking,decision).update() == 1) return;
        db.sql("""
                UPDATE bookings SET status=CASE WHEN expires_at<=? THEN 'EXPIRED' ELSE 'DECLINED' END,
                  closed_at=?,close_reason=CASE WHEN expires_at<=? THEN 'TIMEOUT' ELSE 'DECLINED' END
                WHERE id=? AND status='HELD'
                """).params(decision,decision,decision,booking).update();
        if (paid) {
            db.sql("""
                    INSERT INTO refunds(payment_id,refund_ref,reason) VALUES (?,gen_random_uuid(),'LATE_PAYMENT')
                    ON CONFLICT(payment_id) DO NOTHING
                    """).param(payment).update();
        }
    }
}
