package com.dpw.fos.tos;

import com.dpw.fos.config.ConfigUpdate;

import static com.dpw.fos.tos.SourceRow.Hold;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

@Component
class JobMapper {
  private final ObjectMapper json;
  private volatile TosRules r;

  private final LocationMappings locations;

  JobMapper(ObjectMapper json, TosRules rules, LocationMappings locations) {
    this.locations = locations;
    this.json = json;
    this.r = rules;
  }

  static boolean eligible(String type, String status) {
    return ("2".equals(status) && Set.of("LOAD", "YARD").contains(type))
        || ("7".equals(status) && "DSCH".equals(type));
  }

  static String mapped(Map<String, String> map, String key, String path) {
    String value = map == null || key == null ? null : map.get(key);
    if (value == null || value.isBlank()) throw new Hold(path + ": approved mapping required");
    return value;
  }

  ObjectNode current(String currentPos) {
    String position = locations.resolve(currentPos);
    if (position == null || position.isBlank())
      throw new Hold("VehicleStatus.currentPos: approved mapping required for " + currentPos);
    try {
      var node = json.readTree(position);
      if (node instanceof ObjectNode obj) return obj;
    } catch (java.io.IOException ignored) {
    }
    throw new Hold("VehicleStatus.currentPos: invalid configured position JSON");
  }

  private ObjectNode destination(SourceRow row, String stage) {
    String lane = row.require("tractor_operation_lane");
    String field = mapped(r.destinations(), stage, "toPosition." + stage);
    var position = json.createObjectNode();
    if (field.equals("quay_crane")) {
      position
          .put("type", "QC")
          .putObject("cranePosition")
          .put("QCId", row.require(field))
          .put("laneNo", lane);
    } else {
      if (!Set.of(
              "planned_yard_position",
              "current_container_position",
              "mi_facility_in_name",
              "mi_facility_out_name")
          .contains(field)) throw new Hold("toPosition: unsupported source field");
      if (r.yardGrammar() == null) throw new Hold("yardGrammar: approved address grammar required");
      try {
        var match = Pattern.compile(r.yardGrammar()).matcher(row.require(field));
        if (!match.matches()) throw new Hold(field + ": unrecognised yard address");
        position
            .put("type", "YARD")
            .putObject("yardPosition")
            .put("blockId", match.group("block"))
            .put("bay", match.group("bay"))
            .put("laneNo", lane);
      } catch (IllegalArgumentException e) {
        throw new Hold("yardGrammar: block and bay captures required");
      }
    }
    return position;
  }

  record Mapping(ObjectNode business, String lifecycle) {}

  Mapping map(List<SourceRow> rows, ObjectNode from) {
    ObjectNode business = null;
    Set<String> containers = new HashSet<>();
    String twin = null, lifecycle = null;
    for (var row : rows) {
      String type = row.require("move_type"), status = row.status();
      if (!Set.of("LOAD", "DSCH", "YARD").contains(type))
        throw new Hold("move_type: unsupported " + type);
      String stage = type + "-" + status;
      boolean dispatch = eligible(type, status);
      if (!dispatch && (r.recognisedStages() == null || !r.recognisedStages().contains(stage)))
        throw new Hold("mi_status_code: unconfirmed stage " + stage);
      String crane = row.optional("crane_job_status");
      String stepName = row.optional("job_step");
      if (stepName != null && !stepName.isBlank()) {
        String step = stage + "-" + stepName;
        if (r.recognisedStages() == null || !r.recognisedStages().contains(step))
          throw new Hold("job_step: unconfirmed business stage");
      }
      String state = dispatch ? "DISPATCH" : "INPROGRESS";
      if (crane != null
          && r.cancellationStatuses() != null
          && r.cancellationStatuses().contains(crane)) {
        if (!r.cancellationApproved())
          throw new Hold("crane_job_status: candidate cancellation requires review");
        state = "CANCEL";
      } else if (crane != null
          && r.completionStatuses() != null
          && r.completionStatuses().contains(crane)) state = "FINISH";
      else if (crane != null
          && !crane.isBlank()
          && (r.activeCraneStatuses() == null || !r.activeCraneStatuses().contains(crane)))
        throw new Hold("crane_job_status: unconfirmed value");
      var header = json.createObjectNode();
      header
          .put("vehicleId", row.require("che_carry"))
          .put("jobType", type)
          .put("seqNo", row.require(r.priorityField()))
          .put("jobAction", dispatch ? "LOAD" : "UNLOAD")
          .put("vesselVisit", row.optional("operation_visit"));
      if (!header.path("seqNo").asText().matches("[0-9]+"))
        throw new Hold("seqNo: numeric string required");
      if (business == null) {
        business = header.deepCopy();
        business.putArray("jobDetails");
        lifecycle = state;
      } else if (!business.deepCopy().without("jobDetails").equals(header)
          || !state.equals(lifecycle))
        throw new Hold("jobDetails: inconsistent group header or stage");
      var detail = business.withArray("jobDetails").addObject();
      var container = detail.putObject("container");
      String number = row.require("container_number");
      if (!containers.add(number)) throw new Hold("container_number: conflicting duplicate");
      container
          .put("cntrNo", number)
          .put("cntrIso", row.require("container_type"))
          .put(
              "vehiclePos",
              mapped(
                  r.vehiclePositions(),
                  Objects.toString(row.optional("on_truck_position"), "missing"),
                  "on_truck_position"))
          .put("weight", row.kilograms());
      detail.set("fromPosition", from);
      detail.set("toPosition", destination(row, stage));
      String flag = mapped(r.twinFlags(), row.require("mi_is_pier_twin"), "mi_is_pier_twin");
      if (!Set.of("T", "Y", "N").contains(flag) || (twin != null && !flag.equals(twin)))
        throw new Hold("mi_is_pier_twin: inconsistent lift group");
      twin = flag;
      if (r.conePlan() == null || r.conePlan().isBlank())
        throw new Hold("conePlan: approved default required");
      detail
          .put("twinFlag", flag)
          .put("conePlan", r.conePlan())
          .put("pow", mapped(r.pools(), row.optional("quay_crane"), "pow"));
    }
    if (rows.size() != ("N".equals(twin) ? 1 : 2))
      throw new Hold("jobDetails: incomplete or conflicting lift group");
    return new Mapping(business, lifecycle);
  }

  @org.springframework.context.event.EventListener
  public void applySettings(ConfigUpdate change) {
    if (change.isTos()) r = change.tos();
  }
}
