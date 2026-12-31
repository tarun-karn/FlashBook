package com.flashbook;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        useMainMethod = SpringBootTest.UseMainMethod.ALWAYS,
        properties = {"spring.datasource.url=${FLASHBOOK_TEST_DB_URL}",
                "DEMO_ADMIN_PASSWORD=admin-integration", "DEMO_CUSTOMER_PASSWORD=customer-integration",
                "flashbook.billing.automatic=false"})
@ActiveProfiles("demo")
@EnabledIfEnvironmentVariable(named = "FLASHBOOK_TEST_DB_URL", matches = "jdbc:postgresql:.*")
class CatalogHttpTest {
    private String ADMIN;
    private String CUSTOMER;
    @Autowired com.flashbook.identity.Tokens tokens;
    private static final String EVENTS = "/admin/events";
    @Autowired JdbcTemplate db;
    @Value("${local.server.port}") int port;
    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient http = HttpClient.newHttpClient();
    private final Instant now = Instant.now();
    private long hall, seat, second, other;

    @BeforeEach
    void fixture() {
        ADMIN = tokens.issue(db.queryForObject("SELECT id FROM users WHERE email='admin@flashbook.invalid'",Long.class),"ADMIN").accessToken();
        CUSTOMER = tokens.issue(db.queryForObject("SELECT id FROM users WHERE email='customer@flashbook.invalid'",Long.class),"CUSTOMER").accessToken();
        hall = db.queryForObject("""
                INSERT INTO halls(venue_id,name) SELECT id,? FROM venues
                WHERE name='FlashBook Demo' LIMIT 1 RETURNING id
                """, Long.class, "test-" + UUID.randomUUID());
        seat = addSeat(1);
        second = addSeat(2);
        other = db.queryForObject("SELECT min(id) FROM seats WHERE hall_id<>?", Long.class, hall);
    }

    long addSeat(int n) {
        return db.queryForObject("INSERT INTO seats(hall_id,row_label,seat_number) VALUES (?,'A',?) RETURNING id",
                Long.class, hall, n);
    }

    @AfterEach
    void cleanup() {
        http.close();
        // Each test owns a newly allocated hall. Never truncate shared tables.
        String bookings = "SELECT id FROM bookings WHERE event_id IN (SELECT id FROM events WHERE hall_id=?)";
        db.update("DELETE FROM refunds WHERE payment_id IN (SELECT id FROM payments WHERE booking_id IN (" + bookings + "))", hall);
        db.update("DELETE FROM payments WHERE booking_id IN (" + bookings + ")", hall);
        db.update("DELETE FROM booking_seats WHERE booking_id IN (" + bookings + ")", hall);
        db.update("DELETE FROM bookings WHERE id IN (" + bookings + ")", hall);
        db.update("DELETE FROM event_seats WHERE hall_id=?", hall);
        db.update("DELETE FROM pricing_categories WHERE event_id IN (SELECT id FROM events WHERE hall_id=?)", hall);
        db.update("DELETE FROM events WHERE hall_id=?", hall);
        db.update("DELETE FROM seats WHERE hall_id=?", hall);
        db.update("DELETE FROM halls WHERE id=?", hall);
    }

    JsonNode request(String role, String method, String path, String body, int expected) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1" + path))
                .timeout(Duration.ofSeconds(10)).header("Content-Type", "application/json");
        if (role != null) builder.header("Authorization", "Bearer " + role);
        var response = http.send(builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as("%s %s -> %s",method,path,response.body()).isEqualTo(expected);
        JsonNode result = json.readTree(response.body());
        if (expected >= 400) {
            assertThat(response.headers().firstValue("content-type").orElse("")).startsWith("application/problem+json");
            assertThat(result.hasNonNull("traceId")).isTrue();
        }
        return result;
    }

    String draft() {
        return """
                {"name":"Delhi Live","hallId":%d,"salesOpenAt":"%s","salesCloseAt":"%s",
                 "startsAt":"%s","endsAt":"%s"}
                """.formatted(hall, now.minusSeconds(60),now.plusSeconds(3600),
                now.plusSeconds(7200),now.plusSeconds(10800));
    }

    long create() throws Exception {
        return request(ADMIN,"POST",EVENTS,draft(),201).get("eventId").asLong();
    }

    String inventory(long extra) {
        return """
                {"categories":[{"name":"Gold","pricePaise":50000,"seatIds":[%d]},
                               {"name":"Silver","pricePaise":30000,"seatIds":[%d]}]}
                """.formatted(seat,extra);
    }

    long publish() throws Exception {
        long id = create();
        request(ADMIN,"PUT",EVENTS+"/"+id+"/inventory",inventory(second),200);
        request(ADMIN,"PUT",EVENTS+"/"+id+"/publication",null,200);
        return id;
    }

    @Test
    void validatesRolesAndInput() throws Exception {
        request(null,"GET","/events",null,401);
        request(CUSTOMER,"POST",EVENTS,draft(),403);
        request(ADMIN,"POST",EVENTS,draft().replace("Delhi Live"," "),400);
        request(ADMIN,"POST",EVENTS,draft().replace("{","{\"createdBy\":42,"),400);
        var invalid = draft().replace(now.plusSeconds(10800).toString(),now.toString());
        assertThat(request(ADMIN,"POST",EVENTS,invalid,400).get("code").asString()).isEqualTo("INVALID_SCHEDULE");
        request(CUSTOMER,"GET","/events?size=101",null,400);
        request(ADMIN,"GET","/admin/halls",null,200);
        request(ADMIN,"GET","/admin/halls/"+hall+"/seats",null,200);
        request(ADMIN,"PUT","/admin/seats/"+seat+"/condition","{\"status\":1}",400);
    }

    @Test
    void rejectedReplacementPreservesOldInventory() throws Exception {
        long id = create();
        var path = EVENTS+"/"+id;
        request(CUSTOMER,"GET","/events/"+id,null,404);
        request(ADMIN,"PUT",path,draft().replace("Delhi Live","New Name"),200);
        request(ADMIN,"PUT",path+"/publication",null,409);
        request(ADMIN,"PUT",path+"/inventory",inventory(second),200);
        request(ADMIN,"PUT",path+"/inventory",inventory(seat),400);
        request(ADMIN,"PUT",path+"/inventory",inventory(other),400);
        assertThat(request(ADMIN,"GET",path+"/inventory",null,200).get("categories").size()).isEqualTo(2);
        request(ADMIN,"GET",EVENTS+"?status=DRAFT",null,200);
        request(ADMIN,"GET",path,null,200);
    }

    @Test
    void protectsPublishedScheduleAndSeatAvailability() throws Exception {
        long id = publish();
        var path = EVENTS+"/"+id;
        request(ADMIN,"PUT",path+"/publication","{}",400);
        request(ADMIN,"PUT",path+"/cancellation","{\"refund\":false}",400);
        request(ADMIN,"PUT",path+"/publication",null,200);
        request(ADMIN,"PUT",path,draft(),409);
        request(ADMIN,"PUT",path+"/inventory",inventory(second),409);
        var conflicting = create();
        request(ADMIN,"PUT",EVENTS+"/"+conflicting+"/inventory",inventory(second),200);
        var result = request(ADMIN,"PUT",EVENTS+"/"+conflicting+"/publication",null,409);
        assertThat(result.get("code").asString()).isEqualTo("HALL_OVERLAP");
        var page = request(CUSTOMER,"GET","/events?city=Delhi",null,200);
        assertThat(page.get("items").size()).isPositive();
        var seats = "/events/"+id+"/seats";
        var first = request(CUSTOMER,"GET",seats+"?size=1",null,200);
        assertThat(first.get("hasNext").asBoolean()).isTrue();
        assertThat(first.get("items").get(0).get("pricePaise").asLong()).isEqualTo(50000);
        request(ADMIN,"PUT","/admin/seats/"+seat+"/condition","{\"status\":\"UNDER_MAINTENANCE\"}",200);
        assertThat(request(CUSTOMER,"GET",seats+"?availableOnly=true&section=MAIN",null,200)
                .get("items").size()).isEqualTo(1);
    }

    @Test
    void concurrentPublicationsCannotDoubleBookTheHall() throws Exception {
        long first = create();
        long next = create();
        for (long id : new long[]{first, next}) {
            request(ADMIN,"PUT",EVENTS+"/"+id+"/inventory",inventory(second),200);
        }
        var ready = new CyclicBarrier(2);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var a = pool.submit(() -> publishAtBarrier(first, ready));
            var b = pool.submit(() -> publishAtBarrier(next, ready));
            assertThat(java.util.List.of(a.get(), b.get())).containsExactlyInAnyOrder(200,409);
        }
        assertThat(db.queryForObject("SELECT count(*) FROM events WHERE hall_id=? AND status='PUBLISHED'",
                Integer.class,hall)).isEqualTo(1);
    }

    private int publishAtBarrier(long id, CyclicBarrier ready) throws Exception {
        var url = URI.create("http://127.0.0.1:" + port + "/api/v1/admin/events/" + id + "/publication");
        var req = HttpRequest.newBuilder(url).header("Authorization", "Bearer " + ADMIN)
                .timeout(Duration.ofSeconds(10)).PUT(HttpRequest.BodyPublishers.noBody()).build();
        ready.await(5, TimeUnit.SECONDS);
        return http.send(req, HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    @Test
    void expiredClaimsAreAvailableAndMaintenanceClosesAnEntireUnpaidGroup() throws Exception {
        long event = publish();
        long hold = db.queryForObject("""
                INSERT INTO bookings(customer_id,event_id,total_paise,expires_at,created_at)
                SELECT id,?,80000,now()+interval '3 minutes',now()-interval '2 minutes' FROM users
                WHERE email='customer@flashbook.invalid' RETURNING id
                """,Long.class,event);
        db.update("INSERT INTO booking_seats VALUES(?,?,?,50000,NULL),(?,?,?,30000,NULL)",
                hold,event,seat,hold,event,second);
        var path = "/events/"+event+"/seats?availableOnly=true";
        assertThat(request(CUSTOMER,"GET",path,null,200).get("items").size()).isZero();
        db.update("UPDATE bookings SET expires_at=now() WHERE id=?",hold);
        assertThat(request(CUSTOMER,"GET",path,null,200).get("items").size()).isEqualTo(2);
        db.update("UPDATE bookings SET expires_at=now()+interval '3 minutes' WHERE id=?",hold);
        request(ADMIN,"PUT","/admin/seats/"+seat+"/condition","{\"status\":\"UNDER_MAINTENANCE\"}",200);
        assertThat(db.queryForObject("SELECT count(*) FROM booking_seats WHERE booking_id=? AND released_at IS NULL",
                Integer.class,hold)).isZero();
        assertThat(request(CUSTOMER,"GET",path,null,200).get("items").size()).isEqualTo(1);
    }

    @Test
    void cancellationReleasesPaidSeatAndQueuesOneRefund() throws Exception {
        long id = publish();
        long booking = db.queryForObject("""
                INSERT INTO bookings(customer_id,event_id,total_paise,expires_at)
                SELECT id,?,50000,now()+interval '5 minutes' FROM users
                WHERE email='customer@flashbook.invalid' RETURNING id
                """,Long.class,id);
        db.update("INSERT INTO booking_seats VALUES(?,?,?,50000,NULL)",booking,id,seat);
        db.update("UPDATE bookings SET status='CONFIRMED',confirmed_at=clock_timestamp() WHERE id=?",booking);
        db.update("""
                INSERT INTO payments(booking_id,amount_paise,attempt_ref,status,provider_ref,resolved_at)
                VALUES(?,50000,gen_random_uuid(),'SUCCEEDED',gen_random_uuid()::text,now())
                """,booking);
        var offers = request(CUSTOMER,"GET","/events/"+id+"/seats?availableOnly=true",null,200);
        assertThat(offers.get("items").size()).isEqualTo(1);
        request(ADMIN,"PUT","/admin/seats/"+seat+"/condition","{\"status\":\"RETIRED\"}",200);
        assertThat(request(ADMIN,"GET","/admin/seat-reviews",null,200).get("items").size()).isPositive();
        for (int i=0;i<2;i++) request(ADMIN,"PUT",EVENTS+"/"+id+"/cancellation",null,200);
        request(CUSTOMER,"GET","/events/"+id,null,404);
        assertThat(db.queryForObject("""
                SELECT count(*) FROM refunds r JOIN payments p ON r.payment_id=p.id
                WHERE p.booking_id=? AND r.status='PENDING'
                """,Integer.class,booking)).isEqualTo(1);
        assertThat(db.queryForObject("SELECT released_at IS NOT NULL FROM booking_seats WHERE booking_id=?",
                Boolean.class,booking)).isTrue();
    }
}
