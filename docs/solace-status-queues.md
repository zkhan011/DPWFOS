# Dedicated Solace status queues

FOS is the middleware in both directions. There is no separate ECS destination in FOS.

| Queue | Contract | Source → FOS → target | HTTP receiver route |
| --- | --- | --- | --- |
| jebel_ali-v1-fms-vehicle_status | VehicleStatus | FMS → FOS → TOS | vehicle-status |
| jebel_ali-v1-fms-vehicle_operation_status | VehicleOperationStatus | FMS → FOS → TOS | vehicle-operation-status |
| jebel_ali-v1-ecs-crane_operation_status | CraneOperationStatus | TOS → FOS → FMS | crane-operation-status |

The `ecs` queue name is retained exactly as supplied; it represents TOS-side ingress. Configure queue ACLs accordingly. Each queue binds independently with its own session, reconnect loop and client acknowledgments. A failed queue does not stop the others; aggregate readiness remains down until all configured consumers connect. The admin Solace page shows each queue's state, phase and error.

## Configuration

Retain existing SMF TLS host, VPN, credentials and Java truststore settings. Do not change to the MQTT port. Enable:

```dotenv
SPRING_PROFILES_ACTIVE=local,solace-local
FOS_SOLACE_ENABLED=true
FOS_KAFKA_ENABLED=false
FOS_SIMULATOR_AVAILABLE=false
FOS_SOLACE_STATUS_QUEUES_ENABLED=true
FOS_SOLACE_LEGACY_ENABLED=false
FOS_SOLACE_VEHICLE_STATUS_QUEUE=jebel_ali-v1-fms-vehicle_status
FOS_SOLACE_VEHICLE_OPERATION_QUEUE=jebel_ali-v1-fms-vehicle_operation_status
FOS_SOLACE_CRANE_OPERATION_QUEUE=jebel_ali-v1-ecs-crane_operation_status
FOS_WORKERS_ENABLED=true
```

All queues must be pre-provisioned with egress enabled and consume permission for FOS. Each requires the topic subscriptions used by its publisher, unless the publisher sends directly to the queue. FOS does not create subscriptions. Contract selection for these dedicated queues uses the bound queue, not the incoming topic: topic and queue names need not match. The original destination is retained in the log.

`FOS_SOLACE_QUEUE` and the old `*_TOPIC` settings apply only to the optional legacy shared consumer. To retain old yard/login messages, enable `FOS_SOLACE_LEGACY_ENABLED=true` and provision a **different** legacy queue. To use only legacy behavior, disable status queues and enable legacy. At least one group must be enabled when Solace is on; queue names must be distinct.

Apply migration V6. It adds two endpoint settings and permits a null vehicle reference for crane events. Configure `vehicle-status` and `crane-operation-status` receivers in Admin → endpoints; review the existing `vehicle-operation-status` TOS receiver too. Outbound transport remains HTTP, using the original JSON and existing receiver response/idempotency contract. No Solace publisher is added. Missing receiver configuration results in held delivery, not successful forwarding. Production requires all new routes in deployment configuration as well as the existing HTTPS/allowlist/deduplication gates. Supply bearer tokens externally using `fos.targets.<route>.bearer-token` configuration.

Receivers acknowledge with HTTP 200 and a JSON body containing matching `msgId` and string `code: "0"`. HTTP 202 remains REMOTE_ACCEPTED, not completed. Configure receiver idempotency before allowing automatic retry of ambiguous failures. See [delivery and recovery rules](solace-recovery.md).

## Contract behavior

JSON Schemas and examples are under `contracts/`. All field names are case-sensitive, including `TPStatus`, `QCId`, `SpreaderSize` and `CmdType`. Unknown fields, duplicate JSON keys, malformed timestamps, missing required values, out-of-range enums, non-finite numbers and oversized payloads are quarantined before acknowledgment. Nullable fields may be omitted or null. Integer fields require JSON integers within signed 32-bit range. Positions and offsets remain in centimeters; vehicle speed is m/s and battery is percentage.

VehicleStatus accepts optional longitude [-180,180], latitude [-90,90], angle [0,360] and currentPos; required battery [0,100], nonnegative speed and truckMode 0–4. Coordinates are independently nullable as specified. No artificial geographic exclusion of (0,0) or latitude/longitude pair requirement is imposed. Vehicle status does not create login/logout sessions.

VehicleOperationStatus accepts YARD/QC areas and TPStatus 1–6: TZ, TP, Aligning, Aligned, Locked, Unlocked. Repeated statuses and 6 → 1 for tandem work are valid. FOS does not enforce a monotonic status sequence or generate crane commands.

CraneOperationStatus accepts optional craneId, spreader and lane arrays. The sample's top-level vehicleId is accepted as optional because the field table does not require it. Spreader fields are nullable. Lane fields are required; duplicate laneId entries in one message are rejected. Negative offsets and signed physical positions are accepted. Null array elements are invalid. FOS does not select a single vehicle from a multi-spreader event or split its payload.

## Durability, ordering and freshness

Publish at the agreed 1 Hz reporting period with a unique msgId for each new observation. Retry the exact same ID/body after uncertain broker acknowledgment. Same ID with changed body is quarantined as an identity conflict. The consumer does not throttle or invent the source reporting start/stop rules.

Inbox, delivery and Solace log records commit before broker acknowledgment. DB failure leaves the message unacknowledged for redelivery. Invalid messages are durably quarantined and acknowledged. Each consumption attempt records its actual queue and destination.

Vehicle streams use vehicleId. Crane streams use craneId when available; otherwise a stable hash of the required area. The original nullable vehicleId is stored unchanged, never replaced with a fabricated vehicle. Streams preserve acceptance order, not source-time sorting. A change from unknown crane to known crane creates a different stream; no global ordering across queues is promised.

All three status contracts use `fos.max-operation-age` (default 60 seconds) at delivery time, including retries. Stale messages expire and cannot be manually resent. Unresolved/expired stream heads still require operator reconciliation/closure before later messages proceed; no silent coalescing or command replay is introduced. Receiver outages at 1 Hz can accumulate backlog: monitor queue spool, DB size, oldest pending age and held streams. Original sample timestamps must be replaced with current offset-aware timestamps for live delivery tests. Throughput depends on receiver latency and worker configuration; 1 Hz per source is an input contract, not a benchmark result.

## Joint tests

1. Publish current samples to each queue and confirm the expected source, contract, target and receipt in message history.
2. Verify original body forwarding to each configured receiver and matching-msgId code "0" HTTP 200 acknowledgment.
3. Test duplicate same-body redelivery and conflicting-ID quarantine.
4. Test null craneId/vehicleId, multiple spreaders, negative offset, nullable position fields, and invalid enum/array data.
5. Stop one queue and verify the other two keep receiving while readiness reports degraded.
6. Stop the database and verify redelivery after recovery without duplicate business delivery.
7. Test stale status expiry and operator closure of blocked streams; never execute stale alignment/lock commands.

Local unit/regression tests do not replace joint verification against the deployed queues and downstream receivers.
