-- Crane status may have no selected vehicle. Other contracts still require vehicleId.
ALTER TABLE message_inbox ALTER COLUMN vehicle_id DROP NOT NULL;
ALTER TABLE message_inbox ADD CONSTRAINT message_inbox_vehicle_required
 CHECK(message_type='CRANE_OPERATION_STATUS' OR vehicle_id IS NOT NULL);
INSERT INTO endpoint_setting(route) VALUES ('vehicle-status'),('crane-operation-status');
