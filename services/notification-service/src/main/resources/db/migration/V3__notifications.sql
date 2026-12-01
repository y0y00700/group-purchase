CREATE TABLE app.notifications (
 id uuid PRIMARY KEY, group_purchase_id uuid NOT NULL, round_id uuid NOT NULL,
 participation_id uuid NOT NULL, buyer_id uuid NOT NULL,
 notification_type varchar(32) NOT NULL CHECK (notification_type IN ('PAYMENT_OPENED','BUYER_CANCELLED','PURCHASE_CONFIRMED','PURCHASE_EXPIRED')),
 channel varchar(16) NOT NULL CHECK (channel='TEST_HTTP'),
 fingerprint_version integer NOT NULL CHECK (fingerprint_version=1),
 facts bytea NOT NULL, request bytea NOT NULL CHECK (octet_length(request)<=65536),
 created_at timestamptz(6) NOT NULL DEFAULT clock_timestamp(),
 UNIQUE(group_purchase_id,round_id,participation_id,notification_type,channel)
);
CREATE TABLE app.notification_deliveries (
 notification_id uuid PRIMARY KEY REFERENCES app.notifications(id),
 state varchar(16) NOT NULL CHECK (state IN ('READY','IN_FLIGHT','RETRY_WAIT','ACCEPTED','EXPIRED','SUSPENDED')),
 next_action varchar(8) NOT NULL CHECK(next_action IN ('POST','LOOKUP')),
 next_at timestamptz(6) NOT NULL DEFAULT clock_timestamp(),
 claim_id uuid, claim_until timestamptz(6), attempts integer NOT NULL DEFAULT 0 CHECK(attempts>=0),
 first_failed_at timestamptz(6), error_code varchar(120), receipt text,
 updated_at timestamptz(6) NOT NULL DEFAULT clock_timestamp(),
 CHECK ((state='IN_FLIGHT')=(claim_id IS NOT NULL AND claim_until IS NOT NULL)),
 CHECK ((state IN ('ACCEPTED','EXPIRED'))=(receipt IS NOT NULL))
);
CREATE INDEX notification_due ON app.notification_deliveries(next_at) WHERE state IN ('READY','RETRY_WAIT','IN_FLIGHT');
CREATE TABLE app.notification_delivery_attempts (
 id uuid PRIMARY KEY, notification_id uuid NOT NULL REFERENCES app.notification_deliveries(notification_id),
 number integer NOT NULL CHECK(number>0), started_at timestamptz(6) NOT NULL DEFAULT clock_timestamp(),
 external_started boolean NOT NULL DEFAULT false, action varchar(8) NOT NULL CHECK(action IN ('POST','LOOKUP')),
 lookup_started_at timestamptz(6), lookup_ended_at timestamptz(6), lookup_outcome varchar(120),
 post_started_at timestamptz(6), ended_at timestamptz(6), outcome varchar(120),
 CHECK ((ended_at IS NULL)=(outcome IS NULL)), UNIQUE(notification_id,number)
);
