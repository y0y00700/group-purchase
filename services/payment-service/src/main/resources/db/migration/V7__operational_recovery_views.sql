ALTER TABLE app.inbox_partition_states ADD COLUMN created_at timestamptz(6) NOT NULL DEFAULT clock_timestamp();
ALTER TABLE app.inbox_failures ADD COLUMN recovery_created_at timestamptz(6) NOT NULL DEFAULT clock_timestamp();
ALTER TABLE app.outbox_messages ADD COLUMN recovery_created_at timestamptz(6) NOT NULL DEFAULT clock_timestamp();
ALTER TABLE app.payment_operations ADD COLUMN recovery_created_at timestamptz(6) NOT NULL DEFAULT clock_timestamp();
