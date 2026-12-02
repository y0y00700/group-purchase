-- Do not invent historical times. Defaults apply only to future rows.
ALTER TABLE app.saga_payment_attempts ADD COLUMN result_applied_at timestamptz(6);
ALTER TABLE app.saga_refunds ADD COLUMN requested_at timestamptz(6);
ALTER TABLE app.saga_refunds ALTER COLUMN requested_at SET DEFAULT clock_timestamp();
ALTER TABLE app.saga_refunds ADD COLUMN result_applied_at timestamptz(6);
ALTER TABLE app.saga_tasks ADD COLUMN created_at timestamptz(6);
ALTER TABLE app.saga_tasks ALTER COLUMN created_at SET DEFAULT clock_timestamp();
CREATE INDEX saga_payment_observation_window ON app.saga_payment_attempts(result_applied_at) WHERE result_applied_at IS NOT NULL;
CREATE INDEX saga_refund_observation_window ON app.saga_refunds(result_applied_at) WHERE result_applied_at IS NOT NULL;
