package com.dpw.fos.tos;

import com.dpw.fos.config.ConfigUpdate;

import com.dpw.fos.admin.EndpointSettings;
import com.dpw.fos.domain.FosException;
import com.dpw.fos.persistence.InboxRepository;
import com.dpw.fos.simulator.SimulatorConsole;
import com.fasterxml.jackson.databind.*;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;

@Controller
@RequestMapping("/admin/tos")
@ConditionalOnProperty(name = "fos.admin.enabled", havingValue = "true")
@PreAuthorize("hasRole('ADMIN')")
public class TosAdmin {
  private final JdbcTemplate db;
  private final PollConnection connection;
  private volatile TosRules r;
  private final JobMapper jobMapper;
  private final LocationMappings mappings;
  private final TosPoller poller;
  private final JobIngestion jobs;
  private final SimulatorConsole simulator;
  private final InboxRepository inbox;
  private final ObjectMapper json;
  private final EndpointSettings endpoints;

  TosAdmin(
      JdbcTemplate db,
      TosRules rules,
      JobMapper jobMapper,
      TosPoller poller,
      JobIngestion jobs,
      SimulatorConsole simulator,
      InboxRepository inbox,
      ObjectMapper json,
      EndpointSettings endpoints,
      PollConnection connection,
      LocationMappings mappings) {
    this.mappings = mappings;
    this.connection = connection;
    this.db = db;
    this.r = rules;
    this.jobMapper = jobMapper;
    this.poller = poller;
    this.jobs = jobs;
    this.simulator = simulator;
    this.inbox = inbox;
    this.json = json;
    this.endpoints = endpoints;
  }

  @GetMapping
  public String view(Model model) {
    model.addAttribute("section", "tos");
    var keys = mappings.keys();
    model.addAttribute("locations", keys);
    model.addAttribute("savedMappings", db.queryForList(
        "SELECT position_key,from_position::text AS detail,approved_by FROM tos_location_mapping ORDER BY position_key"));
    model.addAttribute("freshSeconds", r.freshSeconds());
    model.addAttribute(
        "control",
        db.queryForMap("SELECT *,coalesce(lease_until>now(),false) AS running FROM tos_control"));
    model.addAttribute("count", poller.vehicles().stream().filter(RecapClient::validId).count());
    model.addAttribute("enabled", r.enabled());
    model.addAttribute("dispatch", r.dispatchEnabled());
    model.addAttribute("version", r.version());
    var saved = connection.view();
    model.addAttribute("connection", saved);
    try {
      model.addAttribute("defaultUrl", endpoints.validate(r.endpoint()));
    } catch (RuntimeException ignored) {
      model.addAttribute("defaultUrl", "");
    }
    boolean overridden = saved.get("endpoint") != null;
    model.addAttribute(
        "auth",
        overridden
            ? java.util.Arrays.stream(String.valueOf(saved.get("header_names")).split(", "))
                .anyMatch("Authorization"::equalsIgnoreCase)
            : r.bearerToken() != null && !r.bearerToken().isBlank());
    model.addAttribute(
        "sim",
        db.queryForMap(
            """
            SELECT m.enabled,s.mode,s.fms_url FROM simulator_console s CROSS JOIN module_control m
            WHERE m.name='simulator'
            """));
    model.addAttribute(
        "assignments",
        db.queryForList(
            """
SELECT origin,vehicle_id,source_id,job_id,revision,last_state,last_receipt FROM tos_assignment
ORDER BY revision DESC LIMIT 100
"""));
    try {
      var target = endpoints.resolve("vehicle-job");
      model.addAttribute("receiver", target == null ? "Unset" : endpoints.validate(target.url()));
    } catch (FosException ex) {
      model.addAttribute("issue", ex.code);
    }
    try {
      model.addAttribute(
          "source",
          overridden
              ? endpoints.validatePollingDestination(
                  (String) saved.get("endpoint"), (String) saved.get("approved_host"))
              : r.endpoint() == null ? "Unset" : endpoints.validate(r.endpoint()));
    } catch (FosException ex) {
      model.addAttribute("source", "Host or transport disallowed");
    }
    var missing = new ArrayList<String>();
    if (!String.valueOf(model.getAttribute("receiver")).endsWith("/api/v1/vehicle_job"))
      missing.add("FMS vehicle-job URL");
    boolean pickup = r.assignmentField() == null && r.recapLoadPickup();
    model.addAttribute("pickup", pickup);
    if (!pickup && r.assignmentField() == null) missing.add("assignment-field");
    if (!pickup && r.revisionField() == null) missing.add("revision-field");
    if (!pickup && r.priorityField() == null) missing.add("priority-field");
    if (r.conePlan() == null) missing.add("cone-plan");
    if (!pickup && r.twinFlags() == null) missing.add("twin-flags");
    if (!pickup && r.vehiclePositions() == null) missing.add("vehicle-positions");
    if (keys.isEmpty()) missing.add("locations");
    if (!pickup && r.destinations() == null) missing.add("destinations");
    if (r.pools() == null) missing.add("pools");
    if (!pickup && r.yardGrammar() == null) missing.add("yard-grammar");
    if (!r.unpagedConfirmed() && r.pageParameter() == null) missing.add("pagination");
    model.addAttribute("missing", String.join(", ", missing));
    model.addAttribute(
        "holds", db.queryForList("SELECT * FROM tos_review ORDER BY last_seen DESC LIMIT 50"));
    model.addAttribute(
        "commands",
        db.queryForList(
            """
SELECT a.source_id,a.origin,c.*,i.msg_id,i.vehicle_id,d.state,i.received_at FROM tos_command c
JOIN tos_assignment a USING(job_id) JOIN message_inbox i USING(receipt_id)
JOIN delivery d USING(receipt_id) ORDER BY i.received_at DESC LIMIT 50
"""));
    model.addAttribute(
        "positions",
        db.queryForList(
            """
SELECT s.origin,s.vehicle_id,s.action,s.event_time,p.current_pos,p.manual_by,p.event_time AS observed,
p.current_pos IS NOT NULL AND p.event_time BETWEEN now()-?*interval '1 second' AND now() AS fresh,
s.action='IN' AND s.event_time>now()-session_ttl_seconds*interval '1 second' AS eligible
FROM vehicle_session s LEFT JOIN tos_vehicle_position p USING(origin,vehicle_id)
CROSS JOIN operational_policy ORDER BY s.event_time DESC LIMIT 100
""",
            r.freshSeconds()));
    return "tos";
  }

  @PostMapping("/connection")
  public String connection(
      @RequestParam(defaultValue = "") String endpoint,
      @RequestParam String action,
      @RequestParam(defaultValue = "false") boolean approveHost,
      @RequestParam(defaultValue = "") String headers,
      @RequestParam long revision,
      Authentication auth,
      org.springframework.web.servlet.mvc.support.RedirectAttributes flash) {
    try {
      connection.save(endpoint, action, headers, revision, auth.getName(), approveHost);
      flash.addFlashAttribute(
          "notice", "Polling connection saved. The next cycle uses these settings.");
    } catch (FosException ex) {
      flash.addFlashAttribute(
          "notice",
          switch (ex.code) {
            case "TOS_HEADER_KEY_INVALID_OR_MISSING" ->
                "Custom header values require FOS_TOS_HEADER_KEY. Accept and Content-Type set to"
                    + " application/json can be saved without a key.";
            case "ENDPOINT_URL_NOT_ALLOWED" ->
                "Check the hostname and approve the TOS host below. Use HTTPS outside the local"
                    + " profile.";
            case "USE_BASE_URL_OR_RECAP_QUERY" ->
                "Remove custom query parameters. FOS builds the vehicle filters.";
            default -> "Polling settings were not saved: " + ex.code;
          });
    }
    return "redirect:/admin/tos";
  }

  @PostMapping("/settings")
  @Transactional
  public String settings(
      @RequestParam(defaultValue = "false") boolean adapter,
      @RequestParam(defaultValue = "false") boolean scheduled,
      @RequestParam int interval,
      Authentication auth) {
    if (interval < 1 || interval > 86400) throw new FosException(400, "INVALID_INTERVAL");
    db.update(
        "UPDATE tos_control SET"
            + " adapter_enabled=?,scheduler_enabled=?,interval_seconds=?,next_poll=now() WHERE"
            + " id=1",
        adapter,
        scheduled,
        interval);
    inbox.audit(
        auth.getName(),
        "TOS_SETTINGS",
        null,
        "adapter=" + adapter + ", scheduler=" + scheduled + ", interval=" + interval,
        "OK");
    return "redirect:/admin/tos";
  }

  @PostMapping("/poll")
  @ResponseBody
  public Object poll(
      @RequestParam boolean preview,
      @RequestParam(defaultValue = "false") boolean details,
      Authentication auth) {
    inbox.audit(
        auth.getName(), preview ? "TOS_PREVIEW" : "TOS_POLL_NOW", null, "Recap", "REQUESTED");
    return details ? poller.report(true, preview) : poller.cycle(true, preview);
  }

  @GetMapping("/example")
  @ResponseBody
  public JsonNode example() throws java.io.IOException {
    try (var input = new org.springframework.core.io.ClassPathResource("simulator/tos-recap.json").getInputStream()) {
      return RecapClient.JSON.readTree(input);
    }
  }

  @PostMapping("/test")
  @ResponseBody
  public Object test(@RequestParam String payload, @RequestParam String position,
      @RequestParam String rules, Authentication auth) throws java.io.IOException {
    if (payload.length() > 262144) throw new FosException(413, "PAYLOAD_TOO_LARGE");
    if (position.isBlank() || position.length() > 128) throw new FosException(400, "POSITION_REQUIRED");
    if (!Set.of("active", "example").contains(rules)) throw new FosException(400, "INVALID_RULES");
    var rows = RecapClient.envelope(RecapClient.JSON.readTree(payload));
    inbox.audit(auth.getName(), "TOS_TEST", null, rules, "PREVIEW");
    var results = rules.equals("example") ? jobs.sample(rows, position)
        : jobs.testRows(rows, position);
    return Map.of("rowsReceived", rows.size(), "results", results);
  }

  @PostMapping("/position")
  @ResponseBody
  public Object position(
      @RequestParam String vehicle, @RequestParam String currentPos, Authentication auth) {
    simulator.status(vehicle, currentPos, auth.getName());
    return Map.of("accepted", true);
  }

  @PostMapping("/location-mapping")
  @Transactional
  @ResponseBody
  public Object approveMapping(
      @RequestParam String currentPos,
      @RequestParam String type,
      @RequestParam String facility,
      @RequestParam(defaultValue = "") String bay,
      @RequestParam String lane,
      @RequestParam boolean approved,
      Authentication auth) {
    if (!approved) throw new FosException(400, "CONFIRM_LOCATION_MAPPING");
    String actor = auth.getName();
    String position = mappings.approve(currentPos, type, facility, bay, lane, actor);
    inbox.audit(actor, "APPROVE_LOCATION", null, currentPos + " " + position, "ACCEPTED");
    return Map.of("currentPos", currentPos);
  }

  @PostMapping("/manual-position")
  @ResponseBody
  @Transactional
  public Object manualPosition(
      @RequestParam String vehicle, @RequestParam String currentPos, Authentication auth) {
    if (vehicle.isBlank() || vehicle.length() > 128 || currentPos.isBlank() || currentPos.length() > 128)
      throw new FosException(400, "INVALID_POSITION_REQUEST");
    try {
      jobMapper.current(currentPos);
    } catch (SourceRow.Hold ex) {
      throw new FosException(400, "UNMAPPED_REAL_POSITION");
    }
    inbox.confirmPosition(vehicle, currentPos, auth.getName(), r.freshSeconds());
    return Map.of("vehicle", vehicle, "currentPos", currentPos, "freshSeconds", r.freshSeconds());
  }

  @PostMapping("/simulate")
  @ResponseBody
  @Transactional
  public JsonNode simulate(
      @RequestParam String payload,
      @RequestParam String mode,
      @RequestParam long revision,
      @RequestParam boolean preview,
      @RequestParam boolean raw,
      @RequestParam UUID token,
      @RequestParam String response,
      Authentication auth)
      throws java.io.IOException {
    simulator.active();
    String actor = auth.getName();
    var config = db.queryForMap("SELECT * FROM simulator_console WHERE id=1 FOR SHARE");
    if (!mode.equals(config.get("mode"))
        || revision != ((Number) config.get("revision")).longValue())
      throw new FosException(409, "SETTINGS_CHANGED_REFRESH");
    if (!Set.of(
            "SUCCESS",
            "REJECT",
            "202",
            "429",
            "500",
            "TIMEOUT",
            "MALFORMED",
            "MISMATCH",
            "DUPLICATE")
        .contains(response)) throw new FosException(400, "INVALID_MOCK_RESPONSE");
    if (payload.length() > 262144) throw new FosException(413, "PAYLOAD_TOO_LARGE");
    String input = json.writeValueAsString(List.of(payload, mode, revision, raw, response));
    if (!preview) {
      db.queryForObject(
          "SELECT pg_advisory_xact_lock(hashtextextended(?,0)) IS NULL",
          Boolean.class,
          "submission:" + token);
      var prior =
          db.queryForList(
              "SELECT response::text AS"
                  + " result,fingerprint=encode(sha256(convert_to(?,'UTF8')),'hex') AS matches FROM"
                  + " tos_submission WHERE actor=? AND token=?",
              input,
              actor,
              token);
      if (!prior.isEmpty()) {
        if (!Boolean.TRUE.equals(prior.getFirst().get("matches")))
          throw new FosException(409, "SUBMISSION_TOKEN_CONFLICT");
        return json.readTree((String) prior.getFirst().get("result"));
      }
    }
    JsonNode result;
    List<UUID> receipts = new ArrayList<>();
    if (raw) {
      var rows = RecapClient.envelope(RecapClient.JSON.readTree(payload));
      var mapped =
          jobs.process(rows, new JobIngestion.Route("SIM_" + mode, mode, revision, actor), preview);
      mapped.stream()
          .filter(x -> "QUEUED".equals(x.status()))
          .forEach(x -> receipts.add(x.receiptId()));
      result = json.valueToTree(mapped);
    } else {
      payload = simulator.prepareDraft(payload, mode);
      simulator.validate(payload);
      var body = RecapClient.JSON.readTree(payload);
      if (preview) return body;
      var receipt = simulator.dispatch(payload, mode, revision, actor);
      receipts.add(receipt.receiptId());
      result = json.valueToTree(Map.of("receipt", receipt, "payload", body));
    }
    if (!preview) {
      if (mode.equals("SIMULATED"))
        for (UUID id : receipts)
          db.update(
              "UPDATE simulator_dispatch SET mock_response=? WHERE receipt_id=? AND"
                  + " mode='SIMULATED' AND mock_response='DEFAULT'",
              response,
              id);
      db.update(
          "INSERT INTO tos_submission"
              + " VALUES(?,?,encode(sha256(convert_to(?,'UTF8')),'hex'),?::jsonb)",
          actor,
          token,
          input,
          result.toString());
      inbox.audit(actor, "TOS_SIMULATE", null, mode, "ACCEPTED");
    }
    return result;
  }

  @ExceptionHandler(FosException.class)
  public ResponseEntity<?> error(FosException ex) {
    return ResponseEntity.status(ex.status).body(Map.of("error", ex.code));
  }

  @ExceptionHandler(com.fasterxml.jackson.core.JsonProcessingException.class)
  public ResponseEntity<?> invalid() {
    return ResponseEntity.badRequest().body(Map.of("error", "Invalid JSON or duplicate keys"));
  }

  @org.springframework.context.event.EventListener
  public void applySettings(ConfigUpdate change) {
    if (change.isTos()) r = change.tos();
  }
}
