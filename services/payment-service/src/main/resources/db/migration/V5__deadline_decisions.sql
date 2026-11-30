-- A finished-before-start decision has no PG execution. Keep its own immutable evidence.
CREATE TABLE app.payment_deadline_decisions (
 payment_attempt_id uuid PRIMARY KEY REFERENCES app.payment_attempts(payment_attempt_id),
 approval_deadline timestamptz(6) NOT NULL,
 observed_at timestamptz(6) NOT NULL DEFAULT clock_timestamp(),
 reason_code text NOT NULL CHECK(reason_code='DEADLINE_BEFORE_START'),
 CHECK(observed_at>=approval_deadline)
);
