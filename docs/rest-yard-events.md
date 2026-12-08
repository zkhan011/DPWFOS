# Vehicle yard events over REST

FMS can send yard events directly to FOS without Kafka or Solace:

`POST /fos/api/v1/inbound/fms/vehicle-yard-events`

Use `Content-Type: application/json` and the existing [VehicleYardEvent JSON contract](../contracts/examples/vehicle-yard-event.json). Send the event object directly, without a transport envelope. FOS validates it, commits it to PostgreSQL and queues delivery to the configured TOS `vehicle-yard-event` receiver. The admin **Endpoint settings** page configures that receiver; it is distinct from this FOS ingress URL. **Message history** shows the accepted JSON, HTTP transport metadata, attempts and receiver responses.

## Authentication and launch

For local testing, set `SPRING_PROFILES_ACTIVE=local,rest` (rest last), database credentials and `FOS_LOCAL_PASSWORD` (at least 16 characters). Use Basic authentication with username `fms-local` and that password. This profile disables both broker consumers and the Kafka-based built-in simulator. PostgreSQL is still required. Configure the real TOS receiver: the local default port 8090 points to the simulator, which is disabled in REST mode. Local mode binds to loopback by default.

For production, add `rest` to the approved deployment profiles. Existing TLS/security gates still apply. Use a bearer JWT with scope **`fos.yard.write`**, the configured issuer/audience, and a subject mapped to **FMS** in `fos.principals`. Scope alone does not grant FMS identity. The REST profile does not weaken authentication or enable workers; retain the normal worker configuration. Higher-priority environment/command-line settings can override profile settings, so ensure `FOS_KAFKA_ENABLED` and `FOS_SOLACE_ENABLED` are not set to true.

Example local request (save the sample JSON as `yard-event.json`, with your actual event timestamp and unique `msgId`):

```bash
curl -i --user "fms-local:${FOS_LOCAL_PASSWORD}" \
  -H 'Content-Type: application/json' \
  --data-binary @yard-event.json \
  http://localhost:8080/fos/api/v1/inbound/fms/vehicle-yard-events
```

```json
{
  "msgId": "YARD-20261208-000001",
  "eventTimestamp": "2026-12-08T10:30:00+04:00",
  "vehicleId": "T501",
  "jobId": "JOB202612080001",
  "eventType": "TZ",
  "toPosition": {"blockId": "A01", "bay": "01", "laneNo": "01"}
}
```

Supported event types are `TZ`, `TP`, `EXIT`; apply the existing contract's position requirements. Timestamps require an explicit offset and must not exceed the configured future skew. Preserve the original timestamp and body when retrying the same event.

## Responses and retry behavior

- **202**: durably accepted/queued, not confirmation that TOS processed it. Save `data.receiptId` and poll the relative URL in the `Location` header (`GET /fos/api/v1/messages/{receiptId}`), using the same FMS credentials.
- **200** on a repeated POST: the original event is already delivered.
- **409 IDENTITY_CONFLICT**: the same FMS/event-type/`msgId` was sent with different content. Fix the producer; do not blindly change IDs to bypass deduplication. Other 409 states require delivery review in the admin console.
- **400**: invalid contract/JSON; **401/403**: authentication or authorization; **413**: payload exceeds the configured limit (default 256 KiB); **415**: wrong content type.
- **503 DURABLE_STORE_UNAVAILABLE** or a network timeout: retry with bounded backoff and the **same ID and body**. A timed-out response may have committed. Stable identity prevents a second delivery, including when switching from Kafka/Solace with the same identity and content.

Accepted messages use the existing ordered delivery, retry and recovery flow. Invalid/unauthenticated HTTP requests do not create inbox or broker-log entries. Never blindly resend uncertain outbound deliveries: use receipt status and the existing audited recovery controls.

The existing login/logout REST route remains `/fos/api/v1/inbound/fms/vehicle-login-logout` with scope `fos.sessions.write`. This change adds REST ingress for yard events only; it does not add an operation-status REST route. If operation-status events are required, retain their broker ingress separately rather than using the REST-only profile.
