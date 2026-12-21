package com.dpw.fos.tos;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.dpw.fos.TestProperties;
import com.dpw.fos.contract.ContractValidator;
import com.dpw.fos.domain.MessageType;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.*;

class MappingTest {
  static ObjectNode fixture() throws Exception {
    return (ObjectNode)
        RecapClient.JSON
            .readTree(Path.of("contracts/examples/tos-recap.json").toFile())
            .at("/recapObjs/recapObj/0");
  }

  static TosRules rules() {
    var r = mock(TosRules.class);
    when(r.enabled()).thenReturn(true);
    when(r.dispatchEnabled()).thenReturn(true);
    when(r.freshSeconds()).thenReturn(60);
    when(r.assignmentField()).thenReturn("assignment_id");
    when(r.revisionField()).thenReturn("source_revision");
    when(r.priorityField()).thenReturn("priority");
    when(r.version()).thenReturn("test");
    when(r.leaseSeconds()).thenReturn(30);
    when(r.maxBackoffSeconds()).thenReturn(300);
    when(r.twinFlags()).thenReturn(Map.of("single", "N", "bound", "T", "pair", "Y"));
    when(r.vehiclePositions()).thenReturn(Map.of("C", "M", "front", "F", "rear", "A"));
    when(r.pools()).thenReturn(Map.of("QC01", "POOL01"));
    when(r.locations())
        .thenReturn(
            Map.of(
                "QC01",
                """
                {"type":"QC","cranePosition":{"QCId":"QC01","laneNo":"01"}}
                """));
    when(r.destinations())
        .thenReturn(
            Map.of(
                "DSCH-7",
                "planned_yard_position",
                "LOAD-2",
                "quay_crane",
                "YARD-2",
                "planned_yard_position",
                "DSCH-8",
                "planned_yard_position"));
    when(r.recognisedStages()).thenReturn(Set.of("DSCH-8"));
    when(r.cancellationStatuses()).thenReturn(Set.of("candidate"));
    when(r.completionStatuses()).thenReturn(Set.of("complete"));
    when(r.operationalUpdates()).thenReturn(Set.of("seqNo"));
    when(r.yardGrammar()).thenReturn("(?<block>[0-9]{2}[A-Z])(?<bay>[0-9]{2})[A-Z][.][0-9]");
    when(r.conePlan()).thenReturn("TEST");
    return r;
  }

  private final TosRules rules = rules();
  private final JobMapper mapper = new JobMapper(RecapClient.JSON, rules,
      new LocationMappings(mock(org.springframework.jdbc.core.JdbcTemplate.class), rules,
          new ContractValidator(TestProperties.create())));

  private JobMapper.Mapping map(ObjectNode row) {
    return mapper.map(List.of(new SourceRow(row)), mapper.current("QC01"));
  }

  @ParameterizedTest
  @CsvSource({
    "LOAD,2,true",
    "YARD,2,true",
    "DSCH,7,true",
    "LOAD,7,false",
    "YARD,7,false",
    "DSCH,2,false"
  })
  void predicate(String type, String status, boolean expected) throws Exception {
    assertEquals(expected, JobMapper.eligible(type, status));
    var row = fixture().put("move_type", type).put("mi_status_code", status);
    if (expected) {
      var job = map(row).business();
      assertEquals("LOAD", job.get("jobAction").textValue());
      assertEquals(
          type.equals("LOAD") ? "QC" : "YARD", job.at("/jobDetails/0/toPosition/type").textValue());
    } else assertThrows(SourceRow.Hold.class, () -> map(row));
  }

  @Test
  void stageAndAlias() throws Exception {
    var row = fixture().put("mis_status_code", "8");
    assertThrows(SourceRow.Hold.class, () -> map(row));
    row.remove("mi_status_code");
    assertEquals("INPROGRESS", map(row).lifecycle());
    assertEquals("UNLOAD", map(row).business().path("jobAction").textValue());
    row.put("mi_status_code", "8");
    assertEquals("8", new SourceRow(row).status());
  }

  @ParameterizedTest
  @ValueSource(strings = {"-1", "0.0001", "2147483.648", "NaN"})
  void invalidWeight(String value) throws Exception {
    assertThrows(
        SourceRow.Hold.class,
        () -> new SourceRow(fixture().put("gross_weight_in_mt", value)).kilograms());
  }

  @Test
  void exactMapping() throws Exception {
    var row = fixture();
    var job = map(row).business();
    assertEquals(29000, job.at("/jobDetails/0/container/weight").intValue());
    assertEquals("M", job.at("/jobDetails/0/container/vehiclePos").textValue());
    assertEquals("01", job.at("/jobDetails/0/toPosition/yardPosition/laneNo").textValue());
    assertEquals("75C", job.at("/jobDetails/0/toPosition/yardPosition/blockId").textValue());
    row.remove("gross_weight_in_mt");
    assertNull(new SourceRow(row).kilograms());
    row.put("planned_yard_position", "bad");
    assertThrows(SourceRow.Hold.class, () -> map(row));
  }

  @ParameterizedTest
  @ValueSource(strings = {"bound", "pair"})
  void atomicPairs(String flag) throws Exception {
    var row = fixture().put("mi_is_pier_twin", flag).put("on_truck_position", "front");
    assertThrows(SourceRow.Hold.class, () -> map(row));
    var second = row.deepCopy().put("container_number", "B").put("on_truck_position", "rear");
    var job =
        mapper
            .map(List.of(new SourceRow(row), new SourceRow(second)), mapper.current("QC01"))
            .business();
    assertEquals(2, job.path("jobDetails").size());
    job.put("jobId", "J1")
        .put("msgId", "M1")
        .put("jobState", "DISPATCH")
        .put("eventTimestamp", "2025-01-01T00:00:00Z");
    new ContractValidator(TestProperties.create())
        .validate(MessageType.VEHICLE_JOB, RecapClient.JSON.writeValueAsBytes(job));
  }

  @Test
  void cancellationNeedsEvidenceAndApproval() throws Exception {
    var row = fixture().put("crane_job_status", "candidate");
    assertThrows(SourceRow.Hold.class, () -> map(row));
    when(rules.cancellationApproved()).thenReturn(true);
    assertEquals("CANCEL", map(row).lifecycle());
    assertEquals("FINISH", map(row.put("crane_job_status", "complete")).lifecycle());
    assertThrows(SourceRow.Hold.class, () -> map(row.put("crane_job_status", "unknown")));
    when(rules.activeCraneStatuses()).thenReturn(Set.of("active"));
    assertEquals("DISPATCH", map(row.put("crane_job_status", "active")).lifecycle());
  }

  @Test
  void unresolvedMappings() throws Exception {
    when(rules.pools()).thenReturn(Map.of());
    assertTrue(
        assertThrows(SourceRow.Hold.class, () -> map(fixture())).getMessage().contains("pow"));
    when(rules.conePlan()).thenReturn(null);
    assertTrue(
        assertThrows(SourceRow.Hold.class, () -> map(fixture())).getMessage().contains("conePlan"));
    assertThrows(SourceRow.Hold.class, () -> mapper.current("unknown"));
  }
}
