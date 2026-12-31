package com.flashbook.catalog;

import com.flashbook.booking.HoldExpiry;
import com.flashbook.billing.BillingWorker;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import com.flashbook.identity.Tokens;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.support.TransactionTemplate;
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
                "DEMO_ADMIN_PASSWORD=admin-integration", "DEMO_CUSTOMER_PASSWORD=customer-integration",
                "flashbook.billing.automatic=false",
                "flashbook.booking.sweep-ms=3600000"})
@ActiveProfiles("demo")
@EnabledIfEnvironmentVariable(named = "FLASHBOOK_TEST_DB_URL", matches = "jdbc:postgresql:.*")
class BookingHttpTest {
    @Autowired Tokens tokens;
    private final List<String> customerTokens = new ArrayList<>();
    private String adminToken;
    @Autowired JdbcTemplate db;
    @Autowired ObjectMapper json;
    @Autowired HoldExpiry expiry;
    @Autowired BillingWorker billing;
    @Value("${local.server.port}") int port;
    @Value("${flashbook.booking.strategy:PESSIMISTIC}") String strategy;
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    private final String run = UUID.randomUUID().toString();
    private long hall, event, a, b, c;
    private final List<Long> customers = new ArrayList<>();

    private String token(int index) {
        return customerTokens.get(index);
    }

    private void users(int count) {
        int start = customers.size();
        var ids = db.queryForList("""
                INSERT INTO users(email,password_hash,role)
                SELECT ? || n || '@example.invalid','disabled','CUSTOMER'
                FROM generate_series(?,?) n RETURNING id
                """,Long.class,run,start,count-1);
        for (Long id : ids) {
            customerTokens.add("Bearer " + tokens.issue(id, "CUSTOMER").accessToken());
            customers.add(id);
        }
    }

    @BeforeEach
    void fixture() {
        long admin = db.queryForObject("SELECT id FROM users WHERE email='admin@flashbook.invalid'", Long.class);
        adminToken = "Bearer " + tokens.issue(admin, "ADMIN").accessToken();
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
        String bookings = "SELECT id FROM bookings WHERE event_id=?";
        db.update("""
                DELETE FROM simulator_operations WHERE operation_ref IN (
                    SELECT attempt_ref FROM payments WHERE booking_id IN (SELECT id FROM bookings WHERE event_id=?)
                    UNION SELECT refund_ref FROM refunds r JOIN payments p ON p.id=r.payment_id
                    JOIN bookings b ON b.id=p.booking_id WHERE b.event_id=?)
                """,event,event);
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
        if (user!=-1) req.header("Authorization",user==-2 ? adminToken : token(user));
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
        for (int i=0;i<results.size();i++) {
            if (results.get(i).status != 201) continue;
            long id=results.get(i).body.get("bookingId").asLong();
            call(i,"/"+id+"/payments","winner","").expect(202);
            billing.tick();
            assertThat(call(i,"/"+id,null,null).expect(200).get("status").asString()).isEqualTo("CONFIRMED");
        }
        assertThat(count("SELECT count(*) FROM payments p JOIN bookings b ON b.id=p.booking_id WHERE b.event_id=? AND p.status='SUCCEEDED'")).isOne();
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
        call(0,"/"+id+"/payments","paid","").expect(202);
        billing.tick();
        var path="/"+id+"/cancellations";
        var receipt=call(0,path,"cancel","").expect(200);
        assertThat(receipt.get("status").asString()).isEqualTo("CANCELLED");
        assertThat(receipt.get("refunds").get(0).get("amountPaise").asLong()).isEqualTo(100000);
        assertThat(call(0,path,"cancel","").expect(200)).isEqualTo(receipt);
        assertThat(count("SELECT count(*) FROM refunds r JOIN payments p ON p.id=r.payment_id JOIN bookings b ON b.id=p.booking_id WHERE b.event_id=?")).isOne();
        billing.tick();
        assertThat(call(0,"/"+id,null,null).expect(200).get("refunds").get(0).get("status").asString()).isEqualTo("SUCCEEDED");
        hold(1,"resold",b,a).expect(201);
    }

    private void gatewayRecord(long id, String state) {
        // Independent commit, as if the process stopped after the provider answered.
        db.update("""
                INSERT INTO simulator_operations(kind,operation_ref,provider_ref,amount_paise,outcome)
                SELECT 'CHARGE',attempt_ref,gen_random_uuid()::text,amount_paise,?
                FROM payments WHERE booking_id=?
                """,state,id);
    }

    @Test
    void simultaneousPaymentRetriesAndRecoveryShareOneCharge() throws Exception {
        long id=hold(0,"hold",a).expect(201).get("bookingId").asLong();
        String path="/"+id+"/payments";
        call(1,path,"wrong-owner","").expect(404);
        call(0,path,null,"").expect(400);
        call(0,path,"changed","{\"amountPaise\":1}").expect(400);
        var attempts=race(8,i -> call(0,path,"same-pay",""));
        var receipt=attempts.getFirst().expect(202);
        assertThat(receipt.get("amountPaise").asLong()).isEqualTo(50000);
        assertThat(receipt.get("status").asString()).isEqualTo("PENDING");
        for (Result r:attempts) assertThat(r.expect(202)).isEqualTo(receipt);
        call(0,path,"different","").expect(409);
        call(0,"/"+(id+1)+"/payments","same-pay","").expect(409);
        gatewayRecord(id,"SUCCEEDED");
        billing.tick();
        billing.tick();
        assertThat(call(0,path,"same-pay","").expect(202)).isEqualTo(receipt);
        assertThat(call(0,"/"+id,null,null).expect(200).get("status").asString()).isEqualTo("CONFIRMED");
        assertThat(db.queryForObject("""
                SELECT count(*) FROM payments p JOIN simulator_operations o ON p.attempt_ref=o.operation_ref
                WHERE p.booking_id=? AND p.provider_ref=o.provider_ref
                """,Integer.class,id)).isOne();
    }

    @Test
    void pendingChargeResolvedAfterResaleIsRefundedOnce() throws Exception {
        long id=hold(0,"hold",a).expect(201).get("bookingId").asLong();
        call(0,"/"+id+"/payments","pay","").expect(202);
        gatewayRecord(id,"PENDING");
        billing.tick();
        assertThat(call(0,"/"+id,null,null).expect(200).get("payments").get(0)
                .get("status").asString()).isEqualTo("PENDING");
        db.update("UPDATE bookings SET created_at=now()-interval '5 minutes', expires_at=now() WHERE id=?",id);
        long replacement=hold(1,"new",a).expect(201).get("bookingId").asLong();
        db.update("UPDATE simulator_operations SET outcome='SUCCEEDED' WHERE operation_ref=(SELECT attempt_ref FROM payments WHERE booking_id=?)",id);
        db.update("UPDATE payments SET next_check_at=now() WHERE booking_id=?",id);
        billing.tick();
        billing.tick();
        var old=call(0,"/"+id,null,null).expect(200);
        assertThat(old.get("status").asString()).isEqualTo("EXPIRED");
        assertThat(old.get("refunds").size()).isOne();
        assertThat(old.get("refunds").get(0).get("status").asString()).isEqualTo("SUCCEEDED");
        assertThat(old.get("refunds").get(0).get("reason").asString()).isEqualTo("LATE_PAYMENT");
        assertThat(call(1,"/"+replacement,null,null).expect(200).get("status").asString()).isEqualTo("HELD");
    }

    @Test
    void declineReleasesTheWholeGroupAndExpiredHoldsCannotPay() throws Exception {
        long id=hold(0,"hold",a,b).expect(201).get("bookingId").asLong();
        call(0,"/"+id+"/payments","pay","").expect(202);
        gatewayRecord(id,"FAILED");
        billing.tick();
        var declined=call(0,"/"+id,null,null).expect(200);
        assertThat(declined.get("status").asString()).isEqualTo("DECLINED");
        assertThat(declined.get("refunds").size()).isZero();
        long next=hold(1,"new",a,b).expect(201).get("bookingId").asLong();
        db.update("UPDATE bookings SET created_at=now()-interval '5 minutes',expires_at=now() WHERE id=?",next);
        call(1,"/"+next+"/payments","too-late","").expect(410);
    }

    private Result account(String method, String path, String auth, String payload) throws Exception {
        var builder=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+"/api/v1/"+path))
                .header("Content-Type","application/json").timeout(Duration.ofSeconds(10));
        if (auth!=null) builder.header("Authorization",auth);
        builder.method(method,payload==null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(payload));
        var response=http.send(builder.build(),HttpResponse.BodyHandlers.ofString());
        return new Result(response.statusCode(),json.readTree(response.body()));
    }

    @Test
    void cancellingWhilePaymentCommitsStillQueuesOneRefund(@Autowired TransactionTemplate tx) throws Exception {
        long id = hold(0,"race-hold",a).expect(201).get("bookingId").asLong();
        call(0,"/"+id+"/payments","race-pay","").expect(202);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<Result> cancellation = tx.execute(status -> {
                // Delay settlement commit until the cancellation statement is waiting on our row.
                billing.tick();
                assertThat(db.queryForObject("SELECT status FROM bookings WHERE id=?",String.class,id))
                        .isEqualTo("CONFIRMED");
                var waiting = executor.submit(() -> account("PUT","admin/events/"+event+"/cancellation",adminToken,""));
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
                while (!db.queryForObject("""
                        SELECT EXISTS (SELECT FROM pg_stat_activity
                        WHERE datname=current_database() AND pg_backend_pid()=ANY(pg_blocking_pids(pid)))
                        """, Boolean.class)) {
                    if (waiting.isDone() || System.nanoTime() >= deadline) {
                        throw new AssertionError("Cancellation did not wait for settlement");
                    }
                    java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20));
                }
                return waiting;
            });
            cancellation.get(10,TimeUnit.SECONDS).expect(200);
        }
        var booking = call(0,"/"+id,null,null).expect(200);
        assertThat(booking.path("status").asString()).isEqualTo("CANCELLED");
        assertThat(booking.path("refunds").size()).isOne();
        assertThat(booking.path("refunds").get(0).path("reason").asString()).isEqualTo("EVENT");
        billing.tick();
        assertThat(call(0,"/"+id,null,null).expect(200).path("refunds").get(0).path("status").asString())
                .isEqualTo("SUCCEEDED");
    }

    @Test
    void malformedPurchaseCommandsLeaveStateAndKeysUntouched() throws Exception {
        call(0,"","hold","{\"eventId\":"+event+",\"seatIds\":["+a+".5]}").expect(400);
        call(0,"","hold","{\"eventId\":"+event+",\"seatIds\":[\""+a+"\"]}").expect(400);
        call(0,"","hold","{\"eventId\":"+event+",\"seatIds\":["+a+"],\"seatIds\":["+b+"]}").expect(400);
        long id = hold(0,"hold",a,b).expect(201).get("bookingId").asLong();
        call(0,"/"+id+"/payments","pay","").expect(202);
        billing.tick();
        String path = "/"+id+"/cancellations";
        call(0,path,"cancel","{\"seatIds\":["+a+"]}").expect(400);
        assertThat(call(0,"/"+id,null,null).expect(200).get("status").asString()).isEqualTo("CONFIRMED");
        call(0,path,"cancel","").expect(200);
    }

    @Test
    void cancelledShowRetriesFailedRefundWithoutReopeningTicket() throws Exception {
        long id=hold(0,"reservation",a).expect(201).get("bookingId").asLong();
        call(0,"/"+id+"/payments","pay","").expect(202);
        billing.tick();
        for (int i=0;i<2;i++) account("PUT","admin/events/"+event+"/cancellation",adminToken,"").expect(200);
        db.update("""
                INSERT INTO simulator_operations(kind,operation_ref,provider_ref,original_charge_ref,amount_paise,outcome)
                SELECT 'REFUND',r.refund_ref,gen_random_uuid()::text,p.provider_ref,p.amount_paise,'FAILED'
                FROM refunds r JOIN payments p ON p.id=r.payment_id WHERE p.booking_id=?
                """,id);
        billing.tick();
        var first=call(0,"/"+id,null,null).expect(200);
        assertThat(first.get("status").asString()).isEqualTo("CANCELLED");
        assertThat(first.get("refunds").get(0).get("status").asString()).isEqualTo("FAILED");
        db.update("UPDATE refunds SET next_check_at=now() WHERE payment_id IN (SELECT id FROM payments WHERE booking_id=?)",id);
        billing.tick();
        var after=call(0,"/"+id,null,null).expect(200);
        assertThat(after.get("refunds").size()).isOne();
        assertThat(after.get("refunds").get(0).get("status").asString()).isEqualTo("SUCCEEDED");
        assertThat(after.get("refunds").get(0).get("refundId")).isEqualTo(first.get("refunds").get(0).get("refundId"));
    }

    @Test
    void loginValidatesPasswordAndJwtAndEnforcesRoles() throws Exception {
        String login="{\"email\":\"admin@flashbook.invalid\",\"password\":\"admin-integration\"}";
        account("POST","auth/login",null,login.replace("admin-integration","wrong")).expect(401);
        var session=account("POST","auth/login",null,login).expect(200);
        assertThat(session.get("role").asString()).isEqualTo("ADMIN");
        String bearer="Bearer "+session.get("accessToken").asString();
        account("GET","admin/customers",bearer,null).expect(200);
        account("GET","admin/customers",bearer+"broken",null).expect(401);
        account("GET","admin/customers","Bearer test-admin",null).expect(401);
        account("GET","admin/customers",token(0),null).expect(403);
        account("GET","bookings",bearer,null).expect(403);
    }

    @Test
    void blockRevokesBuyingWithExistingJwtButPreservesPurchasedTickets() throws Exception {
        long customer=customers.getFirst();
        String path="admin/customers/"+customer+"/block";
        account("PUT",path,adminToken,"{\"blocked\":1}").expect(400);
        long paid=hold(0,"paid",a).expect(201).get("bookingId").asLong();
        call(0,"/"+paid+"/payments","pay","").expect(202);
        billing.tick();
        long unpaid=hold(0,"unpaid",b).expect(201).get("bookingId").asLong();
        account("PUT",path,adminToken,"{\"blocked\":true}").expect(200);
        hold(0,"blocked",c).expect(403);
        call(0,"/"+unpaid+"/payments","cannot","").expect(403);
        assertThat(call(0,"/"+unpaid,null,null).expect(200).get("status").asString()).isEqualTo("CANCELLED");
        assertThat(call(0,"/"+paid,null,null).expect(200).get("status").asString()).isEqualTo("CONFIRMED");
        call(0,"/"+paid+"/cancellations","cancel","").expect(200);
        account("PUT",path,adminToken,"{\"blocked\":false}").expect(200);
        hold(0,"unblocked",c).expect(201);
    }
}
