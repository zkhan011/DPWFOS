package com.dpw.fos.simulator;

import com.dpw.fos.config.ConfigUpdate;

import com.dpw.fos.config.FosProperties;
import com.dpw.fos.contract.ContractValidator;
import com.dpw.fos.domain.*;
import com.dpw.fos.modules.ModuleControl;
import com.dpw.fos.tos.LocationMappings;
import com.dpw.fos.persistence.InboxRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class SimulatorConsole {
  private final JdbcTemplate db;
  private final TransactionTemplate tx;
  private final ContractValidator validator;
  private final InboxRepository inbox;
  private final ModuleControl modules;
  private volatile SimulatorProperties simulator;
  private volatile FosProperties fos;
  private final Environment env;
  private final ObjectMapper mapper;
  private final LocationMappings locations;

  public SimulatorConsole(
      JdbcTemplate db,
      TransactionTemplate tx,
      ContractValidator validator,
      InboxRepository inbox,
      ModuleControl modules,
      SimulatorProperties simulator,
      FosProperties fos,
      Environment env,
      ObjectMapper mapper,
      LocationMappings locations) {
    this.locations = locations;
    this.db = db;
    this.tx = tx;
    this.validator = validator;
    this.inbox = inbox;
    this.modules = modules;
    this.simulator = simulator;
    this.fos = fos;
    this.env = env;
    this.mapper = mapper;
  }

  private void available() {
    if (!simulator.available()
        || fos.production()
        || !fos.devAuth()
        || !Arrays.asList(env.getActiveProfiles()).contains("local"))
      throw new FosException(409, "SIMULATOR_UNAVAILABLE");
  }

  public void active() {
    available();
    if (!modules.enabled("simulator")) throw new FosException(409, "SIMULATOR_DISABLED");
  }

  public Map<String, Object> settings() {
    available();
    return db.queryForMap(
        "SELECT mode,fms_url,idempotency_confirmed,revision,updated_by FROM simulator_console WHERE"
            + " id=1");
  }

  public void configure(String mode, String url, boolean idempotency, long revision, String actor) {
    available();
    if (!Set.of("REAL", "SIMULATED").contains(mode)) throw new FosException(400, "INVALID_MODE");
    String destination = url == null ? "" : url.trim();
    if (mode.equals("REAL") && env.matchesProfiles("tos-demo"))
      throw new FosException(409, "DEMO_REQUIRES_MOCK_FMS");
    if (mode.equals("REAL") || !destination.isEmpty()) validateUrl(destination);
    tx.executeWithoutResult(
        s -> {
          if (db.update(
                  "UPDATE simulator_console SET"
                      + " mode=?,fms_url=?,idempotency_confirmed=?,revision=revision+1,updated_by=?,updated_at=clock_timestamp()"
                      + " WHERE id=1 AND revision=?",
                  mode,
                  destination,
                  idempotency,
                  actor,
                  revision)
              != 1) throw new FosException(409, "SETTINGS_CHANGED_REFRESH");
          inbox.audit(actor, "SIMULATOR_CONFIG", null, mode + ": " + destination, "OK");
        });
  }

  public String validateUrl(String value) {
    try {
      URI u = URI.create(value);
      Set<String> hosts = new HashSet<>();
      for (String host :
          env.getProperty("fos.simulator.real-fms-allowed-hosts", "localhost,127.0.0.1").split(","))
        hosts.add(host.trim().toLowerCase(Locale.ROOT));
      if (value.length() > 1000
          || u.getHost() == null
          || !Set.of("http", "https").contains(u.getScheme())
          || u.getUserInfo() != null
          || u.getQuery() != null
          || u.getFragment() != null
          || u.getPort() > 65535
          || u.getPort() == 0
          || !hosts.contains(u.getHost().toLowerCase(Locale.ROOT)))
        throw new IllegalArgumentException();
      return u.toString();
    } catch (IllegalArgumentException e) {
      throw new FosException(400, "INVALID_FMS_URL_OR_HOST_NOT_ALLOWED");
    }
  }

  public Map<String, Object> snapshot() {
    var config = settings();
    return Map.of(
        "settings",
        config,
        "enabled",
        modules.enabled("simulator"),
        "locationKeys",
        locations.keys(),
        "vehicles",
        db.queryForList(
            "SELECT s.origin,s.vehicle_id,s.action,s.user_id,s.user_name,s.event_time,s.received_at,"
                + " p.current_pos,p.event_time AS observed,p.manual_by,"
                + " p.event_time < clock_timestamp()-?*interval '1 second' AS last_known, CASE WHEN"
                + " action='IN' AND s.event_time>clock_timestamp()-((SELECT session_ttl_seconds FROM"
                + " operational_policy WHERE id=1)*interval '1 second') THEN true ELSE false END AS"
                + " eligible, CASE WHEN action='OUT' THEN 'Logged out' WHEN"
                + " s.event_time<=clock_timestamp()-((SELECT session_ttl_seconds FROM"
                + " operational_policy WHERE id=1)*interval '1 second') THEN 'Session expired' ELSE"
                + " 'Logged in' END AS session_status FROM vehicle_session s LEFT JOIN tos_vehicle_position p USING(origin,vehicle_id) ORDER BY received_at"
                + " DESC LIMIT 500",
            env.getProperty("fos.tos.fresh-seconds", Integer.class, 30)),
        "events",
        db.queryForList(
            "SELECT origin,vehicle_id,action,user_id,user_name,event_time,received_at,receipt_id"
                + " FROM vehicle_session_event ORDER BY received_at DESC,receipt_id DESC LIMIT"
                + " 100"),
        "dispatches",
        db.queryForList(
            "SELECT"
                + " s.receipt_id,s.mode,s.destination,i.msg_id,i.vehicle_id,d.state,d.last_outcome,s.created_at"
                + " FROM simulator_dispatch s JOIN message_inbox i USING(receipt_id) JOIN delivery"
                + " d USING(receipt_id) ORDER BY s.created_at DESC LIMIT 50"));
  }

  public String template(String vehicle) {
    available();
    try {
      String id = "SIM-JOB-" + UUID.randomUUID();
      return SimulationPayloads.create(mapper, "vehicle-job", id, vehicle, id).toPrettyString();
    } catch (java.io.IOException e) {
      throw new IllegalStateException(e);
    }
  }

  private record Position(String key, ObjectNode value) {}

  private Position realPosition(String vehicle) {
    var rows = db.queryForList(
        """
        SELECT current_pos FROM tos_vehicle_position WHERE origin='REAL' AND vehicle_id=?
          AND current_pos IS NOT NULL AND event_time<=clock_timestamp()
        """, String.class, vehicle);
    if (rows.isEmpty()) throw new FosException(409, "REAL_POSITION_REQUIRED");
    String key = rows.getFirst();
    String mapped = locations.resolve(key);
    if (mapped == null) throw new FosException(409, "UNMAPPED_REAL_POSITION");
    try {
      if (mapper.readTree(mapped) instanceof ObjectNode value) return new Position(key, value);
    } catch (java.io.IOException ignored) {
      // Invalid mapping configuration.
    }
    throw new FosException(409, "INVALID_POSITION_CONFIGURATION");
  }

  // Apply the same mapping to preview and send. Dispatch rechecks it before queueing.
  public String prepareDraft(String payload, String mode) {
    if (!"REAL".equals(mode)) return payload;
    if (payload.getBytes(StandardCharsets.UTF_8).length > fos.maxBytes())
      throw new FosException(413, "PAYLOAD_TOO_LARGE");
    try {
      JsonNode job = mapper.reader()
          .with(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
          .with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .readTree(payload);
      if (job == null || !"DISPATCH".equals(job.path("jobState").asText())
          || !job.path("vehicleId").isTextual() || !job.path("jobDetails").isArray())
        return payload;
      var position = realPosition(job.get("vehicleId").textValue());
      for (var detail : job.get("jobDetails"))
        if (detail instanceof ObjectNode obj) obj.set("fromPosition", position.value());
      return job.toString();
    } catch (java.io.IOException ex) {
      throw new FosException(400, "INVALID_CONTRACT");
    }
  }

  public Object validate(String payload) {
    available();
    var v = validator.validateAssignment(payload.getBytes(StandardCharsets.UTF_8));
    return Map.of("valid", true, "vehicleId", v.vehicleId(), "msgId", v.msgId());
  }

  public InboxRepository.Receipt dispatch(
      String payload, String expectedMode, long revision, String actor) {
    active();
    var v = validator.validateAssignment(payload.getBytes(StandardCharsets.UTF_8));
    return tx.execute(
        s -> {
          var config = db.queryForMap("SELECT * FROM simulator_console WHERE id=1 FOR SHARE");
          String mode = (String) config.get("mode");
          if (mode.equals("REAL") && env.matchesProfiles("tos-demo"))
            throw new FosException(409, "DEMO_REQUIRES_MOCK_FMS");
          if (!mode.equals(expectedMode)
              || ((Number) config.get("revision")).longValue() != revision)
            throw new FosException(409, "SETTINGS_CHANGED_REFRESH");
          if (mode.equals("SIMULATED")
              && (!v.vehicleId().startsWith("SIM-") || !v.msgId().startsWith("SIM-")))
            throw new FosException(400, "SIMULATED_IDS_REQUIRED");
          String url =
              mode.equals("REAL")
                  ? validateUrl((String) config.get("fms_url"))
                  : "http://127.0.0.1:" + simulator.port() + "/vehicle-job";
          db.queryForObject(
              "SELECT pg_advisory_xact_lock(hashtextextended(?,0)) IS NULL",
              Boolean.class,
              "session:" + mode + ":" + v.vehicleId());
          Boolean loggedIn =
              db.queryForObject(
                  "SELECT EXISTS(SELECT 1 FROM vehicle_session WHERE origin=? AND vehicle_id=? AND"
                      + " action='IN' AND event_time>clock_timestamp()-((SELECT session_ttl_seconds"
                      + " FROM operational_policy WHERE id=1)*interval '1 second'))",
                  Boolean.class,
                  mode,
                  v.vehicleId());
          if (!Boolean.TRUE.equals(loggedIn)) throw new FosException(409, "VEHICLE_NOT_LOGGED_IN");
          String positionKey = null;
          int fresh = env.getProperty("fos.tos.fresh-seconds", Integer.class, 30);
          if (mode.equals("REAL") && v.json().path("jobState").asText().equals("DISPATCH")) {

            var position = realPosition(v.vehicleId());
            positionKey = position.key();
            for (var detail : v.json().get("jobDetails"))
              if (!position.value().equals(detail.get("fromPosition")))
                throw new FosException(409, "Position changed. Preview the job again.");
          }
          // Refuse reusing an identity for another destination, including ordinary API jobs.
          var prior =
              db.queryForList(
                  "SELECT i.receipt_id,s.mode,s.destination FROM message_inbox i LEFT JOIN"
                      + " simulator_dispatch s USING(receipt_id) WHERE i.source='TOS' AND"
                      + " i.message_type='VEHICLE_JOB' AND i.msg_id=?",
                  v.msgId());
          if (!prior.isEmpty()
              && (!mode.equals(prior.getFirst().get("mode"))
                  || !url.equals(prior.getFirst().get("destination"))))
            throw new FosException(409, "MESSAGE_ALREADY_ROUTED_USE_NEW_ID");
          var receipt =
              inbox.accept(MessageType.VEHICLE_JOB, v, "{\"transport\":\"SIMULATOR_UI\"}");
          db.update(
              "INSERT INTO"
                  + " simulator_dispatch(receipt_id,mode,destination,idempotency_confirmed,actor)"
                  + " VALUES(?,?,?,?,?) ON CONFLICT DO NOTHING",
              receipt.receiptId(),
              mode,
              url,
              mode.equals("SIMULATED") || Boolean.TRUE.equals(config.get("idempotency_confirmed")),
              actor);
          if (positionKey != null)
            db.update(
                "INSERT INTO tos_dispatch_position VALUES(?,?,?) ON CONFLICT DO NOTHING",
                receipt.receiptId(),
                positionKey,
                fresh);
          inbox.audit(
              actor, "SIMULATOR_DISPATCH", receipt.receiptId(), mode + ": " + url, "ACCEPTED");
          return receipt;
        });
  }

  public String mockResponse(String msgId) {
    var rows =
        db.queryForList(
            """
            SELECT s.mock_response FROM simulator_dispatch s JOIN message_inbox i USING(receipt_id)
            WHERE s.mode='SIMULATED' AND i.msg_id=? AND i.message_type='VEHICLE_JOB'
            """,
            String.class,
            msgId);
    return rows.isEmpty() ? "DEFAULT" : rows.getFirst();
  }

  public void status(String vehicle, String currentPos, String actor) {
    active();
    if (!vehicle.startsWith("SIM-") || currentPos.isBlank())
      throw new FosException(400, "INVALID_SIMULATED_STATUS");
    tx.executeWithoutResult(
        s -> {
          if (!"SIMULATED"
              .equals(
                  db.queryForObject(
                      "SELECT mode FROM simulator_console WHERE id=1 FOR SHARE", String.class)))
            throw new FosException(409, "REAL_MODE_REQUIRES_REAL_FMS_EVENTS");
          try {
            var body =
                SimulationPayloads.create(
                    mapper, "vehicle-status", "SIM-STATUS-" + UUID.randomUUID(), vehicle, "");
            body.put("currentPos", currentPos);
            InboxRepository.recordPosition(
                db,
                "SIMULATED",
                validator.validate(MessageType.VEHICLE_STATUS, mapper.writeValueAsBytes(body)));
            inbox.audit(actor, "SIMULATOR_STATUS", null, vehicle, "ACCEPTED");
          } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
          }
        });
  }

  public void session(String vehicle, String action, String actor) {
    active();
    if (!vehicle.startsWith("SIM-") || !Set.of("IN", "OUT").contains(action))
      throw new FosException(400, "INVALID_SIMULATED_SESSION");
    tx.executeWithoutResult(
        s -> {
          var config = db.queryForMap("SELECT mode FROM simulator_console WHERE id=1 FOR SHARE");
          if (!"SIMULATED".equals(config.get("mode")))
            throw new FosException(409, "REAL_MODE_REQUIRES_REAL_FMS_EVENTS");
          try {
            var body =
                SimulationPayloads.create(
                    mapper,
                    "vehicle-login-logout",
                    "SIM-SESSION-" + UUID.randomUUID(),
                    vehicle,
                    "");
            body.put("action", action);
            var receipt =
                inbox.acceptSimulatedSession(
                    validator.validate(MessageType.LOGIN_LOGOUT, mapper.writeValueAsBytes(body)));
            inbox.audit(
                actor,
                "SIMULATOR_SESSION",
                receipt.receiptId(),
                vehicle + ": " + action,
                "ACCEPTED");
          } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
          }
        });
  }

  @org.springframework.context.event.EventListener
  public void applySettings(ConfigUpdate change) {
    if (change.group().equals("Delivery")) fos = change.fos();
    if (change.group().equals("Simulator")) simulator = change.simulator();
  }
}
