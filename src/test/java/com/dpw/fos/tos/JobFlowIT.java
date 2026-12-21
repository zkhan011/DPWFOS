package com.dpw.fos.tos;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.dpw.fos.TestProperties;
import com.dpw.fos.admin.EndpointSettings;
import com.dpw.fos.config.FosProperties;
import com.dpw.fos.contract.ContractValidator;
import com.dpw.fos.domain.*;
import com.dpw.fos.persistence.*;
import com.dpw.fos.simulator.SimulationPayloads;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;
import java.util.concurrent.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;

class JobFlowIT {
  static PostgreSQLContainer<?> postgres;
  static JdbcTemplate db;
  static TransactionTemplate tx;
  final TosRules rules = MappingTest.rules();
  final RecapClient client = mock(RecapClient.class);
  final EndpointSettings endpoints = mock(EndpointSettings.class);
  final ObjectMapper json = RecapClient.JSON;
  final ContractValidator validator = new ContractValidator(TestProperties.create());
  InboxRepository inbox;
  final LocationMappings mappings = new LocationMappings(db, rules, validator);
  TosPoller poller;
  ObjectNode row;

  @BeforeAll
  static void database() {
    var url = System.getenv("FOS_TEST_JDBC_URL");
    DriverManagerDataSource ds;
    if (url == null) {
      postgres = new PostgreSQLContainer<>("postgres:16.6-alpine");
      postgres.start();
      ds =
          new DriverManagerDataSource(
              postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    } else
      ds =
          new DriverManagerDataSource(
              url, System.getenv("FOS_TEST_DB_USER"), System.getenv("FOS_TEST_DB_PASSWORD"));
    String schema = "jobs_" + UUID.randomUUID().toString().replace("-", "");
    new JdbcTemplate(ds).execute("CREATE SCHEMA " + schema);
    Properties props = new Properties();
    props.setProperty("currentSchema", schema);
    ds.setConnectionProperties(props);
    Flyway.configure().dataSource(ds).schemas(schema).load().migrate();
    db = new JdbcTemplate(ds);
    tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
  }

  @AfterAll
  static void stop() {
    if (postgres != null) postgres.stop();
  }

  JobIngestion processor() {
    return new JobIngestion(
        db, rules, new JobMapper(json, rules, mappings), validator, inbox, null, endpoints);
  }

  void event(String vehicle, String action) throws Exception {
    var login =
        SimulationPayloads.create(
            json, "vehicle-login-logout", UUID.randomUUID().toString(), vehicle, "");
    login.put("action", action);
    inbox.accept(
        MessageType.LOGIN_LOGOUT,
        validator.validate(MessageType.LOGIN_LOGOUT, json.writeValueAsBytes(login)),
        "{}");
  }

  @BeforeEach
  void setup() throws Exception {
    db.execute(
        "TRUNCATE message_inbox,ordering_stream,tos_assignment,tos_review,tos_vehicle_position"
            + " CASCADE");
    db.update("UPDATE tos_control SET owner=null,lease_until=null,last_success=null,failures=0");
    inbox = new InboxRepository(db, tx);
    row = MappingTest.fixture().put("che_carry", "T1");
    when(endpoints.resolve("vehicle-job"))
        .thenReturn(new FosProperties.Target("https://localhost/api/v1/vehicle_job", null, true));
    when(client.fetch(List.of("T1"))).thenReturn(List.of(row));
    poller = new TosPoller(db, rules, tx, client, processor());
    db.execute("TRUNCATE fms_vehicle_profile");
    for (String vehicle : List.of("T1", "EXPIRED", "OUT"))
      db.update(
          "INSERT INTO fms_vehicle_profile(vehicle_id,user_id,enabled,updated_by)"
              + " VALUES(?,'operator123',true,'test')",
          vehicle);
    event("T1", "IN");
    var status = SimulationPayloads.create(json, "vehicle-status", "STATUS", "T1", "");
    inbox.accept(
        MessageType.VEHICLE_STATUS,
        validator.validate(MessageType.VEHICLE_STATUS, json.writeValueAsBytes(status)),
        "{}");
  }

  TosAdmin admin() {
    return new TosAdmin(db, rules, new JobMapper(json, rules, mappings), poller, processor(), null,
        inbox, json, endpoints, null, mappings);
  }

  void confirm(String vehicle, String key) {
    var admin = admin();
    var actor = mock(org.springframework.security.core.Authentication.class);
    when(actor.getName()).thenReturn("dispatcher");
    tx.executeWithoutResult(ignored -> admin.manualPosition(vehicle, key, actor));
  }

  void status(String key) throws Exception {
    var status = SimulationPayloads.create(json, "vehicle-status", UUID.randomUUID().toString(), "T1", "");
    status.put("currentPos", key);
    inbox.accept(MessageType.VEHICLE_STATUS,
        validator.validate(MessageType.VEHICLE_STATUS, json.writeValueAsBytes(status)), "{}");
  }

  @Test
  void nativePickupDraftAndApprovedDispatch() throws Exception {
    for (String field : List.of("priority", "assignment_id", "source_revision")) row.remove(field);
    row.put("move_type","LOAD").put("mi_status_code","2").put("job_step","LD-To Pick")
        .put("operation_visit","111111").put("truck_mission_order","1")
        .put("mi_is_pier_twin","NT").put("crane_job_status","Inactive")
        .put("job_step_change_tm","26-12-17 07:36:34").put("gross_weight_in_mt","29.7")
        .put("current_container_position","75C86K.3").put("tractor_operation_lane","L3");
    when(rules.assignmentField()).thenReturn(null);
    when(rules.revisionField()).thenReturn(null);
    when(rules.priorityField()).thenReturn(null);
    var preview = poller.cycle(true, true).getFirst();
    assertEquals("HOLD_FOR_REVIEW",preview.status());
    assertEquals("2026-12-17T07:36:34+04:00",preview.mapping().get("sourceTime"));
    assertEquals("M",preview.payload().at("/jobDetails/0/container/vehiclePos").asText());
    assertEquals("N",preview.payload().at("/jobDetails/0/twinFlag").asText());
    assertEquals("QC",preview.payload().at("/jobDetails/0/fromPosition/type").asText());
    assertEquals("75C",preview.payload().at("/jobDetails/0/toPosition/yardPosition/blockId").asText());
    assertEquals("HOLD_FOR_REVIEW",poller.cycle(true,false).getFirst().status());
    assertEquals(0,commands());
    when(rules.recapLoadPickup()).thenReturn(true);
    assertEquals("MAPPED", processor().testRows(List.of(row, row.deepCopy()), "QC01").getFirst().status());
    var conflict = processor().testRows(List.of(row, row.deepCopy().put("che_carry", "T2")), "QC01").getFirst();
    assertEquals("HOLD_FOR_REVIEW", conflict.status());
    assertTrue(conflict.reason().contains("Conflicting LOAD"));
    var incomplete = processor().testRows(List.of(row), "BAD").getFirst();
    assertEquals("HOLD_FOR_REVIEW", incomplete.status());
    assertTrue(incomplete.payload().at("/jobDetails/0/fromPosition").isNull());
    var live = poller.cycle(true,false).getFirst();
    assertEquals("QUEUED",live.status(),live.reason());
    assertEquals("1",live.payload().path("seqNo").asText());
    row.put("move_time","26-12-21 17:13:20").put("job_waiting_time","9090");
    assertEquals("UNCHANGED",poller.cycle(true,false).getFirst().status());
    row.put("job_step_change_tm","26-02-30 00:00:00");
    assertEquals("HOLD_FOR_REVIEW",poller.cycle(true,false).getFirst().status());
    assertEquals(1,commands());
  }

  @Test
  void compareRealAndSyntheticPreviewsWithoutDispatch() throws Exception {
    var real = poller.report(true, true);
    var mapped = real.results().getFirst();
    assertEquals("MAPPED", mapped.status());
    assertEquals("T1", mapped.sourceRows().getFirst().path("che_carry").asText());
    assertEquals("QC01", mapped.mapping().get("position"));
    var test = processor().testRows(List.of(row), "QC01").getFirst();
    assertEquals(mapped.payload().path("jobDetails"), test.payload().path("jobDetails"));
    var sample = processor().sample(RecapClient.envelope(admin().example()), "QC01").getFirst();
    assertEquals("MAPPED", sample.status(), sample.reason());
    assertEquals(29000, sample.payload().at("/jobDetails/0/container/weight").asInt());
    assertEquals("75C", sample.payload().at("/jobDetails/0/toPosition/yardPosition/blockId").asText());
    assertEquals("HOLD_FOR_REVIEW", processor().testRows(List.of(row), "BAD").getFirst().status());
    assertEquals(0, commands());
    assertEquals(0, db.queryForObject("SELECT count(*) FROM tos_review", Integer.class));
    assertEquals(0, db.queryForObject("SELECT count(*) FROM tos_assignment", Integer.class));
    assertEquals(0, db.queryForObject("SELECT count(*) FROM message_inbox WHERE message_type='VEHICLE_JOB'", Integer.class));
  }

  @Test
  void approveMissingLocationAndDispatchWithoutRestart() throws Exception {
    var actor = mock(org.springframework.security.core.Authentication.class);
    when(actor.getName()).thenReturn("dispatcher");
    var admin = admin();
    assertEquals("LOCATION_ALREADY_MAPPED", assertThrows(FosException.class,
        () -> admin.approveMapping("QC01", "QC", "QC04", "", "01", true, actor)).code);
    assertThrows(FosException.class,
        () -> admin.approveMapping("unknown", "QC", "QC04", "", "01", true, actor));
    when(rules.locations()).thenReturn(null);
    String key = "Berth-4/07";
    status(key);
    assertEquals("HOLD_FOR_REVIEW", poller.cycle(true, false).getFirst().status());
    assertThrows(FosException.class,
        () -> admin.approveMapping(key, "YARD", "B04", "", "01", true, actor));
    assertThrows(FosException.class,
        () -> admin.approveMapping(key, "QC", "QC04", "", "01", false, actor));
    assertNull(mappings.resolve(key));
    tx.executeWithoutResult(ignored ->
        admin.approveMapping(key, "QC", "QC04", "", "01", true, actor));
    assertTrue(mappings.keys().contains(key));
    assertNull(mappings.resolve(key.toLowerCase(Locale.ROOT)));
    assertThrows(FosException.class,
        () -> admin.approveMapping(key, "QC", "QC05", "", "02", true, actor));
    var result = poller.cycle(true, false).getFirst();
    assertEquals("QUEUED", result.status());
    assertEquals("QC04", result.payload().at("/jobDetails/0/fromPosition/cranePosition/QCId").asText());
    assertEquals("dispatcher", db.queryForObject(
        "SELECT approved_by FROM tos_location_mapping WHERE position_key=?", String.class, key));
    assertThrows(FosException.class,
        () -> admin.approveMapping("YARD1", "YARD", "", "07", "02", true, actor));
    admin.approveMapping("YARD1", "YARD", "B04", "07", "02", true, actor);
    assertEquals("07", json.readTree(mappings.resolve("YARD1")).at("/yardPosition/bay").asText());
  }

  @Test
  void missingPositionCanBeConfirmedAndUsedForDispatch() throws Exception {
    db.update("DELETE FROM tos_vehicle_position");
    assertEquals("UNMAPPED_REAL_POSITION",
        assertThrows(FosException.class, () -> confirm("T1", "UNKNOWN")).code);
    assertEquals("VEHICLE_NOT_LOGGED_IN",
        assertThrows(FosException.class, () -> confirm("SIM-T", "QC01")).code);
    confirm("T1", "QC01");
    var saved = db.queryForMap("SELECT * FROM tos_vehicle_position");
    assertEquals("dispatcher", saved.get("manual_by"));
    assertTrue(db.queryForObject("SELECT EXISTS(SELECT 1 FROM audit_event WHERE action='MANUAL_POSITION' AND actor='dispatcher')", Boolean.class));
    status(null);
    assertEquals(saved, db.queryForMap("SELECT * FROM tos_vehicle_position"));
    poller.cycle(true, false);
    assertEquals(1, commands());
    var delivery = new DeliveryRepository(db, tx, TestProperties.create());
    var work = delivery.claim("FMS", UUID.randomUUID()).orElseThrow();
    assertTrue(delivery.positionReady(work));
    status("QC02");
    assertFalse(delivery.positionReady(work));
    assertNull(db.queryForMap("SELECT * FROM tos_vehicle_position").get("manual_by"));
  }

  @Test
  void missingTelemetryUsesLastKnownWithoutChangingObservationTime() throws Exception {
    assertEquals("NEWER_OR_FRESH_POSITION_EXISTS",
        assertThrows(FosException.class, () -> confirm("T1", "QC01")).code);
    db.update("UPDATE tos_vehicle_position SET event_time=now()-interval '5 minutes'");
    var old = db.queryForMap("SELECT * FROM tos_vehicle_position");
    status(null);
    assertEquals(old, db.queryForMap("SELECT * FROM tos_vehicle_position"));
    var queued = poller.cycle(true, false).getFirst();
    assertEquals("QUEUED", queued.status());
    assertEquals("QC01", queued.payload().at("/jobDetails/0/fromPosition/cranePosition/QCId").asText());
    assertEquals(old, db.queryForMap("SELECT * FROM tos_vehicle_position"));
    confirm("T1", "QC01");
    assertEquals(1, commands());
    event("T1", "OUT");
    assertEquals("VEHICLE_NOT_LOGGED_IN",
        assertThrows(FosException.class, () -> confirm("T1", "QC01")).code);
  }

  @Test
  void allowlistDeniesUnknownAndRevokesActiveSession() throws Exception {
    int before = db.queryForObject("SELECT count(*) FROM message_inbox", Integer.class);
    assertEquals(403, assertThrows(FosException.class, () -> event("unlisted", "IN")).status);
    assertEquals(before, db.queryForObject("SELECT count(*) FROM message_inbox", Integer.class));
    var admin = new com.dpw.fos.admin.VehicleProfiles(db, inbox);
    var principal =
        new org.springframework.security.authentication.TestingAuthenticationToken(
            "admin", "", "ROLE_ADMIN");
    tx.executeWithoutResult(
        t ->
            admin.save(
                "T1",
                "operator123",
                false,
                principal,
                new org.springframework.web.servlet.mvc.support.RedirectAttributesModelMap()));
    assertTrue(poller.vehicles().isEmpty());
    assertThrows(FosException.class, () -> event("T1", "IN"));
    var props = mock(com.dpw.fos.adapter.solace.SolaceProperties.class);
    when(props.queue()).thenReturn("test");
    when(props.brokerId()).thenReturn("test");
    var ingress =
        new com.dpw.fos.adapter.solace.SolaceIngress(
            props, TestProperties.create(), validator, inbox, db, tx, json);
    var login = SimulationPayloads.create(json, "vehicle-login-logout", "DENIED", "T1", "");
    assertEquals(
        "QUARANTINED",
        ingress.acceptBound(
            "test",
            MessageType.LOGIN_LOGOUT,
            "session",
            "D",
            false,
            json.writeValueAsBytes(login),
            null));
    assertEquals(
        "FMS_VEHICLE_USER_NOT_ALLOWED",
        db.queryForObject(
            "SELECT failure_code FROM solace_message_log WHERE broker_message_id='D'",
            String.class));
    assertEquals(before, db.queryForObject("SELECT count(*) FROM message_inbox", Integer.class));
    tx.executeWithoutResult(
        t ->
            admin.save(
                "T1",
                "operator123",
                true,
                principal,
                new org.springframework.web.servlet.mvc.support.RedirectAttributesModelMap()));
    assertTrue(poller.vehicles().isEmpty());
    event("T1", "IN");
    assertEquals(List.of("T1"), poller.vehicles());
  }

  @Test
  void encryptedPollingHeadersAndEndpointChanges() {
    when(endpoints.validate(anyString())).thenAnswer(a -> a.getArgument(0));
    var connection =
        new PollConnection(
            db, rules, endpoints, inbox, Base64.getEncoder().encodeToString(new byte[32]));
    tx.executeWithoutResult(
        t ->
            connection.save(
                "https://tos.example/Listing?entityType=UnitVO&conditions=che_carry|EQ|OLD",
                "auto",
                "Authorization: Bearer test-value\nX-Terminal: T2",
                0,
                "admin"));
    assertEquals("https://tos.example/Listing", connection.snapshot().endpoint());
    assertEquals("Bearer test-value", connection.snapshot().headers().get("Authorization"));
    assertFalse(connection.view().toString().contains("test-value"));
    assertEquals(
        0,
        db.queryForObject(
            "SELECT position(convert_to('test-value','UTF8') in encrypted_headers) FROM"
                + " tos_connection",
            Integer.class));
    assertThrows(
        FosException.class,
        () -> connection.save("https://new.example/Listing", "keep", "", 1, "admin"));
    assertThrows(
        FosException.class,
        () ->
            connection.save("https://tos.example/Listing", "replace", "Host: invalid", 1, "admin"));
    assertThrows(
        FosException.class,
        () ->
            connection.save(
                "https://tos.example/Listing", "replace", "Accept: x\naccept: y", 1, "admin"));
    tx.executeWithoutResult(
        t -> connection.save("https://new.example/Listing", "replace", "", 1, "admin"));
    assertNull(connection.snapshot().headers().get("Authorization"));

    var withoutKey = new PollConnection(db, rules, endpoints, inbox, "");
    String url = "https://new.example/Listing";
    tx.executeWithoutResult(
        t ->
            withoutKey.save(
                url,
                "auto",
                "accept: application/json\r\nContent-Type: application/json",
                2,
                "admin"));
    assertEquals("application/json", withoutKey.snapshot().headers().get("Content-Type"));
    assertEquals("application/json", withoutKey.snapshot().headers().get("Accept"));
    assertThrows(
        FosException.class,
        () -> withoutKey.save(url, "replace", "Authorization: Bearer private", 3, "admin"));
    assertThrows(
        FosException.class,
        () -> withoutKey.save(url, "replace", "Accept: custom-value", 3, "admin"));
    assertEquals(2, withoutKey.snapshot().headers().size());
  }

  @AfterEach
  void close() {
    poller.stop();
  }

  int commands() {
    return db.queryForObject("SELECT count(*) FROM tos_command", Integer.class);
  }

  @Test
  void lifecycleAndRestart() {
    assertEquals("MAPPED", poller.cycle(true, true).getFirst().status());
    assertEquals(0, commands());
    assertNull(db.queryForObject("SELECT last_success FROM tos_control", String.class));
    var initial = poller.cycle(true, false).getFirst();
    assertEquals("QUEUED", initial.status());
    row.put("job_waiting_time", "999");
    var duplicate =
        tx.execute(s -> processor().process(List.of(row), JobIngestion.Route.poll(), false))
            .getFirst();
    assertEquals(initial.receiptId(), duplicate.receiptId());
    assertEquals(1, commands());
    row.put("priority", "100").put("source_revision", "2026-10-23T00:00:00Z");
    var updated = poller.cycle(true, false).getFirst();
    assertEquals(initial.jobId(), updated.jobId());
    assertNotEquals(initial.payload().get("msgId"), updated.payload().get("msgId"));
    assertEquals("UPDATE", updated.payload().get("jobState").textValue());
    row.put("source_revision", "2026-10-21T00:00:00Z");
    assertEquals("HOLD_FOR_REVIEW", poller.cycle(true, false).getFirst().status());
    row.put("source_revision", "2026-10-24T00:00:00Z").put("crane_job_status", "complete");
    var finish = poller.cycle(true, false).getFirst();
    assertEquals(initial.jobId(), finish.jobId());
    assertEquals("FINISH", finish.payload().get("jobState").textValue());
    when(client.fetch(anyList())).thenReturn(List.of());
    assertTrue(poller.cycle(true, false).isEmpty());
    assertEquals(3, commands());
  }

  @Test
  void concurrentAcceptance() throws Exception {
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      var futures = new ArrayList<Future<UUID>>();
      for (int i = 0; i < 5; i++)
        futures.add(
            pool.submit(
                () ->
                    tx.execute(
                        s ->
                            processor()
                                .process(List.of(row), JobIngestion.Route.poll(), false)
                                .getFirst()
                                .receiptId())));
      var receipts = new HashSet<UUID>();
      for (var f : futures) receipts.add(f.get(10, TimeUnit.SECONDS));
      assertEquals(1, receipts.size());
      assertEquals(1, commands());
    }
  }

  @Test
  void logoutDuringPollAndIndependentHold() throws Exception {
    event("EXPIRED", "IN");
    db.update(
        "UPDATE vehicle_session SET event_time=now()-interval '5 days' WHERE vehicle_id='EXPIRED'");
    event("OUT", "OUT");
    var synthetic =
        SimulationPayloads.create(json, "vehicle-login-logout", "SIM-LOGIN", "SIM-T", "");
    inbox.acceptSimulatedSession(
        validator.validate(MessageType.LOGIN_LOGOUT, json.writeValueAsBytes(synthetic)));
    assertEquals(List.of("T1"), poller.vehicles());
    when(client.fetch(anyList()))
        .thenAnswer(
            call -> {
              event("T1", "OUT");
              return List.of(
                  row,
                  row.deepCopy().put("assignment_id", "B").put("move_type", "RILD"),
                  row.deepCopy().put("assignment_id", "C").put("move_type", "RIDS"));
            });
    var results = poller.cycle(true, false);
    assertEquals(2, results.stream().filter(x -> x.status().equals("HOLD_FOR_REVIEW")).count());
    var delivery = new DeliveryRepository(db, tx, TestProperties.create());
    var work = delivery.claim("FMS", UUID.randomUUID()).orElseThrow();
    assertFalse(delivery.sessionReady(work));
    assertTrue(delivery.positionReady(work));
    db.update("UPDATE tos_vehicle_position SET event_time=now()-interval '5 minutes'");
    assertTrue(delivery.positionReady(work));
    db.update("UPDATE tos_vehicle_position SET event_time=now()+interval '5 minutes'");
    assertFalse(delivery.positionReady(work));
    db.update("DELETE FROM tos_vehicle_position");
    assertFalse(delivery.positionReady(work));
    assertEquals(1, commands());
  }

  @Test
  void ownershipAndFailure() {
    db.update(
        "UPDATE tos_control SET owner=?,lease_until=now()+interval '1 minute'", UUID.randomUUID());
    assertThrows(FosException.class, () -> poller.cycle(true, false));
    db.update("UPDATE tos_control SET lease_until=now()-interval '1 second'");
    when(client.fetch(anyList()))
        .thenAnswer(
            call -> {
              db.update("UPDATE tos_control SET owner=?", UUID.randomUUID());
              return List.of(row);
            });
    assertEquals(
        "TOS_LEASE_LOST", assertThrows(FosException.class, () -> poller.cycle(true, false)).code);
    assertEquals(0, commands());
    db.update("UPDATE tos_control SET owner=null");
    doThrow(new RecapClient.RateLimited(90)).when(client).fetch(anyList());
    assertThrows(FosException.class, () -> poller.cycle(true, false));
    assertTrue(
        db.queryForObject(
            "SELECT next_poll>now()+interval '80 seconds' AND last_success IS NULL FROM"
                + " tos_control",
            Boolean.class));
  }
}
