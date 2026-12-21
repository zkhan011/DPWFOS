# TOS job orders

FOS reads Recap for logged-in vehicles. The same inbox stores mapped jobs, simulator commands and canonical API requests. Delivery workers post the original UTF-8 JSON to FMS and record each attempt. Existing FMS session, REST yard-event and Solace status ingress still lead back through FOS. The latest VehicleStatus projection updates in the inbox transaction.

## Upgrade and rollback

1. Back up PostgreSQL. Pause new simulator work and drain in-flight requests before deploying. Apply Flyway through V7 once using the migration role. Local startup uses Flyway. For managed environments use the existing FOS_MIGRATE, FOS_MIGRATION_USER and FOS_MIGRATION_PASSWORD settings. Give the runtime role DML access to the new tables. V7 seeds real positions from retained inbox events. Fresh status may still be required.
2. Deploy the Java 21 WAR. The Recap adapter, scheduler and automatic dispatch start disabled. Set the complete vehicle-job route in **Endpoint settings**, including the path `/api/v1/vehicle_job`. Confirm receiver deduplication only after agreement. Deploy independent TOS and FMS credentials. Production requires approved hosts and verified HTTPS.
3. Supply the confirmed mapping configuration below. Set `fos.tos.enabled=true` and review **TOS job orders → Preview TOS Jobs**. Preview reads the source and maps against existing assignments without accepting messages, writing holds, advancing the checkpoint or changing the lease. Generated preview IDs and timestamps are provisional. Manual actions are audited.
4. After approval, set `fos.tos.dispatch-enabled=true`. Use **Poll Now** for one fenced cycle. Check the actual receipt and response before turning on scheduled polling. The interval is stored in PostgreSQL, initially 15 seconds, adjustable from 1 to 86400. Disabling the adapter blocks new real cycles. Disabling scheduling leaves Poll Now available. An acquired cycle may finish. Committed deliveries remain under worker control.
5. For rollback disable polling and simulation, reconcile attempts and pause workers before reverting the application. Retain the additive V7 data. Earlier workers lack the new first-send position guard. Drain or isolate affected jobs before running them.

## Kafka-free simulator

Use a disposable local database and set FOS_DB_URL, FOS_DB_USER, FOS_DB_PASSWORD and a local FOS_LOCAL_PASSWORD of at least 16 characters. Build and run from the repository root.

```sh
./mvnw clean package
java -jar target/fos-integration-0.2.0.war --spring.profiles.active=local,tos-demo
```

Open `/admin`, enable the simulator with a reason and select Simulated FMS. Simulate login for SIM-TRUCK-01, then VehicleStatus with currentPos QC01. Load the raw scenario, preview and send. The demo profile supplies synthetic rules only and blocks real FMS selection and real polling. The raw sample uses [a Recap envelope](../contracts/examples/tos-recap.json). See the [source schema](../contracts/schemas/tos-recap.schema.json), [mapped output](../contracts/examples/tos-vehicle-job.json) and [canonical contract](../contracts/schemas/vehicle-job.schema.json).

For canonical tests choose a pickup or delivery scenario, edit the JSON, optionally select a pair or suspended priority, validate and send. Update, cancel and finish preserve the draft jobId and create fresh command IDs. Clone starts a new assignment. The mock selector applies to new mock submissions. A browser retry with the same submission token returns the stored result. Use a fresh vehicle for independent failure tests because unresolved earlier commands block that vehicle's stream. Disabling the simulator pauses queued simulator deliveries and stops its loopback server. In-flight HTTP calls may finish or need reconciliation.

For simulated TOS with real FMS use the local profile with `fos.kafka.enabled=false`, approved real location mappings, FOS_SIMULATOR_FMS_HOSTS and FOS_SIMULATOR_FMS_TOKEN. Set the complete real URL on the simulator page. The saved URL, revision and mode are checked on submission. A real dispatch requires a recent real IN session and matching real position in each fromPosition. Use the real FMS login API and approved VehicleStatus queue. Simulated state cannot satisfy either check. Keep the existing four baseline simulator routes on loopback. Production excludes simulator routes.

## Recap settings

Use external Spring configuration under `fos.tos`. The local endpoint defaults to the supplied SIT Listing address. Add its hostname to FOS_ALLOWED_HOSTS only on authorised networks. The default local allowlist includes only loopback. Use FOS_TOS_ENDPOINT for overrides. Keep tokens outside configuration committed to Git.

| Property | Default or requirement |
|---|---|
| enabled, dispatch-enabled | false, false |
| endpoint, bearer-token | External URL and optional separate bearer token. Blank token sends no Authorization header. |
| initial-delay-ms, connect-seconds, response-seconds | 10000, 5, 10 |
| batch-size, max-uri, max-bytes | 40 vehicles, 8192 encoded characters, 2097152 bytes per response |
| concurrency, lease-seconds, max-backoff-seconds | 1 parallel batch request, 120 second cycle lease, 300 second backoff cap |
| page-parameter, pages-pointer, max-pages | Confirm a one-based page query name and JSON Pointer to total pages, for example /totalPages. Maximum 100 pages. Alternatively set unpaged-confirmed only after verifying the service returns all rows. |
| assignment-field | Confirm a globally unique assignment/cycle field shared by all members of the lift. A new logical assignment needs a new key. |
| revision-field | Offset timestamp shared by the group, increasing on each business change. Use PostgreSQL microsecond precision. |
| priority-field | Confirm a source priority. Numeric strings retain leading zeros. 0 means known empty, 1 highest, 100 and above suspended. The existing identifier length limit applies. |
| version, fresh-seconds | Rule version 1, 30 seconds separates recent and last known real positions and limits simulated status age. Increment version when changing mappings. |
| locations | Map exact currentPos values to JSON strings encoding complete canonical positions. GPS alone cannot identify a business lane. |
| destinations, yard-grammar | Map TYPE-status to an approved field. Use a full-match pattern with named block and bay groups. Explicitly constrain row and tier. |
| vehicle-positions, twin-flags, pools, cone-plan | Approved raw position to F/A/M/0, lift code to T/Y/N, quay crane to pool, and required business default. Use the key missing only for an approved missing-position rule. |
| recognised-stages | Approved TYPE-status for non-dispatch stages and TYPE-status-job_step for any supplied job_step. |
| operational-updates | Optional approved changes to seqNo, vesselVisit or jobDetails. Changing vehicle, job type or container membership requires review. |
| active-crane-statuses, cancellation-statuses, cancellation-approved, completion-statuses | Explicit crane status evidence. Cancellation approval defaults to false. Completion values require business confirmation. |

Use [application-tos-demo.yml](../src/main/resources/application-tos-demo.yml) for the configuration shape. Its example assignment_id, source_revision, priority, DSCH-8, location and lift values belong to the fixture. The real Listing contract still needs confirmation of assignment, revision and priority columns. Configured additional columns are requested alongside the supplied list. RIDS and RILD remain held.

## Mapping decisions

| Source evidence | Action and next destination |
|---|---|
| LOAD status 2 | LOAD, dispatch pickup. Configure current_container_position for a confirmed yard pickup. |
| DSCH status 7 | LOAD, dispatch pickup. Configure quay_crane for a confirmed QC pickup. |
| YARD status 2 | LOAD, dispatch pickup. Configure the approved source yard field. |
| Confirmed later LOAD stage | UNLOAD, track INPROGRESS. A delivery can point to quay_crane. |
| Confirmed later DSCH or YARD stage | UNLOAD, track INPROGRESS. A delivery can use planned_yard_position. |
| Facility address | mi_facility_in_name or mi_facility_out_name is usable only when selected by stage and matched by the configured yard grammar. |
| Confirmed cancellation or completion evidence | CANCEL or FINISH for an existing dispatched job. Unapproved cancellation candidates go to review. |
| Absent row, timeout, partial snapshot or unknown status | No terminal command. Investigate held rows and retrieval failures. |

The dispatch predicate uses status 2 for LOAD/YARD and 7 for DSCH. A configured destination decides the actual next stop. The synthetic DSCH fixture deliberately exercises planned yard parsing. Tractor lane comes from tractor_operation_lane. The trailing letter in 75C86K.3 is never used as the lane. POW comes from the configured pool lookup. The vehicle's current position is excluded from assignment change detection. A moving vehicle alone cannot trigger UPDATE.

IDs are copied as strings. Weight conversion uses exact decimal tonnes × 1000. Null stays null. Fractional kilograms, negative values and integer overflow cause holds. Grouping requires the configured assignment key, matching vehicle, revision, type, action, visit, priority and lift type. N requires one container. T and Y require two distinct containers. The wire middle code is M. A C alias needs explicit approval. The two status aliases must agree. The application never creates a blank job for an empty list.

## Operator recovery

Each poll claims a PostgreSQL owner UUID. Set the lease above the worst-case duration of retrieval and mapping. After lease expiry a new instance can take over. The old owner's writes roll back if the final ownership check fails. A failed batch or page invalidates the retrieval. HTTP failures back off to the configured cap, including Retry-After on 429. The next due time starts after completion. No valid vehicle IDs means zero HTTP requests.

Review held source rows, correct the mapping or source, preview again and poll. Historical holds remain visible. Review payload and response retention for the new source and submission tables before deployment. Before the first real send, FOS checks that the stored position still matches the job. A missing, future-dated or changed position blocks delivery. Age alone does not block it. Retries reuse the exact saved bytes. The receiver must return a matching string msgId and string code. Code 0 indicates command acceptance. 1001 indicates business rejection. HTTP 202 and uncertain outcomes require receiver evidence. Open the receipt under **Message history** and record a reason for audited recovery. Never use FINISH to resolve a transport timeout.

Canonical API check against an authorised local receiver with a real login, using the existing local user and password prompt:

```sh
curl -i -u tos-local -H 'Content-Type: application/json' \
  --data-binary @contracts/examples/vehicle-job.json \
  http://127.0.0.1:8080/fos/api/v1/inbound/tos/vehicle-jobs
curl -u tos-local "http://127.0.0.1:8080/fos/api/v1/messages/$RECEIPT_ID"
```

For PostgreSQL tests use a disposable database with FOS_TEST_JDBC_URL, FOS_TEST_DB_USER and FOS_TEST_DB_PASSWORD or Docker. Run `./mvnw -Dtest='*Test,SimulatorConsoleIT,JobFlowIT' package`. The full broker suite uses `./mvnw -Pdocker-it verify`.

## Configure polling and authorize real vehicles

In **Admin → TOS job orders → Polling connection**, enter the base Recap Listing URL without query parameters. FOS appends the vehicle filters. The deployment host allowlist and transport restrictions still apply. Choose **Replace override headers** and enter one HTTP header per line, for example `X-Terminal: T2`. Saving applies the connection to the next preview or poll. A cycle already in progress keeps its settings.

The fixed media type `application/json` for `Accept` and `Content-Type` can be saved without a key. To store other header values, provision `FOS_TOS_HEADER_KEY` as a persistent secret on every FOS replica. Generate 32 random bytes once, for example with `openssl rand -base64 32`. Only header names are shown after saving. A URL override has its own headers. When changing destination, replace the headers or submit an empty replacement to clear them. **Restore deployment URL and headers** restores the configured endpoint and deployment bearer token.

In **Admin → Vehicle login profiles**, allow the exact `vehicleId` and `userId` pair sent by FMS. The FMS integration still authenticates using its service credential. Unapproved real REST logins return HTTP 403 with `FMS_VEHICLE_USER_NOT_ALLOWED`. Unapproved Solace session events are quarantined. Disabling a profile closes its matching real session immediately. Re-enabling it requires a fresh FMS login. Simulated sessions are independent.

**Upgrade to V8:** The allowlist starts empty and the migration closes existing real sessions. Provision profiles and have approved operators log in again before resuming vehicle polling.

### Console configuration

Open **Admin → TOS job orders** and paste either the base URL or the complete Recap Listing URL. FOS removes its generated query and builds fresh filters on each request. For the local terminal endpoint, enter `http://172.20.14.63:8081/rest/recap/Listing`, select **Approve this hostname for the TOS polling connection** and save. Outside local development use HTTPS. Approval applies only to the saved TOS polling host. Changing the destination with stored credentials requires replacing or clearing the headers. Select **Preview TOS Jobs** after an authorized vehicle logs in.

**Admin → Configuration** groups service settings for TOS processing, TOS mapping, Kafka, Solace, the simulator, UITV and delivery. Save each group before editing the next. Save and apply updates the running instance. The next poll uses the new TOS settings. Broker changes can reconnect consumers. Check connection health in Control center before resuming traffic. Command-line options take precedence. Blank overrides use the deployment configuration. The live polling URL, headers, adapter switch, schedule, endpoint routes and profiles continue to apply through their own screens.

The service account needs write access to the persistent settings directory. The default file is `config/fos-console.json` relative to the process working directory. Apply service settings to each running instance separately. File writes outside the console do not publish live updates. Set `--fos.console.settings-file=/path/to/fos-console.json` to use another location. To recover from an incorrect startup setting, stop the service and restore the previous configuration file or move it aside. Database access, TLS material, service passwords, admin authentication and the polling header encryption key are supplied by the deployment.

### Missing or stale vehicle position

Apply Flyway V10 with the application upgrade. FOS retains the last nonempty `currentPos` and its observation time in `tos_vehicle_position` across restarts. A VehicleStatus without a position leaves both values unchanged. A newer position replaces a manual confirmation. Conflicting positions at the same timestamp still block dispatch.

For an eligible real vehicle, FOS uses the latest stored mapped position for every dispatch detail. When telemetry stops, the same position remains usable without an age limit, even across restarts or a later login. The original observation timestamp is preserved. Verify the location before dispatch if a vehicle could have moved during an outage. Scheduled polling uses the same fallback automatically. Simulated vehicles still require a recent simulated position.

In **Admin → TOS job orders → Vehicle sessions and positions**, enter the logged-in vehicle ID, choose the approved `fos.tos.locations` key and select **Confirm real position**. In **Real FMS** mode you can also select the vehicle and choose the location beside the draft. Preview the job to check the mapped `fromPosition`. FOS resolves it again at submission, replacing any draft value and preserving `toPosition`. A newer VehicleStatus takes priority over the previous observation.

The admin form posts `vehicle` and `currentPos` to `/admin/tos/manual-position` with the session CSRF token. FOS audits the operator and position locally. It creates no synthetic FMS event. The confirmation can release waiting jobs immediately. A recent observation is protected from manual changes for `fos.tos.fresh-seconds` (default 30 seconds). If no position has ever been recorded, confirm it manually and poll held Recap rows again. If no locations appear, configure the approved mappings first.

### Approve an unmapped currentPos

Apply Flyway V11 and ensure the runtime role has SELECT and INSERT on `tos_location_mapping`. Open **Admin → TOS job orders → Vehicle sessions and positions**. The Real FMS simulator's mapping link opens the same page with the reported key filled in. Check the key against the latest real observation.

1. Use the exact VehicleStatus `currentPos`, including case and punctuation. The vehicle ID identifies the reporting vehicle. It is not the location key.
2. Verify that this key always represents one location across the fleet. For QC, enter the crane ID and lane, plus bay if applicable. For YARD, enter the block ID, bay and lane. Preserve leading zeros.
3. Confirm the mapping and click **Approve mapping**. This is a fleet-wide change. Automatic polling can use the mapping immediately. If the key is ambiguous, correct the source data instead.
4. Preview the job and verify each `fromPosition` before sending. If no observation exists, use **Confirm real position** separately.

FOS records the approving admin and timestamp. The form cannot overwrite an existing mapping. Deployment mappings from `fos.tos.locations` take precedence over database mappings. No restart is required for new admin approvals. Approval alone does not create a VehicleStatus or update an observation timestamp.

### Test TOS mapping without sending a job

Go to **Admin → TOS job orders → Test job mapping**.

1. Choose **Simulated TOS** to edit a Recap payload. Load a discharge, load or yard example. Example rules are isolated from live settings. They use QC01 and never enable the simulator or connect to a receiver.
2. Choose **Active FOS rules** to check the same rows using your current mapping settings. Use an approved position key. One test position applies to all rows. The test treats each assignment as new, so lifecycle updates requiring a previous dispatch need the real preview or a stateful simulator session.
3. For **Real TOS**, save the polling URL and headers. Enable real TOS queries in Configuration and turn on the adapter under TOS job orders. Confirm pagination and log in an approved vehicle. You can leave job dispatch and scheduled polling off. Preview reads live Recap rows for eligible vehicles and checks assignment history.
4. Choose an assignment. The left panel groups agreed Recap fields by assignment. The right panel shows the proposed FMS request. The table below traces source columns and configured rules to the generated fields. Review the reason if a job is held. Unchanged or in-progress assignments produce no new request.
5. Preview writes an audit entry only. It creates no job, session or delivery. A separately enabled scheduler can still dispatch. Use **Message history** for actual FMS responses.

Use the search on **Configuration** to find settings by purpose or property key. Mapping values are JSON objects. For example, a synthetic origin mapping can be entered as `{"QC01":{"type":"QC","cranePosition":{"QCId":"QC01","laneNo":"01"}}}`. Confirm real crane and lane values locally. The location approval form is also available for keys containing punctuation.

The server validates each section and rejects stale edits. Console changes do not edit environment variables, secrets or deployment files. Command-line overrides remain authoritative. Save a group before moving to another. Disabling delivery workers pauses new claims while active attempts can complete. Changing Kafka group IDs may replay messages. Check Kafka and Solace connectivity after changing broker settings.

### Preview a single UnitVO LOAD pickup without an assignment column

Leave the assignment field blank. Use **Real TOS** or paste the listing into **Simulated TOS → Active FOS rules** with a test position. The pickup rule matches only LOAD, status 2, LD-To Pick, NT, C and Inactive. A held draft shows missing values and creates no job. A configured assignment field takes precedence.

| Recap source | Pickup interpretation |
| --- | --- |
| move_type + operation_visit + container_number | One LOAD assignment per visit and container. Conflicting rows are held. |
| job_step_change_tm | Revision in Dubai local time (yy-MM-dd HH:mm:ss) or ISO with offset |
| truck_mission_order | seqNo only |
| current_container_position and tractor_operation_lane | For 75C86K.3 use block 75C and bay 86 with the supplied lane. The vehicle starts at its separately mapped current position. |
| on_truck_position C and mi_is_pier_twin NT | vehiclePos M and twinFlag N |
| quay_crane | Lookup key for the approved FMS work pool |

Keep **Approve single LOAD pickup rule** off until TOS confirms uniqueness and revision semantics and FMS confirms these codes, lane and address rules. If a container can have multiple LOAD cycles on one visit, use an authoritative assignment field instead. Configure the pool and cone plan, verify the vehicle position, then save the rule in **Configuration → TOS mapping**. The setting applies to subsequent polls, including any enabled scheduler. Other stages and twin lifts still require the general assignment mapping.
