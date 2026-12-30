package com.flashbook.booking;

import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@Profile("demo")
@EnableScheduling
public class HoldExpiry {
    private final JdbcClient db;

    HoldExpiry(JdbcClient db) {
        this.db = db;
    }

    // Cleanup only. Reads and competing holds handle expiry even when this job is stopped.
    @Scheduled(fixedDelayString = "${flashbook.booking.sweep-ms:30000}")
    public void releaseDueGroups() {
        db.sql("""
                WITH due AS (
                    SELECT id FROM bookings WHERE status='HELD' AND expires_at<=statement_timestamp()
                    ORDER BY expires_at,id LIMIT 100 FOR UPDATE SKIP LOCKED
                )
                UPDATE bookings b SET status='EXPIRED',closed_at=clock_timestamp(),close_reason='TIMEOUT'
                FROM due WHERE b.id=due.id AND b.status='HELD' AND b.expires_at<=statement_timestamp()
                """).update();
    }
}
