-- A restart can resume pending work after the short lease expires.
ALTER TABLE payments ADD COLUMN next_check_at timestamptz NOT NULL DEFAULT now();
ALTER TABLE refunds ADD COLUMN next_check_at timestamptz NOT NULL DEFAULT now();
CREATE INDEX charges_ready ON payments(next_check_at,id) WHERE status='PENDING';
CREATE INDEX refunds_ready ON refunds(next_check_at,id) WHERE status<>'SUCCEEDED';
