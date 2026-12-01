-- Additive recovery ledger; existing source bytes, worker keys and attempts remain untouched.
ALTER TABLE app.inbox_partition_states ADD COLUMN hold_version bigint NOT NULL DEFAULT 1;
ALTER TABLE app.inbox_partition_states ADD COLUMN recovery_request_id uuid;
DO $$ DECLARE c record; BEGIN
 FOR c IN SELECT conname FROM pg_constraint WHERE conrelid='app.inbox_partition_states'::regclass AND contype='c'
 AND (pg_get_constraintdef(oid) LIKE '%state%' OR pg_get_constraintdef(oid) LIKE '%failure_offset%') LOOP
 EXECUTE format('ALTER TABLE app.inbox_partition_states DROP CONSTRAINT %I',c.conname); END LOOP;
END $$;
ALTER TABLE app.inbox_partition_states ADD CHECK(state IN ('ACTIVE','RETRY_WAIT','HALTED','OFFSET_GAP','RECOVERING'));
ALTER TABLE app.inbox_partition_states ADD CHECK(state<>'ACTIVE' OR (failure_id IS NULL AND failure_offset IS NULL AND retry_at IS NULL AND recovery_request_id IS NULL));
ALTER TABLE app.inbox_partition_states ADD CHECK(state NOT IN ('RETRY_WAIT','HALTED') OR (failure_id IS NOT NULL AND failure_offset>=next_offset));
ALTER TABLE app.inbox_partition_states ADD CHECK((state='RETRY_WAIT')=(retry_at IS NOT NULL));
ALTER TABLE app.inbox_partition_states ADD CHECK(state<>'RECOVERING' OR (failure_id IS NOT NULL AND failure_offset IS NOT NULL AND recovery_request_id IS NOT NULL));
CREATE TABLE app.operation_requests (
 id uuid PRIMARY KEY, actor_id uuid NOT NULL, action text NOT NULL, target_key text NOT NULL,
 command text NOT NULL, failure_id uuid REFERENCES app.inbox_failures(failure_id), source_sha256 text,
 status text NOT NULL CHECK(status IN ('QUEUED','RUNNING','RETRY_WAIT','WAITING_DEPENDENCY','SUSPENDED','COMPLETED','REJECTED_STALE','WITHDRAWN')),
 phase text NOT NULL DEFAULT 'PENDING' CHECK(phase IN ('PENDING','DB_APPLIED','OFFSET_CONFIRMED','RESUMED','COMPLETED')),
 version bigint NOT NULL DEFAULT 1, current_cycle integer NOT NULL DEFAULT 1, result_code text, error_code text,
 safe_offset bigint, created_at timestamptz(6) NOT NULL DEFAULT clock_timestamp(), updated_at timestamptz(6) NOT NULL DEFAULT clock_timestamp()
);
CREATE UNIQUE INDEX operation_unfinished_target ON app.operation_requests(target_key) WHERE status NOT IN ('COMPLETED','REJECTED_STALE','WITHDRAWN');
CREATE TABLE app.operation_cycles (
 id uuid PRIMARY KEY, request_id uuid NOT NULL REFERENCES app.operation_requests, number integer NOT NULL,
 actor_id uuid NOT NULL, reason text NOT NULL, state text NOT NULL DEFAULT 'ACTIVE' CHECK(state IN ('ACTIVE','SUSPENDED','CLOSED')),
 failures integer NOT NULL DEFAULT 0, takeovers integer NOT NULL DEFAULT 0, runnable_ms bigint NOT NULL DEFAULT 0,
 next_at timestamptz(6) NOT NULL DEFAULT clock_timestamp(), observed_at timestamptz(6), last_progress_at timestamptz(6) NOT NULL DEFAULT clock_timestamp(),
 created_at timestamptz(6) NOT NULL DEFAULT clock_timestamp(), UNIQUE(request_id,number)
);
CREATE UNIQUE INDEX operation_one_active_cycle ON app.operation_cycles(request_id) WHERE state='ACTIVE';
CREATE TABLE app.operation_executions (
 id uuid PRIMARY KEY, request_id uuid NOT NULL REFERENCES app.operation_requests, cycle_id uuid NOT NULL REFERENCES app.operation_cycles,
 owner_token uuid NOT NULL, claimed_at timestamptz(6) NOT NULL DEFAULT clock_timestamp(), claim_until timestamptz(6) NOT NULL,
 ended_at timestamptz(6), phase text NOT NULL, outcome text, error_code text
);
CREATE UNIQUE INDEX operation_one_open_execution ON app.operation_executions(request_id) WHERE ended_at IS NULL;
CREATE TABLE app.operation_idempotency (
 actor_id uuid NOT NULL, operation text NOT NULL, key varchar(128) NOT NULL, fingerprint text NOT NULL,
 request_id uuid NOT NULL REFERENCES app.operation_requests, response text NOT NULL,
 created_at timestamptz(6) NOT NULL DEFAULT clock_timestamp(), PRIMARY KEY(actor_id,operation,key)
);
CREATE TABLE app.operation_audit_events (
 id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY, actor_id uuid, request_id uuid REFERENCES app.operation_requests,
 cycle_id uuid REFERENCES app.operation_cycles, execution_id uuid REFERENCES app.operation_executions,
 event text NOT NULL, details text NOT NULL, created_at timestamptz(6) NOT NULL DEFAULT clock_timestamp()
);
CREATE TABLE app.inbox_source_dispositions (
 consumer_group text NOT NULL, consumer_role text NOT NULL, topic_id text NOT NULL, partition integer NOT NULL, offset_value bigint NOT NULL,
 failure_id uuid NOT NULL REFERENCES app.inbox_failures, source_sha256 text NOT NULL, request_id uuid NOT NULL REFERENCES app.operation_requests,
 actor_id uuid NOT NULL, evidence text NOT NULL, disposition text NOT NULL CHECK(disposition='TERMINATED'),
 created_at timestamptz(6) NOT NULL DEFAULT clock_timestamp(), PRIMARY KEY(consumer_group,consumer_role,topic_id,partition,offset_value)
);
ALTER TABLE app.inbox_attempts ADD COLUMN operation_request_id uuid REFERENCES app.operation_requests;
ALTER TABLE app.inbox_attempts ADD COLUMN operation_cycle_id uuid REFERENCES app.operation_cycles;
CREATE FUNCTION app.operation_hold_version() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN
 IF NEW.failure_id IS DISTINCT FROM OLD.failure_id OR NEW.failure_offset IS DISTINCT FROM OLD.failure_offset
 OR (NEW.reason IS DISTINCT FROM OLD.reason AND NEW.state <> 'RECOVERING') THEN NEW.hold_version=OLD.hold_version+1; END IF;
 RETURN NEW; END $$;
CREATE TRIGGER operation_hold_version BEFORE UPDATE ON app.inbox_partition_states FOR EACH ROW EXECUTE FUNCTION app.operation_hold_version();
CREATE FUNCTION app.operation_recovery_version() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN
 NEW.recovery_version=OLD.recovery_version+1; RETURN NEW; END $$;
ALTER TABLE app.inbox_failures ADD COLUMN recovery_version bigint NOT NULL DEFAULT 1;
CREATE TRIGGER operation_recovery_version BEFORE UPDATE ON app.inbox_failures FOR EACH ROW EXECUTE FUNCTION app.operation_recovery_version();
ALTER TABLE app.outbox_messages ADD COLUMN recovery_version bigint NOT NULL DEFAULT 1;
CREATE TRIGGER operation_recovery_version BEFORE UPDATE ON app.outbox_messages FOR EACH ROW EXECUTE FUNCTION app.operation_recovery_version();
ALTER TABLE app.payment_operations ADD COLUMN recovery_version bigint NOT NULL DEFAULT 1;
CREATE TRIGGER operation_recovery_version BEFORE UPDATE ON app.payment_operations FOR EACH ROW EXECUTE FUNCTION app.operation_recovery_version();
