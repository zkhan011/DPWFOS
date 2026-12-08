package com.dpw.fos.contract;

import static org.junit.jupiter.api.Assertions.*;

import com.dpw.fos.TestProperties;
import com.dpw.fos.domain.*;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class StatusContractsTest {
  private final ObjectMapper mapper = new ObjectMapper();
  private final ContractValidator validator = new ContractValidator(TestProperties.create());

  ObjectNode sample(String name) throws Exception {
    var n =
        (ObjectNode)
            mapper.readTree(Files.readString(Path.of("contracts/examples/" + name + ".json")));
    n.put("eventTimestamp", java.time.OffsetDateTime.now().toString());
    return n;
  }

  ContractValidator.Validated validate(MessageType type, JsonNode n) throws Exception {
    return validator.validate(type, mapper.writeValueAsBytes(n));
  }

  @Test
  void acceptsSamplesAndOptionalFields() throws Exception {
    var vehicle = sample("vehicle-status");
    assertEquals("T501", validate(MessageType.VEHICLE_STATUS, vehicle).vehicleId());
    for (String key : new String[] {"longitude", "latitude", "angle", "currentPos"})
      vehicle.putNull(key);
    assertNotNull(validate(MessageType.VEHICLE_STATUS, vehicle));
    var crane = sample("crane-operation-status");
    assertEquals("crane:QC01", validate(MessageType.CRANE_OPERATION_STATUS, crane).orderingKey());
    crane.remove("vehicleId");
    crane.putNull("craneId");
    var v = validate(MessageType.CRANE_OPERATION_STATUS, crane);
    assertNull(v.vehicleId());
    assertTrue(v.orderingKey().startsWith("area:"));
    crane.putNull("spreader");
    crane.putNull("lane");
    assertEquals(
        v.orderingKey(), validate(MessageType.CRANE_OPERATION_STATUS, crane).orderingKey());
    crane.remove("spreader");
    crane.remove("lane");
    assertNotNull(validate(MessageType.CRANE_OPERATION_STATUS, crane));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "battery",
        "speed",
        "mode",
        "longitude",
        "latitude",
        "angle",
        "missing",
        "extra",
        "numericString"
      })
  void rejectsInvalidVehicleStatus(String mutation) throws Exception {
    var n = sample("vehicle-status");
    switch (mutation) {
      case "battery" -> n.put("restElectric", 101);
      case "speed" -> n.put("speed", -1);
      case "mode" -> n.put("truckMode", 5);
      case "longitude" -> n.put("longitude", 181);
      case "latitude" -> n.put("latitude", -91);
      case "angle" -> n.put("angle", 361);
      case "missing" -> n.remove("vehicleId");
      case "extra" -> n.put("unknown", 1);
      case "numericString" -> n.put("speed", "2.3");
    }
    assertThrows(FosException.class, () -> validate(MessageType.VEHICLE_STATUS, n));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "size",
        "command",
        "overflow",
        "fraction",
        "nullEntry",
        "duplicateLane",
        "badArea",
        "missing"
      })
  void rejectsInvalidCraneStatus(String mutation) throws Exception {
    var n = sample("crane-operation-status");
    switch (mutation) {
      case "size" -> ((ObjectNode) n.get("spreader").get(0)).put("SpreaderSize", 30);
      case "command" -> ((ObjectNode) n.get("lane").get(0)).put("CmdType", 4);
      case "overflow" -> n.put("gantryGPos", 2147483648L);
      case "fraction" -> n.put("gantryMoveStatus", 1.5);
      case "nullEntry" -> n.putArray("spreader").addNull();
      case "duplicateLane" ->
          ((com.fasterxml.jackson.databind.node.ArrayNode) n.get("lane"))
              .add(n.get("lane").get(0).deepCopy());
      case "badArea" -> ((ObjectNode) n.get("area")).put("type", "OTHER");
      case "missing" -> ((ObjectNode) n.get("lane").get(0)).remove("offset");
    }
    assertThrows(FosException.class, () -> validate(MessageType.CRANE_OPERATION_STATUS, n));
  }

  @Test
  void preservesSignedOffsetsAndTandemTransitions() throws Exception {
    var crane = sample("crane-operation-status");
    ((ObjectNode) crane.get("lane").get(0)).put("offset", -35);
    assertEquals(
        -35,
        validate(MessageType.CRANE_OPERATION_STATUS, crane)
            .json()
            .get("lane")
            .get(0)
            .get("offset")
            .asInt());
    var op = sample("vehicle-operation-status");
    for (int value : new int[] {1, 2, 3, 4, 5, 6, 1, 2}) {
      op.put("TPStatus", value);
      assertNotNull(validate(MessageType.OPERATION_STATUS, op));
    }
    assertEquals("TOS", MessageType.OPERATION_STATUS.target);
    assertEquals("TOS", MessageType.CRANE_OPERATION_STATUS.source);
    assertEquals("FMS", MessageType.CRANE_OPERATION_STATUS.target);
  }
}
