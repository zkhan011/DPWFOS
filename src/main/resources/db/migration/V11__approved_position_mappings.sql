CREATE TABLE tos_location_mapping (
  position_key text PRIMARY KEY CHECK (length(btrim(position_key)) BETWEEN 1 AND 128),
  from_position jsonb NOT NULL CHECK (jsonb_typeof(from_position) = 'object'),
  approved_by text NOT NULL,
  approved_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
