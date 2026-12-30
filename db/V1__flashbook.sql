-- PostgreSQL. Run once in an empty database as a role allowed to install btree_gist.
-- INR amounts are integer paise. All timestamps are instants.
CREATE EXTENSION IF NOT EXISTS btree_gist;

CREATE TABLE users (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    email text NOT NULL CHECK (email = btrim(email) AND email <> ''),
    password_hash text NOT NULL,
    role text NOT NULL CHECK (role IN ('ADMIN','CUSTOMER')),
    blocked_at timestamptz,
    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX users_email_ci ON users (lower(email));

CREATE TABLE venues (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    name text NOT NULL,
    address text NOT NULL,
    city text NOT NULL,
    state text,
    country text NOT NULL,
    timezone text NOT NULL, -- IANA zone, validated by the service
    status text NOT NULL DEFAULT 'ACTIVE'
        CHECK (status IN ('ACTIVE','INACTIVE','UNDER_MAINTENANCE'))
);

CREATE TABLE halls (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    venue_id bigint NOT NULL REFERENCES venues,
    name text NOT NULL,
    UNIQUE (venue_id, name)
);

CREATE TABLE seats (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    hall_id bigint NOT NULL REFERENCES halls,
    section_label text NOT NULL DEFAULT 'MAIN' CHECK (btrim(section_label) <> ''),
    row_label text NOT NULL CHECK (btrim(row_label) <> ''),
    seat_number integer NOT NULL CHECK (seat_number > 0),
    seat_type text NOT NULL DEFAULT 'STANDARD'
        CHECK (seat_type IN ('STANDARD','RECLINER','WHEELCHAIR_SPACE','COMPANION')),
    status text NOT NULL DEFAULT 'ACTIVE'
        CHECK (status IN ('ACTIVE','UNDER_MAINTENANCE','RETIRED')),
    UNIQUE (hall_id, section_label, row_label, seat_number),
    UNIQUE (hall_id, id)
);

CREATE TABLE events (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    hall_id bigint NOT NULL REFERENCES halls,
    created_by bigint NOT NULL REFERENCES users,
    name text NOT NULL CHECK (btrim(name) <> ''),
    description text,
    sales_open_at timestamptz NOT NULL,
    sales_close_at timestamptz NOT NULL,
    starts_at timestamptz NOT NULL,
    ends_at timestamptz NOT NULL,
    status text NOT NULL DEFAULT 'DRAFT' CHECK (status IN ('DRAFT','PUBLISHED','CANCELLED')),
    created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (hall_id, id),
    CHECK (sales_open_at < sales_close_at AND sales_close_at <= starts_at AND starts_at < ends_at),
    CONSTRAINT one_show_per_hall EXCLUDE USING gist (
        hall_id WITH =, tstzrange(starts_at, ends_at, '[)') WITH &&
    ) WHERE (status = 'PUBLISHED')
);
CREATE INDEX event_calendar ON events (starts_at, id) WHERE status = 'PUBLISHED';

CREATE TABLE pricing_categories (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    event_id bigint NOT NULL REFERENCES events,
    name text NOT NULL,
    price_paise bigint NOT NULL CHECK (price_paise > 0),
    UNIQUE (event_id, name),
    UNIQUE (event_id, id)
);

-- The same hall_id must satisfy both foreign keys. A category belongs to this event.
CREATE TABLE event_seats (
    event_id bigint NOT NULL,
    seat_id bigint NOT NULL,
    hall_id bigint NOT NULL,
    category_id bigint NOT NULL,
    is_blocked boolean NOT NULL DEFAULT false,
    version bigint NOT NULL DEFAULT 0,
    PRIMARY KEY (event_id, seat_id),
    FOREIGN KEY (hall_id, event_id) REFERENCES events (hall_id, id),
    FOREIGN KEY (hall_id, seat_id) REFERENCES seats (hall_id, id),
    FOREIGN KEY (event_id, category_id) REFERENCES pricing_categories (event_id, id)
);
CREATE INDEX inventory_by_seat ON event_seats (seat_id, event_id);

-- A hold becomes a booking in place. Its original deadline stays for audit.
CREATE TABLE bookings (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    customer_id bigint NOT NULL REFERENCES users,
    event_id bigint NOT NULL REFERENCES events,
    status text NOT NULL DEFAULT 'HELD'
        CHECK (status IN ('HELD','CONFIRMED','CANCELLED','EXPIRED','DECLINED')),
    total_paise bigint NOT NULL CHECK (total_paise > 0),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    expires_at timestamptz NOT NULL,
    confirmed_at timestamptz,
    closed_at timestamptz,
    close_reason text,
    UNIQUE (event_id, id),
    UNIQUE (id, total_paise),
    CHECK (expires_at > created_at),
    CHECK (confirmed_at IS NULL OR (confirmed_at >= created_at AND confirmed_at < expires_at)),
    CHECK (closed_at IS NULL OR closed_at >= coalesce(confirmed_at, created_at)),
    CHECK ((status IN ('CANCELLED','EXPIRED','DECLINED')) = (closed_at IS NOT NULL)),
    CHECK (status = 'CANCELLED' OR (status = 'CONFIRMED') = (confirmed_at IS NOT NULL))
);
CREATE INDEX customer_history ON bookings (customer_id, created_at DESC, id DESC);
CREATE INDEX due_holds ON bookings (expires_at, id) WHERE status = 'HELD';

CREATE TABLE booking_seats (
    booking_id bigint NOT NULL,
    event_id bigint NOT NULL,
    seat_id bigint NOT NULL,
    price_paise bigint NOT NULL CHECK (price_paise > 0),
    released_at timestamptz,
    PRIMARY KEY (booking_id, seat_id),
    FOREIGN KEY (event_id, booking_id) REFERENCES bookings (event_id, id),
    FOREIGN KEY (event_id, seat_id) REFERENCES event_seats (event_id, seat_id)
);
-- One unreleased claim, even across different bookings. Released rows stay queryable.
CREATE UNIQUE INDEX one_claim_per_show_seat ON booking_seats (event_id, seat_id)
    WHERE released_at IS NULL;

-- Serialize a new line against closure of its own booking.
CREATE FUNCTION require_open_hold() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    deadline timestamptz;
BEGIN
    SELECT expires_at INTO deadline FROM bookings
    WHERE id = NEW.booking_id AND status = 'HELD' FOR UPDATE;
    IF deadline IS NULL OR deadline <= clock_timestamp() OR NEW.released_at IS NOT NULL THEN
        RAISE EXCEPTION 'Booking % needs a live hold', NEW.booking_id USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER check_hold BEFORE INSERT ON booking_seats
    FOR EACH ROW EXECUTE FUNCTION require_open_hold();

CREATE FUNCTION release_booking_seats() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    UPDATE booking_seats SET released_at = NEW.closed_at
    WHERE booking_id = NEW.id AND released_at IS NULL;
    RETURN NEW;
END;
$$;
CREATE TRIGGER release_whole_group AFTER UPDATE OF closed_at ON bookings
    FOR EACH ROW WHEN (OLD.closed_at IS NULL AND NEW.closed_at IS NOT NULL)
    EXECUTE FUNCTION release_booking_seats();

CREATE TABLE payments (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    booking_id bigint NOT NULL,
    amount_paise bigint NOT NULL,
    attempt_ref uuid NOT NULL UNIQUE,
    provider_ref text UNIQUE,
    status text NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING','SUCCEEDED','FAILED')),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    resolved_at timestamptz,
    FOREIGN KEY (booking_id, amount_paise) REFERENCES bookings (id, total_paise),
    CHECK ((status = 'PENDING') = (resolved_at IS NULL)),
    CHECK (status <> 'SUCCEEDED' OR provider_ref IS NOT NULL)
);
CREATE UNIQUE INDEX one_open_or_paid_attempt ON payments (booking_id)
    WHERE status IN ('PENDING','SUCCEEDED');
CREATE INDEX unresolved_charges ON payments (created_at) WHERE status = 'PENDING';

-- Full refunds only. Amount is inherited from the successful payment.
CREATE TABLE refunds (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    payment_id bigint NOT NULL UNIQUE REFERENCES payments,
    refund_ref uuid NOT NULL UNIQUE,
    reason text NOT NULL CHECK (reason IN ('CUSTOMER','EVENT','LATE_PAYMENT','ADMIN')),
    status text NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING','SUCCEEDED','FAILED')),
    attempts integer NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    provider_ref text UNIQUE,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    last_attempt_at timestamptz,
    completed_at timestamptz,
    CHECK ((status = 'SUCCEEDED') = (completed_at IS NOT NULL)),
    CHECK (status <> 'SUCCEEDED' OR provider_ref IS NOT NULL)
);
CREATE INDEX outstanding_refunds ON refunds (created_at) WHERE status <> 'SUCCEEDED';

CREATE FUNCTION require_paid_charge() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (SELECT FROM payments WHERE id = NEW.payment_id AND status = 'SUCCEEDED') THEN
        RAISE EXCEPTION 'Refund needs a successful charge' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER check_refund BEFORE INSERT OR UPDATE OF payment_id ON refunds
    FOR EACH ROW EXECUTE FUNCTION require_paid_charge();

CREATE TABLE idempotency_keys (
    user_id bigint NOT NULL REFERENCES users,
    operation text NOT NULL CHECK (operation IN ('HOLD','PAY','CANCEL')),
    request_key varchar(128) NOT NULL CHECK (btrim(request_key) <> ''),
    request_fingerprint text NOT NULL,
    response_code smallint CHECK (response_code BETWEEN 100 AND 599),
    response_body jsonb,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (user_id, operation, request_key),
    CHECK ((response_code IS NULL) = (response_body IS NULL))
);

-- Test gateway's private ledger. Commit separately from the booking service.
-- Deliberately no FK to the application, so an independent result can survive a crash.
CREATE TABLE simulator_operations (
    kind text NOT NULL CHECK (kind IN ('CHARGE','REFUND')),
    operation_ref uuid NOT NULL,
    provider_ref text NOT NULL UNIQUE,
    original_charge_ref text,
    amount_paise bigint NOT NULL CHECK (amount_paise > 0),
    outcome text NOT NULL CHECK (outcome IN ('PENDING','SUCCEEDED','FAILED')),
    recorded_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (kind, operation_ref),
    CHECK ((kind = 'REFUND') = (original_charge_ref IS NOT NULL))
);
CREATE UNIQUE INDEX simulator_one_refund ON simulator_operations (original_charge_ref)
    WHERE kind = 'REFUND' AND outcome = 'SUCCEEDED';
