# Solace events, session freshness and delivery recovery

## Dedicated status queues

The default enabled Solace configuration now binds the three dedicated status queues. See [status queue setup and contracts](solace-status-queues.md) for VehicleStatus, VehicleOperationStatus and CraneOperationStatus. All flows are FMS → FOS → TOS or TOS → FOS → FMS. The shared topic-routed consumer below is optional legacy behavior and requires `FOS_SOLACE_LEGACY_ENABLED=true`.

## Event path

FMS publishes JSON events to Solace. FOS is a consumer: it binds to a **pre-provisioned durable queue** using the Solace Java JCSMP API over SMF, stores each accepted event in the existing inbox/delivery pipeline, and forwards it to the configured TOS HTTP endpoint. FOS is not a Solace event publisher. Kafka remains supported independently.

FMS may use any standard MQTT 3.1.1/5.0 client to publish to Solace; it does not need the JCSMP library used inside FOS. Use MQTT QoS 1, **retain=false**, stable business `msgId` on retries, and the same JSON contracts already used by Kafka/HTTP. Do not wrap the payload in a new envelope.

| Event | Default Solace topic | FOS receiver route |
| --- | --- | --- |
| VehicleYardEvent | `fos/fms/vehicle-yard-event/v1` | `vehicle-yard-event` → TOS |
| VehicleOperationStatus | `fos/fms/vehicle-operation-status/v1` | `vehicle-operation-status` → TOS |
| Vehicle login/logout | `fos/fms/vehicle-login-logout/v1` | `vehicle-login-logout` → TOS |

Login/logout keeps the existing `action: IN/OUT`, `msgId`, `eventTimestamp`, `vehicleId`, `userId`, and `userName` structure. TOS jobs continue to enter FOS through REST and leave for FMS through HTTP. Solace does not change the job contract or the receiver acknowledgment contract.

These topic/queue names are configurable proposed defaults, not claims that DPW has provisioned them. The Solace team must provision queue `fos.fms.events.v1` (durable, preferably exclusive for arrival ordering), add the three exact topic subscriptions, enable ingress/egress, configure spool quota/TTL/DMQ, and grant FOS consume access. FMS needs publish permission on those topics. FOS does not auto-create queues or subscriptions in production.

## Connection settings

Configure via `application.yml` or the corresponding environment variables:

| Environment variable | Purpose |
| --- | --- |
| `FOS_SOLACE_ENABLED` | `true` to start the consumer; default `false` |
| `FOS_SOLACE_HOST` | Broker SMF URL, e.g. `tcps://broker.example:55443`; obtain the actual port from the Solace team |
| `FOS_SOLACE_VPN` | Message VPN containing the queue |
| `FOS_SOLACE_USER`, `FOS_SOLACE_PASSWORD` | FOS consumer credentials, supplied externally |
| `FOS_SOLACE_QUEUE` | Pre-provisioned durable queue |
| `FOS_SOLACE_BROKER_ID` | Stable logical broker/environment label in logs |
| `FOS_SOLACE_YARD_TOPIC`, `FOS_SOLACE_OPERATION_TOPIC`, `FOS_SOLACE_SESSION_TOPIC` | Exact subscribed topic names |
| `FOS_SOLACE_TRUST_STORE`, `FOS_SOLACE_TRUST_STORE_PASSWORD` | Java truststore for the broker CA if needed |

TLS certificate and hostname validation are enabled. Plain `tcp://` is accepted only in the local profile with production disabled. The FOS SMF port is **not** the MQTT publishing port used by FMS. FMS needs its own MQTT host/port, VPN mapping and credentials from the broker team. This first adapter supports username/password authentication and a single broker service URL (use the supplied HA/load-balanced service address). It does not configure broker infrastructure or certificate-based client authentication through the UI.

For Solace-only local testing, activate `local,solace-local` and supply the real test broker settings. The optional profile disables Kafka and the Kafka-based built-in simulator; ordinary REST ingress, TOS/FMS routing, message history and UITV remain available. The existing automatic simulator still uses Kafka. Production continues to require approved contracts, receiver routes, API/database TLS and external authentication. Kafka TLS is required only when its listener is enabled; Solace enforces its own TLS policy.

## Durable acknowledgment and diagnostics

- FOS consumes synchronously from one flow, with client acknowledgments and a transport window of one.
- The accepted inbox entry (including session update) and Solace log entry commit in one database transaction. Only then is the broker message acknowledged.
- If the database or transaction fails, the flow/session closes without acknowledgment and reconnects with bounded exponential delay (1–30 seconds). The broker can redeliver the event. A crash after commit but before acknowledgment produces a duplicate receipt, not another delivery.
- Invalid JSON/contracts, unsupported body types, unexpected topics, oversized payloads and conflicting message identities are recorded as quarantined events before acknowledgment, preventing permanent poison-message loops. Oversized payloads retain hash/size rather than raw bytes. Configure broker-side maximum message size as well; the Java SDK receives the frame before the application size check.
- Solace logs record every committed consumption attempt, including redelivery, optional application message ID, topic, queue, broker label, receipt and validation failure. Duplicate valid events link to the original inbox receipt. No credentials or transport Authorization headers are logged by application code.
- `/admin/solace` exposes logs and sanitized connection state; `/admin/solace/{id}` shows escaped/masked payload previews. JSON credential fields are masked as in existing message history. Payload bodies follow the existing configurable log-retention policy (default seven days), with inbox legal holds respected. Metadata remains searchable.
- Readiness includes the Solace consumer when enabled. Disabled Solace is healthy; CONNECTING/RECONNECTING is not ready. Idle connected consumers are healthy even without recent messages. If the broker stops delivering because of administrative queue policy, check the broker and queue in addition to consumer connectivity.
- If both Kafka and Solace carry the same events, preserve identical business IDs and bodies. Inbox deduplication is shared across transports. FOS preserves acceptance order per existing stream; it does not infer a global source sequence across two independent brokers.

## Session and queue policy

The **Control center** is the post-login landing page. It shows delivery counts, worker configuration, Solace state, oldest unresolved deliveries, blocking receipts and vehicle session freshness. Kafka is labeled as configured on/off, not falsely presented as live connectivity.

Defaults stored in PostgreSQL:

- Login eligibility expires **12 hours after the source login event timestamp**, even if logout never arrives. It does not get extended by duplicates, late arrival or an application restart. The historical IN remains unchanged; the UI labels it “Session expired”. FOS does not fabricate or forward a logout.
- A fresh FMS login is required before sending a normal `DISPATCH` job. Missing/expired/logged-out sessions put it in `WAITING_SESSION`. The worker rechecks before sending; a later valid login releases the same queued receipt. Simulated and REAL sessions remain separate.
- Normal CANCEL, FINISH and UPDATE commands are exempt from the session eligibility check, but still obey stream ordering. A prior unresolved dispatch can block them until reviewed; FOS does not assume a cancel reached FMS merely because it was accepted locally. Manual simulator dispatch retains its existing logged-in-vehicle requirement.
- An **unsent** dispatch waiting longer than **24 hours after FOS receipt** becomes EXPIRED and requires review. This deadline is checked before HTTP as well as by maintenance. It never silently expires a job that already has a recorded HTTP destination and may have reached the receiver.
- Admins can change login validity (5–4,320 minutes) and unsent-job wait (5–10,080 minutes), with revision protection and an audit reason. Changes affect existing records immediately. Agree these limits with terminal operations; if FMS sessions may exceed the limit, FMS must publish a fresh valid login event. No heartbeat extension is inferred from unrelated telemetry.

A logout can still race an already-started HTTP request. FOS cannot retract that request or atomically coordinate a remote FMS with a local DB session. FMS must enforce its own execution/session rules and process cancellation according to the agreed contract.

## Recovery actions

Open a message from the worklist or message history. All actions require ADMIN, CSRF, an explicit reason and a unique request token. Duplicate submissions are idempotent. Row locking prevents racing an active worker.

| State / condition | Behavior and next action |
| --- | --- |
| PENDING | Automatically claimed when workers are enabled, its stream is unblocked and circuit delay permits. “Schedule pending delivery” nudges the existing row; it never creates a second message. |
| RETRY_WAIT | Automatic bounded retry with existing backoff/Retry-After. The UI cannot bypass an active retry delay. |
| WAITING_SESSION | Waits for a fresh matching-origin login. Does not burn HTTP retry budget or repeatedly send while logged out. |
| EXHAUSTED / BUSINESS_REJECTED / QUARANTINED delivery | Resolve the underlying receiver/route issue, then request another bounded retry cycle using the same message identity and original destination snapshot. Total attempt numbers remain monotonic. |
| UNKNOWN / REMOTE_ACCEPTED | No blind resend. Verify with the receiver and record evidence. Confirm completed, or confirm not processed before requesting another bounded cycle. |
| IN_FLIGHT | No recovery mutation. A worker crash/expired lease becomes UNKNOWN through maintenance even when workers are disabled. Late workers are fenced from overwriting the result. |
| DELIVERED / CLOSED | No resend action. |
| EXPIRED operation status | Never resend stale operation state. Ask FMS for a fresh event. |
| Payload removed | Resend refused. Metadata can still be reviewed. |
| Earlier stream item unresolved | UI links directly to the blocking receipt. Review it before progressing later work. |
| Obsolete/failed message requiring stream release | “Close in FOS” requires verified review/evidence. It marks CLOSED and releases ordering, without pretending success or cancelling anything remotely. |
| Broker restart/disconnect, DB outage, invalid event, duplicate/reordered login | Durable redelivery/deduplication, quarantine and source-time session ordering apply as above. Equal-time logout wins over login. |

Retrying does not edit JSON, mint a new message ID or switch an already-attempted destination. Existing maximum attempts apply per explicitly approved retry cycle. A successful HTTP delivery still requires a matching message ID and business completion code; HTTP 202 is not treated as completed. Unconfirmed ambiguous network/server failures remain UNKNOWN. These rules prevent FOS from promising end-to-end exactly-once execution when the receiver does not provide idempotency.

## Upgrade and verification

Apply Flyway **V5__solace_and_recovery.sql** before starting this version. It adds Solace diagnostics, operating policy, recovery-request audit identities, retry-cycle tracking and CLOSED state. Give the runtime DB role access to the new tables according to its existing operational privileges. Existing Kafka configuration remains intact, and Solace stays disabled until explicitly enabled. Review the new default login requirement before sending production dispatches.

Tests include real PostgreSQL recovery/session scenarios, actual JSP rendering/CSRF/escaping, and a Docker integration test that publishes MQTT QoS 1 to a Solace broker, consumes with the Java adapter, checks duplicate handling, and injects a database failure to verify redelivery. No live DPW broker credentials are included or used. Joint testing against the deployed Solace VPN, ACLs, TLS chain, HA address, queue quota/DMQ policies and FMS payloads is still required.

### Protocol references

- [Solace MQTT support](https://docs.solace.com/API/MQTT/MQTT-get-started.htm)
- [Receiving guaranteed messages and durable queues](https://docs.solace.com/API/API-Developer-Guide-JCSMP/JCSMP-API-Receiving-Guaranteed-Messages.htm)
- [Application acknowledgments](https://docs.solace.com/API/API-Developer-Guide-JCSMP/JCSMP-API-Acknowledging-Messages.htm)
- [JCSMP connection and TLS properties](https://docs.solace.com/API-Developer-Online-Ref-Documentation/java/com/solacesystems/jcsmp/JCSMPProperties.html)

## Java dependency compatibility and a consumer stuck at CONNECTING

Spring Boot 3 uses Netty 4.1. Keep JCSMP at 10.28.2 with this application; JCSMP 10.29 and later require Netty 4.2.7+ and are not supported with Spring Boot 3 according to the [Solace compatibility guide](https://docs.solace.com/API/API-Developer-Guide-JCSMP/JCSMP-API-Supported-Environments.htm). Do not upgrade JCSMP independently of the framework dependency baseline.

The previous JCSMP 10.30.2 / Netty 4.1 combination reproduces `NoClassDefFoundError: io/netty/channel/MultiThreadIoEventLoopGroup` during session creation. A binary linkage error could previously terminate the submitted consumer task silently while the UI stayed CONNECTING. The consumer now reports FAILED for linkage errors and logs the stack trace. The UI also shows the last connection phase: CONFIGURING_TLS, CREATING_SESSION, CONNECTING_BROKER, BINDING_QUEUE or RECEIVING. Ordinary failures retain reconnect/backoff behavior. Readiness is down for FAILED.

After upgrading, stop the application, reload Maven dependencies, run `mvnw.cmd clean verify`, and restart the rebuilt application. Inspect `mvnw.cmd dependency:tree -Dincludes=com.solacesystems:sol-jcsmp,io.netty:*` if an IDE still uses old jars. Keep TLS verification enabled; this dependency correction does not require changing broker credentials or weakening trust checks.
