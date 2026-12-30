-- Run after V1 on a disposable database. All fixture rows roll back.
BEGIN;
CREATE FUNCTION pg_temp.expect_error(label text, expected text, stmt text)
RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    BEGIN
        EXECUTE stmt;
    EXCEPTION WHEN OTHERS THEN
        IF SQLSTATE <> expected THEN RAISE; END IF;
        RAISE NOTICE 'PASS % (%)', label, SQLSTATE;
        RETURN;
    END;
    RAISE EXCEPTION 'Expected % for % but statement succeeded', expected, label;
END;
$$;

DO $test$
DECLARE
    admin_id bigint; u bigint; v bigint; h bigint; h2 bigint; s bigint; s2 bigint; other bigint;
    e bigint; e2 bigint; cat bigint; cat2 bigint; b bigint; b2 bigint; pay bigint;
    t timestamptz := clock_timestamp();
BEGIN
    INSERT INTO users(email,password_hash,role) VALUES ('owner@example.invalid','disabled','ADMIN') RETURNING id INTO admin_id;
    INSERT INTO users(email,password_hash,role) VALUES ('fixture@example.invalid','disabled','CUSTOMER') RETURNING id INTO u;
    INSERT INTO venues(name,address,city,country,timezone) VALUES ('Test','Road','Delhi','IN','Asia/Kolkata') RETURNING id INTO v;
    INSERT INTO halls(venue_id,name) VALUES (v,'One') RETURNING id INTO h;
    INSERT INTO halls(venue_id,name) VALUES (v,'Two') RETURNING id INTO h2;
    INSERT INTO seats(hall_id,row_label,seat_number) VALUES(h,'A',1) RETURNING id INTO s;
    INSERT INTO seats(hall_id,row_label,seat_number) VALUES(h,'A',2) RETURNING id INTO s2;
    INSERT INTO seats(hall_id,row_label,seat_number) VALUES(h2,'A',1) RETURNING id INTO other;
    PERFORM pg_temp.expect_error('duplicate physical seat','23505',
        format('INSERT INTO seats(hall_id,row_label,seat_number) VALUES(%s,''A'',1)',h));

    INSERT INTO events(hall_id,created_by,name,sales_open_at,sales_close_at,starts_at,ends_at,status)
        VALUES(h,admin_id,'Early',t,t+interval '1 day',t+interval '1 day',t+interval '2 days','PUBLISHED') RETURNING id INTO e;
    INSERT INTO events(hall_id,created_by,name,sales_open_at,sales_close_at,starts_at,ends_at,status)
        VALUES(h,admin_id,'Late',t,t+interval '1 day',t+interval '2 days',t+interval '3 days','PUBLISHED') RETURNING id INTO e2;
    PERFORM pg_temp.expect_error('overlapping shows','23P01',
        format('UPDATE events SET starts_at=starts_at-interval ''1 minute'' WHERE id=%s',e2));
    PERFORM pg_temp.expect_error('invalid time order','23514',
        format('UPDATE events SET ends_at=starts_at WHERE id=%s',e2));
    INSERT INTO pricing_categories(event_id,name,price_paise) VALUES(e,'Gold',50000) RETURNING id INTO cat;
    INSERT INTO pricing_categories(event_id,name,price_paise) VALUES(e2,'Gold',65000) RETURNING id INTO cat2;
    INSERT INTO event_seats(event_id,seat_id,hall_id,category_id) VALUES(e,s,h,cat),(e2,s,h,cat2);
    PERFORM pg_temp.expect_error('wrong hall','23503',
        format('INSERT INTO event_seats VALUES(%s,%s,%s,%s)',e,other,h,cat));
    PERFORM pg_temp.expect_error('wrong pricing category','23503',
        format('INSERT INTO event_seats VALUES(%s,%s,%s,%s)',e,s2,h,cat2));
    PERFORM pg_temp.expect_error('duplicate inventory','23505',
        format('INSERT INTO event_seats VALUES(%s,%s,%s,%s)',e,s,h,cat));

    INSERT INTO bookings(customer_id,event_id,total_paise,expires_at) VALUES(u,e,50000,t+interval '5 minutes') RETURNING id INTO b;
    INSERT INTO bookings(customer_id,event_id,total_paise,expires_at) VALUES(u,e,50000,t+interval '5 minutes') RETURNING id INTO b2;
    INSERT INTO booking_seats VALUES(b,e,s,50000,NULL);
    PERFORM pg_temp.expect_error('cross-event booking','23503',
        format('INSERT INTO booking_seats VALUES(%s,%s,%s,65000,NULL)',b2,e2,s));
    PERFORM pg_temp.expect_error('second live claim','23505',
        format('INSERT INTO booking_seats VALUES(%s,%s,%s,50000,NULL)',b2,e,s));
    PERFORM pg_temp.expect_error('wrong charge amount','23503',
        format('INSERT INTO payments(booking_id,amount_paise,attempt_ref) VALUES(%s,1,gen_random_uuid())',b));
    INSERT INTO payments(booking_id,amount_paise,attempt_ref) VALUES(b,50000,gen_random_uuid()) RETURNING id INTO pay;
    PERFORM pg_temp.expect_error('refund before success','23514',
        format('INSERT INTO refunds(payment_id,refund_ref,reason) VALUES(%s,gen_random_uuid(),''ADMIN'')',pay));
    UPDATE payments SET status='SUCCEEDED',resolved_at=clock_timestamp(),provider_ref='fixture-charge' WHERE id=pay;
    UPDATE bookings SET status='CONFIRMED',confirmed_at=clock_timestamp() WHERE id=b;
    PERFORM pg_temp.expect_error('second charge','23505',
        format('INSERT INTO payments(booking_id,amount_paise,attempt_ref) VALUES(%s,50000,gen_random_uuid())',b));
    UPDATE bookings SET status='CANCELLED',closed_at=clock_timestamp() WHERE id=b;
    INSERT INTO refunds(payment_id,refund_ref,reason) VALUES(pay,gen_random_uuid(),'CUSTOMER');
    PERFORM pg_temp.expect_error('duplicate refund','23505',
        format('INSERT INTO refunds(payment_id,refund_ref,reason) VALUES(%s,gen_random_uuid(),''CUSTOMER'')',pay));
    PERFORM pg_temp.expect_error('closed hold cannot acquire seats','23514',
        format('INSERT INTO booking_seats VALUES(%s,%s,%s,50000,NULL)',b,e,s));
    INSERT INTO booking_seats VALUES(b2,e,s,50000,NULL);
    IF (SELECT count(*) FROM booking_seats WHERE event_id=e AND seat_id=s) <> 2 OR
       (SELECT count(*) FROM booking_seats WHERE event_id=e AND seat_id=s AND released_at IS NULL) <> 1
       THEN RAISE EXCEPTION 'Resale lost history or duplicated a claim'; END IF;
    RAISE NOTICE 'PASS cancellation, history and resale';
    INSERT INTO idempotency_keys(user_id,operation,request_key,request_fingerprint) VALUES(u,'PAY','retry','payload');
    PERFORM pg_temp.expect_error('duplicate operation key','23505',
        format('INSERT INTO idempotency_keys(user_id,operation,request_key,request_fingerprint) VALUES(%s,''PAY'',''retry'',''payload'')',u));
END;
$test$;
ROLLBACK;
