CREATE TABLE tos_control (
 id integer PRIMARY KEY CHECK(id=1), scheduler_enabled boolean NOT NULL DEFAULT false,
 interval_seconds integer NOT NULL DEFAULT 15 CHECK(interval_seconds BETWEEN 1 AND 86400),
 owner uuid, lease_until timestamptz, next_poll timestamptz NOT NULL DEFAULT now(),
 last_attempt timestamptz, last_success timestamptz, failures integer NOT NULL DEFAULT 0,
 result text NOT NULL DEFAULT 'Never polled'
);
INSERT INTO tos_control(id) VALUES(1);
CREATE TABLE tos_vehicle_position (
 origin text NOT NULL, vehicle_id text NOT NULL, event_time timestamptz NOT NULL,
 current_pos text, PRIMARY KEY(origin,vehicle_id)
);
INSERT INTO tos_vehicle_position SELECT DISTINCT ON(vehicle_id) 'REAL',vehicle_id,source_timestamp,
 payload->>'currentPos' FROM message_inbox WHERE message_type='VEHICLE_STATUS'
 ORDER BY vehicle_id,source_timestamp DESC,received_at DESC;

CREATE TABLE tos_assignment (
 origin text NOT NULL, source_id text NOT NULL, job_id uuid NOT NULL UNIQUE,
 vehicle_id text NOT NULL, revision timestamptz, business jsonb, last_state text,
 last_receipt uuid REFERENCES message_inbox, PRIMARY KEY(origin,source_id)
);
CREATE TABLE tos_command (
 receipt_id uuid PRIMARY KEY REFERENCES message_inbox, job_id uuid NOT NULL REFERENCES tos_assignment(job_id),
 source_revision timestamptz NOT NULL, rule_version text NOT NULL, raw_source jsonb NOT NULL
);
CREATE TABLE tos_review (
 origin text NOT NULL, fingerprint text NOT NULL, vehicle_id text, source_id text,
 reason text NOT NULL, raw_source jsonb NOT NULL, last_seen timestamptz NOT NULL DEFAULT now(),
 PRIMARY KEY(origin,fingerprint,reason)
);
ALTER TABLE tos_control ADD COLUMN adapter_enabled boolean NOT NULL DEFAULT true;
ALTER TABLE simulator_dispatch ADD COLUMN mock_response text NOT NULL DEFAULT 'DEFAULT';
CREATE TABLE tos_submission (
 actor text NOT NULL, token uuid NOT NULL, fingerprint text NOT NULL, response jsonb NOT NULL,
 PRIMARY KEY(actor,token)
);

-- Freeze the status lookup key for the first real dispatch attempt.
CREATE TABLE tos_dispatch_position (
 receipt_id uuid PRIMARY KEY REFERENCES message_inbox,
 current_pos text NOT NULL,
 freshness_seconds integer NOT NULL CHECK(freshness_seconds>0)
);
CREATE INDEX tos_command_job ON tos_command(job_id);
CREATE INDEX tos_review_recent ON tos_review(last_seen DESC);
