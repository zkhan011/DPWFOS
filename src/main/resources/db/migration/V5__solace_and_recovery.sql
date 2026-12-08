CREATE TABLE solace_message_log (
 log_id uuid PRIMARY KEY, broker_id varchar(128) NOT NULL, queue_name varchar(256) NOT NULL,
 topic varchar(1024) NOT NULL, broker_message_id varchar(256), redelivered boolean NOT NULL,
 status varchar(32) NOT NULL, failure_code varchar(64), receipt_id uuid REFERENCES message_inbox,
 payload_hash char(64) NOT NULL, raw_bytes bytea, payload_size integer NOT NULL,
 received_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
CREATE INDEX solace_message_log_recent ON solace_message_log(received_at DESC,log_id);
CREATE INDEX solace_message_log_receipt ON solace_message_log(receipt_id);
CREATE TABLE operational_policy (
 id integer PRIMARY KEY CHECK(id=1), session_ttl_seconds integer NOT NULL DEFAULT 43200 CHECK(session_ttl_seconds BETWEEN 300 AND 259200),
 job_wait_seconds integer NOT NULL DEFAULT 86400 CHECK(job_wait_seconds BETWEEN 300 AND 604800),
 revision bigint NOT NULL DEFAULT 0, updated_by varchar(256) NOT NULL DEFAULT 'system',updated_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
INSERT INTO operational_policy(id) VALUES(1);
ALTER TABLE delivery ADD COLUMN retry_cycle_start integer NOT NULL DEFAULT 0;
ALTER TABLE delivery DROP CONSTRAINT delivery_state_check;
ALTER TABLE delivery ADD CONSTRAINT delivery_state_check CHECK(state IN
 ('PENDING','IN_FLIGHT','DELIVERED','RETRY_WAIT','BUSINESS_REJECTED','UNKNOWN','QUARANTINED','REMOTE_ACCEPTED','EXPIRED','EXHAUSTED','WAITING_SESSION','CLOSED'));
CREATE TABLE recovery_request (
 request_token uuid PRIMARY KEY, receipt_id uuid NOT NULL REFERENCES message_inbox,
 actor varchar(256) NOT NULL, action varchar(32) NOT NULL, reason varchar(1024) NOT NULL,
 created_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
