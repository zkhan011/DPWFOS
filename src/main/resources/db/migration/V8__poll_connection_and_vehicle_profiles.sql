CREATE TABLE fms_vehicle_profile (
 vehicle_id varchar(128) NOT NULL,
 user_id varchar(128) NOT NULL,
 enabled boolean NOT NULL,
 updated_by varchar(256) NOT NULL,
 updated_at timestamptz NOT NULL DEFAULT clock_timestamp(),
 PRIMARY KEY(vehicle_id,user_id)
);
-- A pre-upgrade session has no authorized profile. Require a new FMS login.
UPDATE vehicle_session SET action='OUT',event_time=greatest(event_time,clock_timestamp())
WHERE origin='REAL' AND action='IN';

CREATE TABLE tos_connection (
 id integer PRIMARY KEY CHECK(id=1),
 endpoint text,
 header_names text NOT NULL DEFAULT '',
 encrypted_headers bytea,
 revision bigint NOT NULL DEFAULT 0
);
INSERT INTO tos_connection(id) VALUES(1);
