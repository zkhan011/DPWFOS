-- Existing observations came from VehicleStatus. Manual observations expire by the same clock.
ALTER TABLE tos_vehicle_position ADD COLUMN manual_by text;
