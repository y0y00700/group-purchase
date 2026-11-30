-- Abort on inconsistent legacy data. Never silently rewrite counters or receipts.
DO $$ BEGIN
 IF EXISTS (SELECT 1 FROM app.group_purchases g WHERE g.recruited_quantity <>
   (SELECT coalesce(sum(p.quantity),0) FROM app.participations p WHERE p.group_purchase_id=g.id AND p.status='APPLIED'))
 THEN RAISE EXCEPTION 'Legacy recruitment counter mismatch'; END IF;
END $$;

ALTER TABLE app.group_purchases DROP CONSTRAINT group_purchases_status_check;
ALTER TABLE app.group_purchases DROP CONSTRAINT group_purchases_check1;
ALTER TABLE app.group_purchases ADD CHECK (status IN ('DRAFT','RECRUITING','PAYMENT_OPEN','CHECKING_RESULTS','CONFIRMED','EXPIRED'));
ALTER TABLE app.group_purchases ADD CHECK (
 (status='DRAFT' AND published_at IS NULL AND initial_recruitment_target IS NULL) OR
 (status<>'DRAFT' AND published_at IS NOT NULL AND product_name IS NOT NULL AND product_description IS NOT NULL
 AND unit_price IS NOT NULL AND base_quantity IS NOT NULL AND final_deadline IS NOT NULL
 AND initial_recruitment_target=(base_quantity*6+4)/5 AND created_at<=published_at
 AND published_at<=updated_at AND final_deadline>published_at));
ALTER TABLE app.group_purchases ADD COLUMN paid_quantity integer NOT NULL DEFAULT 0;
ALTER TABLE app.group_purchases ADD COLUMN reserved_quantity integer NOT NULL DEFAULT 0;
ALTER TABLE app.group_purchases ADD COLUMN decided_at timestamptz(6);
ALTER TABLE app.group_purchases ADD COLUMN saga_next_at timestamptz(6) NOT NULL DEFAULT clock_timestamp();
ALTER TABLE app.group_purchases ADD COLUMN saga_retry_count bigint NOT NULL DEFAULT 0;
ALTER TABLE app.group_purchases ADD COLUMN saga_error_code text;
ALTER TABLE app.group_purchases ADD COLUMN saga_suspended boolean NOT NULL DEFAULT false;
CREATE INDEX saga_due_purchases ON app.group_purchases(saga_next_at,id) WHERE NOT saga_suspended AND status IN ('RECRUITING','PAYMENT_OPEN','CHECKING_RESULTS');
ALTER TABLE app.group_purchases ADD CHECK (paid_quantity>=0 AND reserved_quantity>=0 AND paid_quantity+reserved_quantity<=coalesce(base_quantity,0));

CREATE TABLE app.purchase_rounds (
 id uuid PRIMARY KEY, group_purchase_id uuid NOT NULL REFERENCES app.group_purchases(id),
 number integer NOT NULL CHECK (number>0), state text NOT NULL DEFAULT 'RECRUITING'
 CHECK (state IN ('RECRUITING','PAYMENT_OPEN','CHECKING_RESULTS','CLOSED')),
 target_quantity integer NOT NULL CHECK (target_quantity>0), applied_quantity integer NOT NULL DEFAULT 0 CHECK (applied_quantity>=0),
 opened_at timestamptz(6), approval_deadline timestamptz(6), closed_at timestamptz(6),
 UNIQUE(group_purchase_id,number), CHECK ((opened_at IS NULL)=(approval_deadline IS NULL)),
 CHECK (approval_deadline IS NULL OR approval_deadline>opened_at)
);
CREATE UNIQUE INDEX one_current_round ON app.purchase_rounds(group_purchase_id) WHERE state<>'CLOSED';
-- IDs and historical times are preserved. Opening is deliberately deferred to recovery.
INSERT INTO app.purchase_rounds(id,group_purchase_id,number,target_quantity,applied_quantity)
 SELECT id,id,1,initial_recruitment_target,recruited_quantity FROM app.group_purchases WHERE published_at IS NOT NULL;
ALTER TABLE app.participations ADD COLUMN round_id uuid REFERENCES app.purchase_rounds(id);
UPDATE app.participations SET round_id=group_purchase_id;
ALTER TABLE app.participations DROP CONSTRAINT participations_status_check;
ALTER TABLE app.participations DROP CONSTRAINT participations_check;
ALTER TABLE app.participations ADD CHECK (status IN ('APPLIED','CANCELLED','PAID','CONFIRMED','REFUND_PENDING','REFUNDED'));
ALTER TABLE app.participations ADD CHECK (
 (status IN ('APPLIED','PAID','CONFIRMED') AND cancelled_at IS NULL) OR
 (status IN ('CANCELLED','REFUND_PENDING','REFUNDED') AND cancelled_at IS NOT NULL AND cancelled_at>=applied_at));
DROP INDEX app.participations_applied_buyer;
CREATE INDEX participations_valid_buyer ON app.participations(group_purchase_id,buyer_id) WHERE status IN ('APPLIED','PAID','CONFIRMED');
CREATE INDEX participations_round_order ON app.participations(round_id,id);

CREATE TABLE app.saga_payment_attempts (
 id uuid PRIMARY KEY, participation_id uuid NOT NULL REFERENCES app.participations(id),
 round_id uuid NOT NULL REFERENCES app.purchase_rounds(id), group_purchase_id uuid NOT NULL REFERENCES app.group_purchases(id),
 amount bigint NOT NULL CHECK(amount>0), currency text NOT NULL CHECK(currency='KRW'), quantity integer NOT NULL CHECK(quantity>0),
 approval_deadline timestamptz(6) NOT NULL, accepted_at timestamptz(6) NOT NULL DEFAULT clock_timestamp(),
 updated_at timestamptz(6) NOT NULL DEFAULT clock_timestamp(),
 progress text NOT NULL DEFAULT 'IN_PROGRESS' CHECK(progress IN ('IN_PROGRESS','CHECKING_RESULT','APPLIED')),
 result text CHECK(result IN ('UNKNOWN','APPROVED','DECLINED','STOPPED_BEFORE_APPROVAL')),
 reservation text NOT NULL DEFAULT 'HELD' CHECK(reservation IN ('HELD','CONVERTED','RELEASED')),
 stop_requested boolean NOT NULL DEFAULT false, pg_operation_id uuid, approved_at timestamptz(6),
 last_sequence bigint, last_payload jsonb, terminal_payload jsonb
);
CREATE UNIQUE INDEX one_unresolved_attempt ON app.saga_payment_attempts(participation_id) WHERE progress<>'APPLIED';
CREATE INDEX saga_attempts_participation ON app.saga_payment_attempts(participation_id,accepted_at DESC,id DESC);
CREATE TABLE app.saga_refunds (
 id uuid PRIMARY KEY, payment_attempt_id uuid NOT NULL UNIQUE REFERENCES app.saga_payment_attempts(id),
 amount bigint NOT NULL CHECK(amount>0), currency text NOT NULL CHECK(currency='KRW'), approval_operation_id uuid NOT NULL,
 reason_code text NOT NULL, progress text NOT NULL DEFAULT 'REQUESTED' CHECK(progress IN ('REQUESTED','CHECKING_RESULT','REFUNDED')),
 pg_operation_id uuid, refunded_at timestamptz(6), last_sequence bigint, last_payload jsonb, terminal_payload jsonb
);
CREATE TABLE app.saga_payment_idempotency (
 buyer_id uuid NOT NULL, operation text NOT NULL DEFAULT 'REQUEST_PAYMENT' CHECK(operation='REQUEST_PAYMENT'),
 idempotency_key varchar(128) NOT NULL CHECK(idempotency_key ~ '^[A-Za-z0-9._~-]{1,128}$'),
 fingerprint_version integer NOT NULL CHECK(fingerprint_version=1), participation_id uuid NOT NULL REFERENCES app.participations(id),
 payment_attempt_id uuid REFERENCES app.saga_payment_attempts(id), response_body text, response_location text,
 PRIMARY KEY(buyer_id,operation,idempotency_key), CHECK ((payment_attempt_id IS NULL AND response_body IS NULL AND response_location IS NULL)
 OR (payment_attempt_id IS NOT NULL AND response_body IS NOT NULL AND response_location IS NOT NULL))
);
CREATE TABLE app.saga_tasks (
 id uuid PRIMARY KEY, group_purchase_id uuid NOT NULL REFERENCES app.group_purchases(id), round_id uuid NOT NULL REFERENCES app.purchase_rounds(id),
 kind text NOT NULL CHECK(kind IN ('CONFIRM','CLOSE','EXPIRE')), state text NOT NULL DEFAULT 'READY' CHECK(state IN ('READY','IN_FLIGHT','FINISHED','SUSPENDED')),
 cursor_id uuid, next_attempt_at timestamptz(6) NOT NULL DEFAULT clock_timestamp(), claim_id uuid, claim_until timestamptz(6),
 retry_count bigint NOT NULL DEFAULT 0, last_error_code text,
 UNIQUE(round_id,kind), CHECK((state='IN_FLIGHT')=(claim_id IS NOT NULL AND claim_until IS NOT NULL))
);
CREATE TABLE app.saga_executions (
 claim_id uuid PRIMARY KEY, task_id uuid NOT NULL REFERENCES app.saga_tasks(id),
 started_at timestamptz(6) NOT NULL DEFAULT clock_timestamp(), finished_at timestamptz(6),
 outcome text NOT NULL DEFAULT 'IN_FLIGHT', error_code text, cursor_id uuid
);
CREATE TABLE app.saga_notifications (
 id uuid PRIMARY KEY, round_id uuid NOT NULL REFERENCES app.purchase_rounds(id), participation_id uuid NOT NULL REFERENCES app.participations(id),
 notification_type text NOT NULL, message_id uuid NOT NULL REFERENCES app.outbox_messages(message_id),
 UNIQUE(round_id,participation_id,notification_type)
);
