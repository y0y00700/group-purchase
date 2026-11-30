CREATE TABLE app.payment_attempts (
    payment_attempt_id uuid PRIMARY KEY,
    group_purchase_id uuid NOT NULL,
    participation_id uuid NOT NULL,
    amount bigint CHECK (amount > 0),
    currency text CHECK (currency = 'KRW'),
    approval_deadline timestamptz(6),
    stop_requested boolean NOT NULL DEFAULT false,
    result text CHECK (result IN ('UNKNOWN','APPROVED','DECLINED','STOPPED_BEFORE_APPROVAL')),
    pg_operation_id uuid,
    approved_at timestamptz(6),
    failure_code text,
    correlation_id uuid NOT NULL,
    causation_id uuid NOT NULL,
    created_at timestamptz(6) NOT NULL DEFAULT clock_timestamp(),
    CHECK ((amount IS NULL AND currency IS NULL AND approval_deadline IS NULL)
        OR (amount IS NOT NULL AND currency IS NOT NULL AND approval_deadline IS NOT NULL)),
    CHECK ((result = 'APPROVED' AND pg_operation_id IS NOT NULL AND approved_at IS NOT NULL)
        OR (result IS DISTINCT FROM 'APPROVED' AND approved_at IS NULL))
);
CREATE TABLE app.payment_refunds (
    refund_id uuid PRIMARY KEY,
    payment_attempt_id uuid NOT NULL UNIQUE REFERENCES app.payment_attempts,
    amount bigint NOT NULL CHECK (amount > 0),
    currency text NOT NULL CHECK (currency = 'KRW'),
    result text CHECK (result IN ('UNKNOWN','REFUNDED')),
    pg_operation_id uuid,
    refunded_at timestamptz(6),
    failure_code text,
    correlation_id uuid NOT NULL,
    causation_id uuid NOT NULL,
    CHECK ((result = 'REFUNDED' AND pg_operation_id IS NOT NULL AND refunded_at IS NOT NULL)
        OR (result IS DISTINCT FROM 'REFUNDED' AND refunded_at IS NULL))
);
CREATE TABLE app.payment_intents (
    message_id uuid PRIMARY KEY,
    payment_attempt_id uuid NOT NULL REFERENCES app.payment_attempts,
    refund_id uuid REFERENCES app.payment_refunds,
    command_type text NOT NULL,
    reason_code text,
    received_at timestamptz(6) NOT NULL DEFAULT clock_timestamp()
);
CREATE TABLE app.payment_operations (
    business_id uuid NOT NULL,
    payment_attempt_id uuid NOT NULL REFERENCES app.payment_attempts,
    kind text NOT NULL CHECK (kind IN ('APPROVAL','REFUND')),
    PRIMARY KEY(kind,business_id),
    pg_key text NOT NULL UNIQUE,
    external_started boolean NOT NULL DEFAULT false,
    state text NOT NULL DEFAULT 'READY' CHECK (state IN ('READY','IN_FLIGHT','FINISHED','SUSPENDED')),
    next_attempt_at timestamptz(6) NOT NULL DEFAULT clock_timestamp(),
    claim_id uuid,
    claim_until timestamptz(6),
    claim_count bigint NOT NULL DEFAULT 0,
    retry_count bigint NOT NULL DEFAULT 0,
    first_unresolved_at timestamptz(6),
    last_error_code text,
    CHECK ((state = 'IN_FLIGHT' AND claim_id IS NOT NULL AND claim_until IS NOT NULL)
        OR (state <> 'IN_FLIGHT' AND claim_id IS NULL AND claim_until IS NULL)),
    CHECK (pg_key = CASE kind WHEN 'APPROVAL' THEN 'approval:' ELSE 'refund:' END || business_id::text),
    UNIQUE(payment_attempt_id,kind)
);
CREATE INDEX payment_due ON app.payment_operations(next_attempt_at) WHERE state IN ('READY','IN_FLIGHT');
CREATE TABLE app.payment_executions (
    claim_id uuid PRIMARY KEY,
    business_id uuid NOT NULL,
    kind text NOT NULL,
    FOREIGN KEY(kind,business_id) REFERENCES app.payment_operations(kind,business_id),
    claim_number bigint NOT NULL,
    action text NOT NULL CHECK (action IN ('POST','LOOKUP')),
    started_at timestamptz(6) NOT NULL DEFAULT clock_timestamp(),
    claim_until timestamptz(6) NOT NULL,
    finished_at timestamptz(6),
    outcome text NOT NULL DEFAULT 'IN_FLIGHT',
    error_code text,
    observation text,
    UNIQUE(kind,business_id,claim_number)
);
