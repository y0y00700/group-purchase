-- Additive: preserve the first baseline's schema/ledger rather than reinitializing a volume.
ALTER TABLE app.notification_delivery_attempts ADD COLUMN post_outcome varchar(120);
ALTER TABLE app.notifications ADD COLUMN opened_at timestamptz(6), ADD COLUMN approval_deadline timestamptz(6),
 ADD COLUMN amount bigint, ADD COLUMN currency varchar(3), ADD COLUMN detail_path text;
UPDATE app.notifications SET
 opened_at=(convert_from(facts,'UTF8')::jsonb->>'openedAt')::timestamptz,
 approval_deadline=(convert_from(facts,'UTF8')::jsonb->>'approvalDeadline')::timestamptz,
 amount=(convert_from(facts,'UTF8')::jsonb->>'amount')::bigint,
 currency=convert_from(facts,'UTF8')::jsonb->>'currency', detail_path=convert_from(facts,'UTF8')::jsonb->>'detailPath';
ALTER TABLE app.notifications ALTER COLUMN amount SET NOT NULL, ALTER COLUMN currency SET NOT NULL,
 ALTER COLUMN detail_path SET NOT NULL,
 ADD CONSTRAINT notification_amount CHECK(amount>0 AND currency='KRW'),
 ADD CONSTRAINT notification_times CHECK ((opened_at IS NULL)=(approval_deadline IS NULL) AND
   (opened_at IS NULL OR opened_at<approval_deadline) AND (notification_type<>'PAYMENT_OPENED' OR opened_at IS NOT NULL)),
 ADD CONSTRAINT notification_detail CHECK(detail_path='/api/participations/mine/'||participation_id::text);
