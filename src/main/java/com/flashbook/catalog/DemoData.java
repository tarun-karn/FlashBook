package com.flashbook.catalog;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
@Profile("demo")
class DemoData implements ApplicationRunner {
    private final JdbcClient db;

    DemoData(JdbcClient db) {
        this.db = db;
    }

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        db.sql("""
                INSERT INTO users(email,password_hash,role)
                VALUES ('admin@flashbook.invalid','disabled','ADMIN'),
                       ('customer@flashbook.invalid','disabled','CUSTOMER')
                ON CONFLICT DO NOTHING
                """).update();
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
