package com.flashbook.billing;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.UUID;
import java.util.function.LongConsumer;

@Component
public class BillingWorker {
    private static final Logger log = LoggerFactory.getLogger(BillingWorker.class);
    private final JdbcClient db;
    private final Simulator simulator;
    private final PaymentService payments;

    BillingWorker(JdbcClient db, Simulator simulator, PaymentService payments) {
        this.db = db;
        this.simulator = simulator;
        this.payments = payments;
    }

    // Each lease is one autocommitted SQL statement. No DB locks span gateway calls.
    public void tick() {
        run(db.sql("""
                WITH due AS (
                    SELECT id FROM payments WHERE status='PENDING' AND next_check_at<=statement_timestamp()
                    ORDER BY next_check_at,id LIMIT 25 FOR UPDATE SKIP LOCKED
                )
                UPDATE payments p SET next_check_at=clock_timestamp()+interval '5 seconds'
                FROM due WHERE p.id=due.id RETURNING p.id
                """).query(Long.class).list(),this::charge);
        run(db.sql("""
                WITH due AS (
                    SELECT id FROM refunds WHERE status<>'SUCCEEDED' AND next_check_at<=statement_timestamp()
                    ORDER BY next_check_at,id LIMIT 25 FOR UPDATE SKIP LOCKED
                )
                UPDATE refunds r SET last_attempt_at=clock_timestamp(),attempts=attempts+1,
                    next_check_at=clock_timestamp()+interval '5 seconds' * (1 << least(attempts,6))
                FROM due WHERE r.id=due.id RETURNING r.id
                """).query(Long.class).list(),this::refund);
    }

    private void run(List<Long> ids, LongConsumer action) {
        for (long id : ids) {
            try {
                action.accept(id);
            } catch (RuntimeException failure) {
                log.warn("Billing work {} will be retried after its lease expires exception={}",
                        id, failure.getClass().getName());
            }
        }
    }

    private record Charge(UUID attemptRef, long amountPaise, boolean eligible) {}
    private record Reversal(UUID refundRef, long amountPaise, String providerRef, boolean retry) {}

    private void charge(long id) {
        db.sql("""
                SELECT p.attempt_ref,p.amount_paise,
                       (b.status='HELD' AND b.expires_at>clock_timestamp()) eligible
                FROM payments p JOIN bookings b ON b.id=p.booking_id
                WHERE p.id=? AND p.status='PENDING'
                """).param(id).query(Charge.class).optional().ifPresent(request -> {
            var result = simulator.charge(request.attemptRef(), request.amountPaise(), request.eligible());
            payments.settle(id,result);
        });
    }

    private void refund(long id) {
        db.sql("""
                SELECT r.refund_ref,p.amount_paise,p.provider_ref,r.status='FAILED' AS retry
                FROM refunds r JOIN payments p ON p.id=r.payment_id
                WHERE r.id=? AND r.status<>'SUCCEEDED' AND p.status='SUCCEEDED'
                """).param(id).query(Reversal.class).optional().ifPresent(request -> {
            var result = simulator.refund(request.refundRef(),request.amountPaise(),request.providerRef(),request.retry());
            db.sql("""
                    UPDATE refunds SET status=?,provider_ref=?,
                        completed_at=CASE WHEN ? THEN clock_timestamp() END
                    WHERE id=? AND status<>'SUCCEEDED'
                    """).params(result.outcome(), result.reference(),"SUCCEEDED".equals(result.outcome()),id).update();
        });
    }
}
