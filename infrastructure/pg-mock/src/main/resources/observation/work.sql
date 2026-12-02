-- One transaction_timestamp() and repeatable-read snapshot. No individual identifiers exported.
-- key work.items PG_APPROVAL PENDING
-- key work.oldest.seconds PG_APPROVAL PENDING
-- key work.timing.unknown PG_APPROVAL PENDING
-- key work.items PG_APPROVAL SUCCEEDED
-- key work.items PG_APPROVAL DECLINED
-- key work.items PG_APPROVAL RETRYABLE_FAILURE
-- key work.oldest.seconds PG_APPROVAL RETRYABLE_FAILURE
-- key work.timing.unknown PG_APPROVAL RETRYABLE_FAILURE
-- key work.items PG_REFUND PENDING
-- key work.oldest.seconds PG_REFUND PENDING
-- key work.timing.unknown PG_REFUND PENDING
-- key work.items PG_REFUND SUCCEEDED
-- key work.items PG_REFUND DECLINED
-- key work.items PG_REFUND RETRYABLE_FAILURE
-- key work.oldest.seconds PG_REFUND RETRYABLE_FAILURE
-- key work.timing.unknown PG_REFUND RETRYABLE_FAILURE
SELECT 'work.items'::text metric, 'PG_APPROVAL'::text kind, 'PENDING'::text state, (count(*))::double precision value FROM pg_operation WHERE (kind='APPROVAL') AND status='PENDING'
UNION ALL
SELECT 'work.oldest.seconds'::text metric, 'PG_APPROVAL'::text kind, 'PENDING'::text state, (coalesce(greatest(0,extract(epoch FROM transaction_timestamp()-min(accepted_at))),0))::double precision value FROM pg_operation WHERE (kind='APPROVAL') AND status='PENDING'
UNION ALL
SELECT 'work.timing.unknown'::text metric, 'PG_APPROVAL'::text kind, 'PENDING'::text state, (count(*) FILTER(WHERE accepted_at IS NULL))::double precision value FROM pg_operation WHERE (kind='APPROVAL') AND status='PENDING'
UNION ALL
SELECT 'work.items'::text metric, 'PG_APPROVAL'::text kind, 'SUCCEEDED'::text state, (count(*))::double precision value FROM pg_operation WHERE (kind='APPROVAL') AND status='SUCCEEDED'
UNION ALL
SELECT 'work.items'::text metric, 'PG_APPROVAL'::text kind, 'DECLINED'::text state, (count(*))::double precision value FROM pg_operation WHERE (kind='APPROVAL') AND status='DECLINED'
UNION ALL
SELECT 'work.items'::text metric, 'PG_APPROVAL'::text kind, 'RETRYABLE_FAILURE'::text state, (count(*))::double precision value FROM pg_operation WHERE (kind='APPROVAL') AND status='RETRYABLE_FAILURE'
UNION ALL
SELECT 'work.oldest.seconds'::text metric, 'PG_APPROVAL'::text kind, 'RETRYABLE_FAILURE'::text state, (coalesce(greatest(0,extract(epoch FROM transaction_timestamp()-min(accepted_at))),0))::double precision value FROM pg_operation WHERE (kind='APPROVAL') AND status='RETRYABLE_FAILURE'
UNION ALL
SELECT 'work.timing.unknown'::text metric, 'PG_APPROVAL'::text kind, 'RETRYABLE_FAILURE'::text state, (count(*) FILTER(WHERE accepted_at IS NULL))::double precision value FROM pg_operation WHERE (kind='APPROVAL') AND status='RETRYABLE_FAILURE'
UNION ALL
SELECT 'work.items'::text metric, 'PG_REFUND'::text kind, 'PENDING'::text state, (count(*))::double precision value FROM pg_operation WHERE (kind='REFUND') AND status='PENDING'
UNION ALL
SELECT 'work.oldest.seconds'::text metric, 'PG_REFUND'::text kind, 'PENDING'::text state, (coalesce(greatest(0,extract(epoch FROM transaction_timestamp()-min(accepted_at))),0))::double precision value FROM pg_operation WHERE (kind='REFUND') AND status='PENDING'
UNION ALL
SELECT 'work.timing.unknown'::text metric, 'PG_REFUND'::text kind, 'PENDING'::text state, (count(*) FILTER(WHERE accepted_at IS NULL))::double precision value FROM pg_operation WHERE (kind='REFUND') AND status='PENDING'
UNION ALL
SELECT 'work.items'::text metric, 'PG_REFUND'::text kind, 'SUCCEEDED'::text state, (count(*))::double precision value FROM pg_operation WHERE (kind='REFUND') AND status='SUCCEEDED'
UNION ALL
SELECT 'work.items'::text metric, 'PG_REFUND'::text kind, 'DECLINED'::text state, (count(*))::double precision value FROM pg_operation WHERE (kind='REFUND') AND status='DECLINED'
UNION ALL
SELECT 'work.items'::text metric, 'PG_REFUND'::text kind, 'RETRYABLE_FAILURE'::text state, (count(*))::double precision value FROM pg_operation WHERE (kind='REFUND') AND status='RETRYABLE_FAILURE'
UNION ALL
SELECT 'work.oldest.seconds'::text metric, 'PG_REFUND'::text kind, 'RETRYABLE_FAILURE'::text state, (coalesce(greatest(0,extract(epoch FROM transaction_timestamp()-min(accepted_at))),0))::double precision value FROM pg_operation WHERE (kind='REFUND') AND status='RETRYABLE_FAILURE'
UNION ALL
SELECT 'work.timing.unknown'::text metric, 'PG_REFUND'::text kind, 'RETRYABLE_FAILURE'::text state, (count(*) FILTER(WHERE accepted_at IS NULL))::double precision value FROM pg_operation WHERE (kind='REFUND') AND status='RETRYABLE_FAILURE';
