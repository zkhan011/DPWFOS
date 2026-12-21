package com.dpw.fos.tos;

import com.dpw.fos.config.ConfigUpdate;

import static com.dpw.fos.tos.SourceRow.Hold;

import com.dpw.fos.admin.EndpointSettings;
import com.dpw.fos.contract.ContractValidator;
import com.dpw.fos.domain.*;
import com.dpw.fos.persistence.InboxRepository;
import com.dpw.fos.simulator.SimulatorConsole;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class JobIngestion {
  record Route(String origin, String simulatorMode, long settingsRevision, String actor) {
    static Route poll() {
      return new Route("TOS", null, 0, "scheduler");
    }

    String positionOrigin() {
      return "SIMULATED".equals(simulatorMode) ? "SIMULATED" : "REAL";
    }
  }

  record Result(
      String sourceId,
      String vehicleId,
      String status,
      String reason,
      String jobId,
      UUID receiptId,
      JsonNode payload,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
      List<JsonNode> sourceRows,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
      Map<String,String> mapping) {
    Result(String sourceId, String vehicleId, String status, String reason, String jobId,
           UUID receiptId, JsonNode payload) {
      this(sourceId, vehicleId, status, reason, jobId, receiptId, payload, null, null);
    }
  }

  private final JdbcTemplate db;
  private volatile TosRules r;
  private final JobMapper mapper;
  private final ContractValidator validator;
  private final InboxRepository inbox;
  private final SimulatorConsole simulator;
  private final EndpointSettings endpoints;

  JobIngestion(
      JdbcTemplate db,
      TosRules r,
      JobMapper mapper,
      ContractValidator validator,
      InboxRepository inbox,
      SimulatorConsole simulator,
      EndpointSettings endpoints) {
    this.db = db;
    this.r = r;
    this.mapper = mapper;
    this.validator = validator;
    this.inbox = inbox;
    this.simulator = simulator;
    this.endpoints = endpoints;
  }

  @Transactional
  public List<Result> process(List<JsonNode> source, Route route, boolean preview) {
    return process(source, route, preview, null);
  }

  // Synthetic keys are only used by this read-only entry point.
  List<Result> testRows(List<JsonNode> source, String position) {
    return process(source, new Route("TEST", "SIMULATED", 0, "preview"),
        true, position);
  }

  private List<Result> process(List<JsonNode> source, Route route, boolean preview, String testPosition) {
    var lock = ConfigUpdate.RULES.readLock();
    lock.lock();
    try {
      return group(source, route, preview, testPosition);
    } finally {
      lock.unlock();
    }
  }

  private List<Result> group(List<JsonNode> source, Route route, boolean preview, String testPosition) {
    Map<String, List<SourceRow>> groups = new TreeMap<>();
    List<Result> results = new ArrayList<>();
    Set<String> columns = new HashSet<>(List.of(RecapClient.COLUMNS.split(",")));
    columns.addAll(
        Arrays.asList(
            "mis_status_code", r.assignmentField(), r.revisionField(), r.priorityField()));
    for (JsonNode original : source) {
      // Keep only agreed recap columns in operator diagnostics.
      JsonNode n =
          original.isObject()
              ? ((ObjectNode) original.deepCopy()).retain(columns)
              : NullNode.instance;
      SourceRow row = new SourceRow(n);
      try {
        if (!n.isObject()) throw new Hold("recapObjs.recapObj[]: expected object");
        if (r.assignmentField() == null && RecapPickup.matches(row)) {
          groups.computeIfAbsent(RecapPickup.key(row), k -> new ArrayList<>()).add(row);
          continue;
        }
        if ("truck_mission_order".equals(r.assignmentField()))
          throw new Hold("truck_mission_order is a sequence, not a unique assignment ID");
        if (r.assignmentField() == null
            || r.assignmentField().equals("container_number")
            || r.assignmentField().equals("che_carry"))
          throw new Hold(
              "assignment-field: configure an authoritative assignment/cycle identifier");
        String id = row.require(r.assignmentField());
        if (id.length() > 256) throw new Hold("assignment-field: value too long");
        groups.computeIfAbsent(id, k -> new ArrayList<>()).add(row);
      } catch (Hold h) {
        results.add(review(null, List.of(row), route, preview, h.getMessage()));
      }
    }
    for (var entry : groups.entrySet()) {
      var rows = entry.getValue().stream().distinct().toList();
      try {
        results.add(assignment(entry.getKey(), rows, route, preview, testPosition));
      } catch (Hold h) {
        results.add(review(entry.getKey(), rows, route, preview, h.getMessage()));
      }
    }
    return results;
  }

  private Result review(
      String key, List<SourceRow> rows, Route route, boolean preview, String reason) {
    String vehicle = rows.getFirst().raw().path("che_carry").textValue();
    if (!preview) {
      String raw = array(rows).toString();
      db.update(
          """
          INSERT INTO tos_review(origin,fingerprint,vehicle_id,source_id,reason,raw_source)
          VALUES(?,encode(sha256(convert_to(?,'UTF8')),'hex'),?,?,?,?::jsonb)
          ON CONFLICT(origin,fingerprint,reason) DO UPDATE SET last_seen=now()
          """,
          route.origin(),
          raw,
          vehicle,
          key,
          reason,
          raw);
    }
    return new Result(key, vehicle, "HOLD_FOR_REVIEW", reason, null, null, null,
        preview ? rows.stream().map(SourceRow::raw).toList() : null, null);
  }

  private ArrayNode array(List<SourceRow> rows) {
    var a = JsonNodeFactory.instance.arrayNode();
    rows.forEach(x -> a.add(x.raw()));
    return a;
  }

  private Result assignment(String key, List<SourceRow> input, Route route, boolean preview, String testPosition) {
    var rows =
        input.stream().sorted(Comparator.comparing(x -> x.require("container_number"))).toList();
    var first = rows.getFirst();
    String vehicle = first.require("che_carry");
    String type = first.require("move_type");
    if (!Set.of("LOAD", "DSCH", "YARD").contains(type))
      throw new Hold("move_type: unsupported " + type);
    boolean pickup = r.assignmentField() == null;
    if (pickup && rows.size() != 1) throw new Hold("Conflicting LOAD rows for the same visit and container");
    if (!pickup && r.revisionField() == null) throw new Hold("revision-field: approved source time required");
    if (!pickup && r.priorityField() == null) throw new Hold("priority-field: confirmed priority required");
    var revision = pickup ? RecapPickup.revision(first) : first.revision(r.revisionField());
    for (var row : rows)
      if (!pickup && !row.revision(r.revisionField()).isEqual(revision))
        throw new Hold("source revision: inconsistent group");
    if (!preview)
      db.queryForObject(
          "SELECT pg_advisory_xact_lock(hashtextextended(?,0)) IS NULL",
          Boolean.class,
          "tos-assignment:" + route.origin() + ":" + key);
    List<Map<String,Object>> prior = testPosition != null ? List.of() :
        db.queryForList(
            "SELECT *,business::text AS saved FROM tos_assignment WHERE origin=? AND source_id=?",
            route.origin(),
            key);
    var previous = prior.isEmpty() ? null : prior.getFirst();
    if (previous != null && !vehicle.equals(previous.get("vehicle_id")))
      throw new Hold("source assignment: conflicting vehicle");
    var clock =
        previous == null ? null : ((java.sql.Timestamp) previous.get("revision")).toInstant();
    if (clock != null && revision.toInstant().isBefore(clock))
      throw new Hold("source revision: stale");
    var positions = testPosition != null ? List.of(testPosition) :
        db.queryForList(
            """
            SELECT current_pos FROM tos_vehicle_position WHERE origin=? AND vehicle_id=?
            AND current_pos IS NOT NULL AND event_time <= clock_timestamp()
            AND (origin='REAL' OR event_time >= clock_timestamp()-(? * interval '1 second'))
            """,
            String.class,
            route.positionOrigin(),
            vehicle,
            r.freshSeconds());
    var source = preview ? rows.stream().map(SourceRow::raw).toList() : null;
    String position = positions.isEmpty() ? null : positions.getFirst();
    JobMapper.Mapping m;
    if (pickup) {
      var missing = new ArrayList<String>();
      ObjectNode origin = null;
      if (position == null) missing.add("Confirm the current position of " + vehicle);
      else {
        try {
          origin = mapper.current(position);
        } catch (Hold ex) {
          missing.add(ex.getMessage());
        }
      }
      var draft = RecapPickup.draft(first, origin, r, missing);
      if (!missing.isEmpty()) {
        String reason = String.join(". ", missing);
        if (!preview) throw new Hold(reason);
        return new Result(key, vehicle, "HOLD_FOR_REVIEW", reason, null, null,
            draft.put("jobState", "DISPATCH"), source, pickupTrace(position, revision));
      }
      m = new JobMapper.Mapping(draft, "DISPATCH");
    } else {
      if (position == null)
        throw new Hold("REAL".equals(route.positionOrigin())
            ? "No usable position. Confirm the vehicle location in TOS job orders."
            : "VehicleStatus.currentPos: missing or stale");
      m = mapper.map(rows, mapper.current(position));
    }
    var business = m.business();
    var mapping = !preview ? null : pickup ? pickupTrace(position, revision) : Map.of(
        "assignment", r.assignmentField(), "revision", r.revisionField(), "priority", r.priorityField(),
        "destination", r.destinations().get(type + "-" + first.status()),
        "position", position, "version", r.version() == null ? "1" : r.version());
    var comparable = business.deepCopy();
    comparable.withArray("jobDetails").forEach(d -> ((ObjectNode) d).remove("fromPosition"));
    comparable.put("lifecycle", m.lifecycle());
    UUID job = previous == null ? UUID.randomUUID() : (UUID) previous.get("job_id");
    String state = m.lifecycle();
    UUID last = previous == null ? null : (UUID) previous.get("last_receipt");
    JsonNode old = null;
    if (previous != null) {
      try {
        old = RecapClient.JSON.readTree((String) previous.get("saved"));
      } catch (java.io.IOException ex) {
        throw new IllegalStateException(ex);
      }
      if (old.equals(comparable)) {
        if (!preview && revision.toInstant().isAfter(clock))
          db.update("UPDATE tos_assignment SET revision=? WHERE job_id=?", revision, job);
        return new Result(key, vehicle, "UNCHANGED", null, job.toString(), last, null, source, mapping);
      }
      if (revision.toInstant().equals(clock))
        throw new Hold("source revision: conflicting snapshot");
      if (Set.of("FINISH", "CANCEL").contains((String) previous.get("last_state")))
        throw new Hold("source assignment: already terminal; confirm new cycle");
    }
    if (old != null
        && (!old.path("jobType").equals(comparable.path("jobType"))
            || !containers(old).equals(containers(comparable))))
      throw new Hold("source assignment: move type or container membership changed");
    if (state.equals("INPROGRESS")) {
      if (!preview) save(route, key, vehicle, job, revision, comparable, state, last);
      return new Result(key, vehicle, state, null, job.toString(), last, null, source, mapping);
    }
    if (!state.equals("DISPATCH") && last == null)
      throw new Hold("jobState: no previously dispatched assignment");
    if (state.equals("DISPATCH") && last != null) {
      var changed = new HashSet<String>();
      var before = old;
      comparable
          .fieldNames()
          .forEachRemaining(
              k -> {
                if (!comparable.get(k).equals(before.get(k))) changed.add(k);
              });
      if (changed.isEmpty()
          || r.operationalUpdates() == null
          || !r.operationalUpdates().containsAll(changed))
        throw new Hold("jobState: unapproved operational change " + new TreeSet<>(changed));
      state = "UPDATE";
    }
    business
        .put("jobId", job.toString())
        .put("msgId", (route.simulatorMode() == null ? "TOS-" : "SIM-") + UUID.randomUUID())
        .put("eventTimestamp", OffsetDateTime.now(ZoneOffset.UTC).toString())
        .put("jobState", state);
    ContractValidator.Validated validated;
    try {
      validated =
          validator.validateAssignment(business.toString().getBytes(StandardCharsets.UTF_8));
    } catch (FosException ex) {
      throw new Hold("VehicleJob: " + ex.code);
    }
    if (preview) return new Result(key, vehicle, "MAPPED", null, job.toString(), null, business, source, mapping);
    if (route.simulatorMode() == null) {
      if (!r.dispatchEnabled()) throw new Hold("dispatch-enabled: automatic delivery disabled");
      try {
        var target = endpoints.resolve("vehicle-job");
        if (target == null || target.url() == null || !target.url().endsWith("/api/v1/vehicle_job"))
          throw new Hold("vehicle-job endpoint: configure the full FMS receiver URL");
        endpoints.validate(target.url());
      } catch (FosException ex) {
        throw new Hold("vehicle-job endpoint: " + ex.code);
      }
    }
    var receipt =
        route.simulatorMode() == null
            ? inbox.accept(MessageType.VEHICLE_JOB, validated, "{\"transport\":\"TOS_RECAP\"}")
            : simulator.dispatch(
                validated.raw(), route.simulatorMode(), route.settingsRevision(), route.actor());
    if (route.simulatorMode() == null && state.equals("DISPATCH"))
      db.update(
          "INSERT INTO tos_dispatch_position VALUES(?,?,?)",
          receipt.receiptId(),
          positions.getFirst(),
          r.freshSeconds());
    save(route, key, vehicle, job, revision, comparable, state, receipt.receiptId());
    db.update(
        "INSERT INTO tos_command VALUES(?,?,?,?,?::jsonb)",
        receipt.receiptId(),
        job,
        revision,
        r.version(),
        array(rows).toString());
    return new Result(key, vehicle, "QUEUED", null, job.toString(), receipt.receiptId(), business);
  }

  private Map<String, String> pickupTrace(String position, OffsetDateTime revision) {
    return Map.of("assignment", "move_type + operation_visit + container_number",
        "revision", RecapPickup.REVISION, "sourceTime", revision.toString(),
        "priority", RecapPickup.PRIORITY, "destination", RecapPickup.DESTINATION,
        "position", Objects.toString(position, "Missing"), "version", "Single LOAD pickup");
  }

  List<Result> sample(List<JsonNode> rows, String position) throws java.io.IOException {
    var sources = new org.springframework.boot.env.YamlPropertySourceLoader().load("examples",
        new org.springframework.core.io.ClassPathResource("application-tos-demo.yml"));
    var demo = new org.springframework.boot.context.properties.bind.Binder(
        org.springframework.boot.context.properties.source.ConfigurationPropertySources.from(sources))
        .bindOrCreate("fos.tos", TosRules.class);
    if (!demo.locations().containsKey(position)) throw new FosException(400, "USE_DEMO_POSITION_QC01");
    var exampleMapper = new JobMapper(RecapClient.JSON, demo, new LocationMappings(db, demo, validator));
    return new JobIngestion(db, demo, exampleMapper, validator, inbox, null, endpoints)
        .testRows(rows, position);
  }

  private Set<String> containers(JsonNode business) {
    Set<String> numbers = new HashSet<>();
    for (var detail : business.path("jobDetails"))
      numbers.add(detail.at("/container/cntrNo").asText());
    return numbers;
  }

  private void save(
      Route route,
      String key,
      String vehicle,
      UUID job,
      OffsetDateTime revision,
      JsonNode business,
      String state,
      UUID receipt) {
    db.update(
        """
INSERT INTO tos_assignment(origin,source_id,job_id,vehicle_id,revision,business,last_state,last_receipt)
VALUES(?,?,?,?,?,?::jsonb,?,?) ON CONFLICT(origin,source_id) DO UPDATE SET
revision=excluded.revision,business=excluded.business,last_state=excluded.last_state,last_receipt=excluded.last_receipt
""",
        route.origin(),
        key,
        job,
        vehicle,
        revision,
        business.toString(),
        state,
        receipt);
  }

  @org.springframework.context.event.EventListener
  public void applySettings(ConfigUpdate change) {
    if (change.isTos()) r = change.tos();
  }
}
