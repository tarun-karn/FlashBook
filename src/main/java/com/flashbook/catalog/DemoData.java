package com.flashbook.catalog;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
@Profile("demo")
class DemoData implements ApplicationRunner {
    private final JdbcClient db;
    private final PasswordEncoder encoder;
    private final String adminPassword;
    private final String customerPassword;

    DemoData(JdbcClient db, PasswordEncoder encoder,
             @Value("${DEMO_ADMIN_PASSWORD}") String adminPassword,
             @Value("${DEMO_CUSTOMER_PASSWORD}") String customerPassword) {
        this.db = db;
        this.encoder = encoder;
        this.adminPassword = adminPassword;
        this.customerPassword = customerPassword;
        if (adminPassword.equals(customerPassword)) throw new IllegalArgumentException("Use distinct demo passwords");
    }

    private void account(String email, String role, String password) {
        if (password.isBlank() || password.length() < 12 || password.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 72) {
            throw new IllegalArgumentException("Use demo passwords of 12 characters or more, up to 72 bytes");
        }
        String old = db.sql("SELECT password_hash FROM users WHERE email=? AND role=?")
                .params(email, role).query(String.class).optional().orElse(null);
        if (old != null && !old.equals("disabled") && encoder.matches(password, old)) return;
        db.sql("""
                INSERT INTO users(email,password_hash,role) VALUES (?,?,?)
                ON CONFLICT (lower(email)) DO UPDATE SET password_hash=excluded.password_hash
                WHERE users.role=excluded.role AND users.email=excluded.email
                """).params(email, encoder.encode(password), role).update();
    }

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        account("admin@flashbook.invalid", "ADMIN", adminPassword);
        account("customer@flashbook.invalid", "CUSTOMER", customerPassword);
        db.sql("""
                WITH venue AS (
                    INSERT INTO venues(name,address,city,country,timezone)
                    SELECT 'FlashBook Demo','Demo Road','Delhi','IN','Asia/Kolkata'
                    WHERE NOT EXISTS (SELECT FROM venues WHERE name='FlashBook Demo')
                    RETURNING id
                ), rooms AS (
                    INSERT INTO halls(venue_id,name)
                    SELECT id,room FROM venue CROSS JOIN (VALUES ('Screen 1'),('Screen 2')) AS names(room)
                    RETURNING id
                )
                INSERT INTO seats(hall_id,row_label,seat_number)
                SELECT id,label,n FROM rooms CROSS JOIN (VALUES ('A'),('B')) AS rows(label)
                CROSS JOIN generate_series(1,5) n ORDER BY id,label,n
                """).update();
    }
}
