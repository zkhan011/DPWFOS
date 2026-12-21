package com.dpw.fos.contract;

import com.dpw.fos.config.ConfigUpdate;

import com.dpw.fos.config.FosProperties;
import com.dpw.fos.domain.*;
import com.fasterxml.jackson.core.*;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.time.*;
import java.util.*;
import org.springframework.stereotype.Component;

@Component
public class ContractValidator {
  private final ObjectMapper mapper =
      new ObjectMapper(
              JsonFactory.builder()
                  .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                  .streamReadConstraints(
                      StreamReadConstraints.builder().maxNestingDepth(30).build())
                  .build())
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
  private volatile FosProperties p;

  public ContractValidator(FosProperties p) {
    this.p = p;
  }

  public record Validated(
      JsonNode json,
      String raw,
      String hash,
      String msgId,
      String vehicleId,
      OffsetDateTime time,
      String timestamp) {
    public String orderingKey() {
      if (!json.has("gantryGPos")) return vehicleId;
      if (json.hasNonNull("craneId")) return "crane:" + json.get("craneId").textValue();
      // Required area provides stable identity even without a selected crane or vehicle.
      var a = json.get("area");
      var pos = a.get("toPosition");
      var key =
          a.get("type").asText().equals("YARD")
              ? List.of(
                  "YARD",
                  pos.get("blockId").asText(),
                  pos.get("bay").asText(),
                  pos.get("laneNo").asText())
              : List.of("QC", pos.get("QCId").asText(), pos.get("laneNo").asText());
      try {
        return "area:"
            + HexFormat.of()
                .formatHex(
                    MessageDigest.getInstance("SHA-256")
                        .digest(new ObjectMapper().writeValueAsBytes(key)));
      } catch (Exception e) {
        throw new IllegalStateException(e);
      }
    }
  }

  public Validated validate(MessageType type, byte[] bytes) {
    if (bytes.length > p.maxBytes()) throw new FosException(413, "PAYLOAD_TOO_LARGE");
    try {
      JsonNode n = mapper.readTree(bytes);
      validUnicode(n);
      String extra =
          switch (type) {
            case VEHICLE_JOB -> "seqNo jobId jobType jobAction jobState jobDetails vesselVisit";
            case LOGIN_LOGOUT -> "action userId userName";
            case YARD_EVENT -> "jobId eventType toPosition";
            case OPERATION_STATUS -> "area craneId TPStatus";
            case VEHICLE_STATUS ->
                "longitude latitude angle currentPos restElectric speed truckMode";
            case CRANE_OPERATION_STATUS ->
                "craneId area gantryGPos trolleyPos hoistPos spreader lane gantryMoveStatus";
          };
      object(n, "msgId eventTimestamp vehicleId " + extra);
      String id = str(n, "msgId"), ts = str(n, "eventTimestamp");
      String vehicle;
      if (type == MessageType.CRANE_OPERATION_STATUS) {
        nullable(n, "vehicleId");
        vehicle = n.hasNonNull("vehicleId") ? str(n, "vehicleId") : null;
      } else vehicle = str(n, "vehicleId");
      OffsetDateTime time;
      try {
        time = OffsetDateTime.parse(ts);
      } catch (java.time.format.DateTimeParseException ex) {
        throw new InvalidJob("eventTimestamp");
      }
      if (time.toInstant().isAfter(Instant.now().plus(p.maxFutureSkew()))) bad();
      switch (type) {
        case LOGIN_LOGOUT -> {
          en(n, "action", "IN OUT");
          str(n, "userId");
          text(n.get("userName"), p.maxOperatorName());
        }
        case VEHICLE_JOB -> job(n);
        case YARD_EVENT -> {
          str(n, "jobId");
          en(n, "eventType", "TZ TP EXIT");
          yard(n.get("toPosition"));
        }
        case VEHICLE_STATUS -> {
          number(n, "longitude", -180, 180, true);
          number(n, "latitude", -90, 90, true);
          number(n, "angle", 0, 360, true);
          nullable(n, "currentPos");
          number(n, "restElectric", 0, 100, false);
          number(n, "speed", 0, Double.MAX_VALUE, false);
          integer(n, "truckMode", false, 0, 1, 2, 3, 4);
        }
        case CRANE_OPERATION_STATUS -> {
          area(n.get("area"));
          nullable(n, "craneId");
          integer(n, "gantryGPos", false);
          integer(n, "trolleyPos", false);
          integer(n, "hoistPos", false);
          integer(n, "gantryMoveStatus", false, 0, 1, 2, 3);
          for (var entry : optionalArray(n, "spreader")) {
            object(entry, "SpreaderSize landedSignal twistLockStatus vehicleId");
            integer(entry, "SpreaderSize", true, 0, 20, 40, 45, 220);
            integer(entry, "landedSignal", true, 0, 1);
            integer(entry, "twistLockStatus", true, 0, 1, 2);
            nullable(entry, "vehicleId");
          }
          Set<String> lanes = new HashSet<>();
          for (var entry : optionalArray(n, "lane")) {
            object(entry, "laneId cpsStatus CmdType offset");
            if (!lanes.add(str(entry, "laneId"))) bad();
            integer(entry, "cpsStatus", false, 0, 1);
            integer(entry, "CmdType", false, 0, 1, 2, 3);
            integer(entry, "offset", false);
          }
        }
        case OPERATION_STATUS -> {
          JsonNode area = n.get("area");
          object(area, "type toPosition");
          en(area, "type", "YARD QC");
          if (area.get("type").asText().equals("YARD")) yard(area.get("toPosition"));
          else crane(area.get("toPosition"), false);
          nullable(n, "craneId");
          JsonNode v = n.get("TPStatus");
          if (v == null
              || !v.isIntegralNumber()
              || !v.canConvertToInt()
              || v.intValue() < 1
              || v.intValue() > 6) bad();
        }
      }
      String canonical = mapper.writeValueAsString(sorted(n));
      return new Validated(
          n,
          new String(bytes, StandardCharsets.UTF_8),
          HexFormat.of()
              .formatHex(
                  MessageDigest.getInstance("SHA-256")
                      .digest(canonical.getBytes(StandardCharsets.UTF_8))),
          id,
          vehicle,
          time,
          ts);
    } catch (FosException e) {
      throw e;
    } catch (Exception e) {
      throw new FosException(400, "INVALID_CONTRACT");
    }
  }

  // Public ingress retains the existing error code. The console can surface the offending field.
  public static class InvalidJob extends FosException {
    public final String field;

    InvalidJob(String field) {
      super(400, "INVALID_CONTRACT");
      this.field = field;
    }
  }

  private void job(JsonNode n) {
    if (!n.path("seqNo").isTextual() || !n.path("seqNo").asText().matches("[0-9]+"))
      throw new InvalidJob("seqNo");
    str(n, "seqNo");
    str(n, "jobId");
    en(n, "jobType", "LOAD DSCH YARD");
    en(n, "jobAction", "LOAD UNLOAD");
    en(n, "jobState", "DISPATCH CANCEL FINISH UPDATE");
    nullable(n, "vesselVisit");
    JsonNode details = n.path("jobDetails");
    if (!details.isArray() || details.isEmpty()) throw new InvalidJob("jobDetails");
    for (int index = 0; index < details.size(); index++) {
      String path = "jobDetails[" + index + "]";
      JsonNode d = details.get(index);
      String branch = "";
      try {
        object(d, "container fromPosition toPosition conePlan pow twinFlag");
        branch = ".container";
        JsonNode c = d.get("container");
        object(c, "cntrNo cntrIso vehiclePos weight");
        str(c, "cntrNo");
        str(c, "cntrIso");
        en(c, "vehiclePos", "F A M 0");
        JsonNode w = c.get("weight");
        if (w != null
            && !w.isNull()
            && (!w.isIntegralNumber() || !w.canConvertToInt() || w.intValue() < 0))
          throw new InvalidJob("weight");
        branch = ".fromPosition";
        validatePosition(d.get("fromPosition"));
        branch = ".toPosition";
        validatePosition(d.get("toPosition"));
        branch = "";
        str(d, "conePlan");
        str(d, "pow");
        en(d, "twinFlag", "T Y N");
      } catch (InvalidJob ex) {
        throw new InvalidJob(path + branch + "." + ex.field);
      } catch (FosException ex) {
        throw new InvalidJob(path + branch);
      }
    }
  }

  public Validated validateAssignment(byte[] bytes) {
    try {
      var result = validate(MessageType.VEHICLE_JOB, bytes);
      var details = result.json().get("jobDetails");
      String flag = details.get(0).get("twinFlag").asText();
      Set<String> containers = new HashSet<>();
      if (details.size() != ("N".equals(flag) ? 1 : 2))
        throw new InvalidJob("jobDetails.length / twinFlag");
      for (var detail : details) {
        if (!flag.equals(detail.get("twinFlag").asText()))
          throw new InvalidJob("jobDetails[].twinFlag");
        if (!containers.add(detail.at("/container/cntrNo").asText()))
          throw new InvalidJob("jobDetails[].container.cntrNo");
      }
      return result;
    } catch (InvalidJob ex) {
      throw new FosException(400, ex.field + ": invalid or missing value");
    }
  }

  private void area(JsonNode n) {
    object(n, "type toPosition");
    en(n, "type", "YARD QC");
    if (n.get("type").asText().equals("YARD")) yard(n.get("toPosition"));
    else crane(n.get("toPosition"), false);
  }

  private Iterable<JsonNode> optionalArray(JsonNode n, String key) {
    var v = n.get(key);
    if (v == null || v.isNull()) return List.of();
    if (!v.isArray()) bad();
    return v;
  }

  private void integer(JsonNode n, String key, boolean nullable, int... allowed) {
    var v = n.get(key);
    if (nullable && (v == null || v.isNull())) return;
    if (v == null || !v.isIntegralNumber() || !v.canConvertToInt()) bad();
    if (allowed.length > 0 && Arrays.stream(allowed).noneMatch(x -> x == v.intValue())) bad();
  }

  private void number(JsonNode n, String key, double min, double max, boolean nullable) {
    var v = n.get(key);
    if (nullable && (v == null || v.isNull())) return;
    if (v == null
        || !v.isNumber()
        || !Double.isFinite(v.doubleValue())
        || v.doubleValue() < min
        || v.doubleValue() > max) bad();
  }

  private void validUnicode(JsonNode node) {
    if (node == null) return;
    if (node.isTextual()) checkUnicode(node.textValue());
    else if (node.isObject()) {
      node.fieldNames().forEachRemaining(this::checkUnicode);
      node.forEach(this::validUnicode);
    } else if (node.isArray()) node.forEach(this::validUnicode);
  }

  private void checkUnicode(String text) {
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      if (c == 0 || Character.isLowSurrogate(c)) bad();
      if (Character.isHighSurrogate(c)) {
        if (i + 1 >= text.length() || !Character.isLowSurrogate(text.charAt(++i))) bad();
      }
    }
  }

  private JsonNode sorted(JsonNode n) {
    if (n.isObject()) {
      ObjectNode o = mapper.createObjectNode();
      List<String> keys = new ArrayList<>();
      n.fieldNames().forEachRemaining(keys::add);
      Collections.sort(keys);
      for (String k : keys) o.set(k, sorted(n.get(k)));
      return o;
    }
    if (n.isArray()) {
      ArrayNode a = mapper.createArrayNode();
      n.forEach(v -> a.add(sorted(v)));
      return a;
    }
    return n;
  }

  public void validatePosition(JsonNode n) {
    object(n, "type yardPosition cranePosition");
    en(n, "type", "YARD QC");
    boolean y = n.get("type").asText().equals("YARD");
    JsonNode inactive = n.get(y ? "cranePosition" : "yardPosition");
    if (inactive != null && !inactive.isNull()) bad();
    if (y) yard(n.get("yardPosition"));
    else crane(n.get("cranePosition"), true);
  }

  private void yard(JsonNode n) {
    object(n, "blockId bay laneNo");
    str(n, "blockId");
    str(n, "bay");
    str(n, "laneNo");
  }

  private void crane(JsonNode n, boolean bay) {
    object(n, bay ? "QCId laneNo bay" : "QCId laneNo");
    str(n, "QCId");
    str(n, "laneNo");
    if (bay) nullable(n, "bay");
  }

  private void object(JsonNode n, String names) {
    if (n == null || !n.isObject()) bad();
    Set<String> s = new HashSet<>(Arrays.asList(names.split(" ")));
    n.fieldNames()
        .forEachRemaining(
            k -> {
              if (!s.contains(k)) bad();
            });
  }

  private String str(JsonNode n, String key) {
    try {
      return text(n.get(key), p.maxIdentifier());
    } catch (FosException ex) {
      throw new InvalidJob(key);
    }
  }

  private String text(JsonNode n, int max) {
    if (n == null || !n.isTextual() || n.textValue().isBlank() || n.textValue().length() > max)
      bad();
    return n.textValue();
  }

  private void nullable(JsonNode n, String key) {
    if (n.hasNonNull(key)) str(n, key);
  }

  private void en(JsonNode n, String key, String vals) {
    if (!Arrays.asList(vals.split(" ")).contains(str(n, key))) throw new InvalidJob(key);
  }

  private void bad() {
    throw new FosException(400, "INVALID_CONTRACT");
  }

  @org.springframework.context.event.EventListener
  public void applySettings(ConfigUpdate change) {
    if (change.group().equals("Delivery")) p = change.fos();
  }
}
