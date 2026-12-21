package com.dpw.fos.tos;

import com.fasterxml.jackson.databind.node.*;
import java.time.*;
import java.time.format.*;
import java.util.*;
import java.util.regex.Pattern;
import static com.dpw.fos.tos.SourceRow.Hold;

/** Single LOAD pickup from the Jebel Ali UnitVO listing, with no explicit assignment column. */
final class RecapPickup {
  private static final DateTimeFormatter LOCAL = DateTimeFormatter
      .ofPattern("uu-MM-dd HH:mm:ss", Locale.ROOT).withResolverStyle(ResolverStyle.STRICT);
  private static final Pattern YARD = Pattern.compile("([0-9]{2}[A-Z])([0-9]{2})[A-Z][.][0-9]");
  static final String REVISION = "job_step_change_tm";
  static final String PRIORITY = "truck_mission_order";
  static final String DESTINATION = "current_container_position";

  static boolean matches(SourceRow row) {
    return "LOAD".equals(row.optional("move_type")) && "2".equals(row.status())
        && "LD-To Pick".equals(row.optional("job_step"))
        && "NT".equals(row.optional("mi_is_pier_twin"))
        && "C".equals(row.optional("on_truck_position"))
        && "Inactive".equals(row.optional("crane_job_status"));
  }

  static String key(SourceRow row) {
    String visit = row.require("operation_visit");
    String container = row.require("container_number");
    if (!visit.matches("[a-zA-Z0-9_-]{1,128}") || !container.matches("[A-Z]{4}[0-9]{7}"))
      throw new Hold("LOAD pickup: check operation_visit and container_number");
    // Neither a new poll, a different truck nor a sequence change creates a new assignment.
    return "LOAD:" + visit + ":" + container;
  }

  static OffsetDateTime revision(SourceRow row) {
    String text = row.require(REVISION);
    if (text.contains("T")) return row.revision(REVISION);
    try {
      return LocalDateTime.parse(text, LOCAL).atZone(ZoneId.of("Asia/Dubai")).toOffsetDateTime();
    } catch (DateTimeException ex) {
      throw new Hold(REVISION + ": expected yy-MM-dd HH:mm:ss in Dubai or an ISO offset timestamp");
    }
  }

  static ObjectNode draft(SourceRow row, ObjectNode origin, TosRules rules, List<String> missing) {
    if (!rules.recapLoadPickup()) missing.add("Approve the single LOAD pickup rule in TOS mapping");
    if (rules.cancellationStatuses() != null && rules.cancellationStatuses().contains("Inactive")
        || rules.completionStatuses() != null && rules.completionStatuses().contains("Inactive"))
      throw new Hold("Inactive is configured as a terminal crane status");
    String seq = row.require(PRIORITY);
    if (!seq.matches("[0-9]+")) throw new Hold(PRIORITY + ": numeric sequence required");
    String crane = row.require("quay_crane");
    String pool = rules.pools() == null ? null : rules.pools().get(crane);
    if (pool == null || pool.isBlank()) missing.add("Map " + crane + " to an approved work pool");
    if (rules.conePlan() == null || rules.conePlan().isBlank()) missing.add("Set the approved cone plan");
    var address = YARD.matcher(row.require(DESTINATION));
    if (!address.matches()) throw new Hold(DESTINATION + ": expected a yard address like 75C86K.3");
    var job = JsonNodeFactory.instance.objectNode()
        .put("vehicleId", row.require("che_carry")).put("jobType", "LOAD")
        .put("jobAction", "LOAD").put("seqNo", seq).put("vesselVisit", row.require("operation_visit"));
    var detail = job.putArray("jobDetails").addObject();
    detail.putObject("container").put("cntrNo", row.require("container_number"))
        .put("cntrIso", row.require("container_type")).put("vehiclePos", "M")
        .put("weight", row.kilograms());
    detail.set("fromPosition", origin);
    detail.putObject("toPosition").put("type", "YARD").putObject("yardPosition")
        .put("blockId", address.group(1)).put("bay", address.group(2))
        .put("laneNo", row.require("tractor_operation_lane"));
    detail.put("twinFlag", "N").put("conePlan", rules.conePlan()).put("pow", pool);
    return job;
  }
}
