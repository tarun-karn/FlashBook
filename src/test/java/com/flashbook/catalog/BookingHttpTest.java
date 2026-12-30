package com.flashbook.catalog;

import com.flashbook.booking.HoldExpiry;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        useMainMethod = SpringBootTest.UseMainMethod.ALWAYS,
        properties = {"spring.datasource.url=${FLASHBOOK_TEST_DB_URL}",
                "DEMO_ADMIN_TOKEN=test-admin", "DEMO_CUSTOMER_TOKEN=test-customer",
                "flashbook.booking.sweep-ms=3600000"})
@ActiveProfiles("demo")
@EnabledIfEnvironmentVariable(named = "FLASHBOOK_TEST_DB_URL", matches = "jdbc:postgresql:.*")
@Import(BookingHttpTest.TestAccounts.class)
class BookingHttpTest {
    static class Tokens implements DemoAccess.CustomerLookup {
        final Map<String,Long> owners = new ConcurrentHashMap<>();
        public Long resolve(String authorization) {
            return authorization == null ? null : owners.get(authorization);
        }
    }

    @TestConfiguration
    static class TestAccounts {
        @Bean Tokens tokens() { return new Tokens(); }
    }

    @Autowired Tokens tokens;
    @Autowired JdbcTemplate db;
    @Autowired ObjectMapper json;
    @Autowired HoldExpiry expiry;
    @Value("${local.server.port}") int port;
    @Value("${flashbook.booking.strategy:PESSIMISTIC}") String strategy;
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    private final String run = UUID.randomUUID().toString();
    private long hall, event, a, b, c;
    private final List<Long> customers = new ArrayList<>();

    private String token(int index) {
        return "Bearer " + run + "-" + index;
    }

    private void users(int count) {
        int start = customers.size();
        var ids = db.queryForList("""
                INSERT INTO users(email,password_hash,role)
                SELECT ? || n || '@example.invalid','disabled','CUSTOMER'
                FROM generate_series(?,?) n RETURNING id
                """,Long.class,run,start,count-1);
        for (Long id : ids) {
            tokens.owners.put(token(customers.size()), id);
            customers.add(id);
        }
    }

    @BeforeEach
    void fixture() {
        users(2);
        hall = db.queryForObject("""
                INSERT INTO halls(venue_id,name) SELECT id,? FROM venues
                WHERE name='FlashBook Demo' LIMIT 1 RETURNING id
                """,Long.class,run);
        event = db.queryForObject("""
                INSERT INTO events(hall_id,created_by,name,sales_open_at,sales_close_at,starts_at,ends_at,status)
                SELECT ?,id,?,now()-interval '1 hour',now()+interval '1 hour',
                       now()+interval '2 hours',now()+interval '3 hours','PUBLISHED'
                FROM users WHERE email='admin@flashbook.invalid' RETURNING id
                """,Long.class,hall,run);
        var seats = db.queryForList("""
                INSERT INTO seats(hall_id,row_label,seat_number)
                SELECT ?,'A',n FROM generate_series(1,3) n ORDER BY n RETURNING id
                """,Long.class,hall);
        a=seats.get(0);
        b=seats.get(1);
        c=seats.get(2);
        db.update("""
                WITH price AS (INSERT INTO pricing_categories(event_id,name,price_paise)
                    VALUES (?,'Gold',50000) RETURNING id)
                INSERT INTO event_seats(event_id,seat_id,hall_id,category_id)
                SELECT ?,s.id,s.hall_id,p.id FROM seats s CROSS JOIN price p WHERE s.hall_id=?
                """,event,event,hall);
    }

    @AfterEach
    void cleanup() {
        http.close();
        for (int i=0;i<customers.size();i++) tokens.owners.remove(token(i));
        String bookings = "SELECT id FROM bookings WHERE event_id=?";
        db.update("DELETE FROM refunds WHERE payment_id IN (SELECT id FROM payments WHERE booking_id IN (" + bookings + "))",event);
        db.update("DELETE FROM payments WHERE booking_id IN ("+bookings+")",event);
        db.update("DELETE FROM booking_seats WHERE event_id=?",event);
        db.update("DELETE FROM bookings WHERE event_id=?",event);
        db.update("DELETE FROM event_seats WHERE event_id=?",event);
        db.update("DELETE FROM pricing_categories WHERE event_id=?",event);
        db.update("DELETE FROM events WHERE id=?",event);
        db.update("DELETE FROM seats WHERE hall_id=?",hall);
        db.update("DELETE FROM halls WHERE id=?",hall);
        db.update("DELETE FROM idempotency_keys WHERE user_id IN (SELECT id FROM users WHERE email LIKE ?)",run+"%@example.invalid");
        db.update("DELETE FROM users WHERE email LIKE ?",run+"%@example.invalid");
    }

    record Result(int status, JsonNode body) {
        JsonNode expect(int expected) {
            assertThat(status).as("Response: %s",body).isEqualTo(expected);
            return body;
        }
    }

    private Result call(int user, String suffix, String key, String body) throws Exception {
        var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+"/api/v1/bookings"+suffix))
                .timeout(Duration.ofSeconds(30));
        if (user!=-1) req.header("Authorization",user==-2 ? "Bearer test-admin" : token(user));
        if (key!=null) req.header("Idempotency-Key",key);
        if (body!=null) req.header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        var response=http.send(req.build(),HttpResponse.BodyHandlers.ofString());
        return new Result(response.statusCode(),json.readTree(response.body()));
    }

    private Result hold(int user, String key, long... ids) throws Exception {
        return call(user,"",key,"{\"eventId\":"+event+",\"seatIds\":"+Arrays.toString(ids)+"}");
    }

    private long count(String sql) {
        return db.queryForObject(sql,Long.class,event);
    }

    @FunctionalInterface
    interface Attempt { Result run(int i) throws Exception; }

    private List<Result> race(int n, Attempt attempt) throws Exception {
        var barrier = new CyclicBarrier(n);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var futures = new ArrayList<Future<Result>>();
            for (int i=0;i<n;i++) {
                final int client = i;
                futures.add(pool.submit(() -> {
                    barrier.await(15,TimeUnit.SECONDS);
                    return attempt.run(client);
                }));
            }
            List<Result> results = new ArrayList<>();
            for (var f : futures) results.add(f.get(45,TimeUnit.SECONDS));
            return results;
        }
    }

    @Test
    void oneHundredDifferentCustomersCompeteForOneSeat() throws Exception {
        users(100);
        var results = race(100,i -> hold(i,"request-"+i,a));
        var codes = results.stream().collect(Collectors.groupingBy(Result::status,Collectors.counting()));
        System.out.println("HOLD RACE " + strategy + " (100 HTTP clients) " + codes);
        assertThat(codes).isEqualTo(Map.of(201,1L,409,99L));
        for (Result r : results) {
            if (r.status==409) assertThat(r.body.path("code").asString()).isEqualTo("SEAT_UNAVAILABLE");
        }
        assertThat(count("SELECT count(*) FROM bookings WHERE event_id=?")).isOne();
        assertThat(count("SELECT count(*) FROM booking_seats WHERE event_id=? AND released_at IS NULL")).isOne();
    }

    @Test
    void overlappingRequestsKeepOnlyOneWholeGroup() throws Exception {
        var results = race(2,i -> i==0 ? hold(i,"left",a,b) : hold(i,"right",c,b));
        assertThat(results).extracting(Result::status).containsExactlyInAnyOrder(201,409);
        assertThat(count("SELECT count(*) FROM bookings WHERE event_id=?")).isOne();
        assertThat(count("SELECT count(*) FROM booking_seats WHERE event_id=?")).isEqualTo(2);
        assertThat(count("SELECT sum(version) FROM event_seats WHERE event_id=?")).isEqualTo(2);
        long leftover = results.get(0).status==201 ? c : a;
        hold(1,"remaining",leftover).expect(201);
    }

    @Test
    void simultaneousRetriesReplayOneReceiptEvenAfterExpiry() throws Exception {
        var results = race(8,i -> i%2==0 ? hold(0,"retry",a,b) : hold(0,"retry",b,a));
        var original = results.getFirst().expect(201);
        for (Result r : results) assertThat(r.expect(201)).isEqualTo(original);
        long id = original.get("bookingId").asLong();
        assertThat(original.get("totalPaise").asLong()).isEqualTo(100000);
        assertThat(Instant.parse(original.get("expiresAt").asString()))
                .isEqualTo(Instant.parse(original.get("createdAt").asString()).plusSeconds(300));
        assertThat(hold(0,"retry",c).expect(409).get("code").asString()).isEqualTo("KEY_REUSED");
        assertThat(count("SELECT count(*) FROM bookings WHERE event_id=?")).isOne();
        db.update("UPDATE bookings SET created_at=now()-interval '5 minutes',expires_at=now() WHERE id=?",id);
        assertThat(call(0,"/"+id,null,null).expect(200).get("status").asString()).isEqualTo("EXPIRED");
        hold(1,"retry",a).expect(201);
        assertThat(hold(0,"retry",a,b).expect(201)).isEqualTo(original);
        assertThat(db.queryForObject("SELECT status FROM bookings WHERE id=?",String.class,id)).isEqualTo("EXPIRED");
        assertThat(count("SELECT count(*) FROM booking_seats WHERE event_id=? AND released_at IS NULL")).isOne();
    }

    @Test
    void cleanupReleasesOnlyExpiredGroupsAndCanRepeat() throws Exception {
        long due=hold(0,"due",a,b).expect(201).get("bookingId").asLong();
        long live=hold(1,"live",c).expect(201).get("bookingId").asLong();
        db.update("UPDATE bookings SET created_at=now()-interval '5 minutes',expires_at=now() WHERE id=?",due);
        expiry.releaseDueGroups();
        expiry.releaseDueGroups();
        assertThat(db.queryForObject("SELECT status FROM bookings WHERE id=?",String.class,due)).isEqualTo("EXPIRED");
        assertThat(count("SELECT count(*) FROM booking_seats WHERE event_id=? AND released_at IS NULL")).isOne();
        assertThat(call(1,"/"+live,null,null).expect(200).get("status").asString()).isEqualTo("HELD");
        hold(0,"reclaim",b,a).expect(201);
    }

    @Test
    void validatesIdentityOwnershipSalesAndGroupInput() throws Exception {
        hold(-1,"anonymous",a).expect(401);
        hold(-2,"admin",a).expect(403);
        hold(0,null,a).expect(400);
        hold(0,"bad",a,a).expect(400);
        hold(0,"invalid",a,Long.MAX_VALUE).expect(400);
        call(0,"","unexpected","{\"eventId\":"+event+",\"seatIds\":["+a+"],\"totalPaise\":1}").expect(400);
        db.update("UPDATE users SET blocked_at=now() WHERE id=?",customers.get(1));
        hold(1,"blocked",b).expect(403);
        db.update("UPDATE events SET sales_close_at=now()+interval '1 minute' WHERE id=?",event);
        var original=hold(0,"key",a).expect(201);
        long id=original.get("bookingId").asLong();
        assertThat(Instant.parse(original.get("expiresAt").asString())).isEqualTo(
                db.queryForObject("SELECT sales_close_at FROM events WHERE id=?",java.sql.Timestamp.class,event).toInstant());
        call(1,"/"+id,null,null).expect(404);
        call(1,"/"+id+"/cancellations","foreign","").expect(404);
        call(0,"/"+id+"/cancellations","early","").expect(409);
        hold(0,"second",b).expect(201);
        assertThat(call(0,"?size=1",null,null).expect(200).get("hasNext").asBoolean()).isTrue();
        assertThat(call(1,"",null,null).expect(200).get("items").size()).isZero();
        db.update("UPDATE events SET sales_close_at=now() WHERE id=?",event);
        hold(0,"closed",c).expect(409);
    }

    @Test
    void customerCancellationReplaysOneFullRefundAndReleasesSeats() throws Exception {
        long id=hold(0,"pay-later",a,b).expect(201).get("bookingId").asLong();
        // Simulate the state after Phase 7 payment processing.
        db.update("UPDATE bookings SET status='CONFIRMED',confirmed_at=clock_timestamp() WHERE id=?",id);
        db.update("""
                INSERT INTO payments(booking_id,amount_paise,attempt_ref,status,provider_ref,resolved_at)
                VALUES(?,100000,gen_random_uuid(),'SUCCEEDED',gen_random_uuid()::text,now())
                """,id);
        var path="/"+id+"/cancellations";
        var receipt=call(0,path,"cancel","").expect(200);
        assertThat(receipt.get("status").asString()).isEqualTo("CANCELLED");
        assertThat(receipt.get("refunds").get(0).get("amountPaise").asLong()).isEqualTo(100000);
        assertThat(call(0,path,"cancel","").expect(200)).isEqualTo(receipt);
        assertThat(count("SELECT count(*) FROM refunds r JOIN payments p ON p.id=r.payment_id JOIN bookings b ON b.id=p.booking_id WHERE b.event_id=?")).isOne();
        hold(1,"resold",b,a).expect(201);
    }
}
