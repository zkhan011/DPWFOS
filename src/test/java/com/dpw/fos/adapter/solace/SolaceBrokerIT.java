package com.dpw.fos.adapter.solace;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

import com.dpw.fos.TestProperties;
import com.dpw.fos.contract.ContractValidator;
import com.dpw.fos.persistence.InboxRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import org.eclipse.paho.client.mqttv3.*;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.*;

@Testcontainers
class SolaceBrokerIT {
  @Container
  static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16.6-alpine");

  @Container
  static GenericContainer<?> broker =
      new GenericContainer<>("solace/solace-pubsub-standard:10.25.0")
          .withEnv("username_admin_globalaccesslevel", "admin")
          .withEnv("username_admin_password", "admin-test-only")
          .withEnv("system_scaling_maxconnectioncount", "100")
          .withSharedMemorySize(1024L * 1024 * 1024)
          .withCreateContainerCmdModifier(
              cmd ->
                  cmd.getHostConfig()
                      .withUlimits(
                          java.util.List.of(
                              new com.github.dockerjava.api.model.Ulimit(
                                  "nofile", 524288L, 524288L))))
          .withExposedPorts(8080, 55555, 1883)
          .waitingFor(
              Wait.forHttp("/SEMP/v2/config/msgVpns/default")
                  .forPort(8080)
                  .withBasicCredentials("admin", "admin-test-only")
                  .forStatusCode(200))
          .withStartupTimeout(Duration.ofMinutes(4));

  void semp(String method, String path, String json) throws Exception {
    var response =
        HttpClient.newHttpClient()
            .send(
                HttpRequest.newBuilder(
                        URI.create(
                            "http://"
                                + broker.getHost()
                                + ":"
                                + broker.getMappedPort(8080)
                                + "/SEMP/v2/config/msgVpns/default"
                                + path))
                    .header(
                        "Authorization",
                        "Basic "
                            + Base64.getEncoder()
                                .encodeToString(
                                    "admin:admin-test-only".getBytes(StandardCharsets.UTF_8)))
                    .header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofString(json))
                    .build(),
                HttpResponse.BodyHandlers.ofString());
    assertTrue(response.statusCode() >= 200 && response.statusCode() < 300, response.body());
  }

  @Test
  void mqttPublishedEventsAreDurableDeduplicatedAndRedeliveredAfterDatabaseFailure()
      throws Exception {
    semp(
        "PATCH",
        "/clientUsernames/default",
        "{\"enabled\":true,\"password\":\"client-test-only\"}");
    semp(
        "POST",
        "/queues",
        "{\"queueName\":\"fos-test\",\"accessType\":\"exclusive\",\"permission\":\"consume\",\"ingressEnabled\":true,\"egressEnabled\":true}");
    for (String topic : List.of("yard", "operation", "session"))
      semp("POST", "/queues/fos-test/subscriptions", "{\"subscriptionTopic\":\"" + topic + "\"}");
    var ds =
        new DriverManagerDataSource(
            postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    Flyway.configure().dataSource(ds).load().migrate();
    var db = new JdbcTemplate(ds);
    var tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
    var p =
        new SolaceProperties(
            true,
            "tcp://" + broker.getHost() + ":" + broker.getMappedPort(55555),
            "default",
            "default",
            "client-test-only",
            "fos-test",
            "test",
            "yard",
            "operation",
            "session",
            "",
            "");
    var fos = TestProperties.create();
    var ingress =
        new SolaceIngress(
            p,
            fos,
            new ContractValidator(fos),
            new InboxRepository(db, tx),
            db,
            tx,
            new ObjectMapper());
    var env = new MockEnvironment();
    env.setActiveProfiles("local");
    var consumer = new SolaceConsumer(p, ingress, fos, env);
    var mqtt =
        new MqttClient(
            "tcp://" + broker.getHost() + ":" + broker.getMappedPort(1883),
            "fos-it-" + UUID.randomUUID(),
            new MemoryPersistence());
    var options = new MqttConnectOptions();
    options.setUserName("default");
    options.setPassword("client-test-only".toCharArray());
    options.setCleanSession(true);
    options.setConnectionTimeout(10);
    mqtt.connect(options);
    try {
      // Publish while FOS is offline: durable queue subscriptions must spool MQTT QoS 1 events.
      byte[] raw = Files.readAllBytes(Path.of("contracts/examples/vehicle-yard-event.json"));
      mqtt.publish("yard", raw, 1, false);
      mqtt.publish("yard", raw, 1, false);
      mqtt.publish("yard", "invalid".getBytes(StandardCharsets.UTF_8), 1, false);
      consumer.start();
      await()
          .atMost(Duration.ofSeconds(60))
          .untilAsserted(
              () -> {
                assertEquals(
                    1, db.queryForObject("SELECT count(*) FROM message_inbox", Integer.class));
                assertEquals(
                    3, db.queryForObject("SELECT count(*) FROM solace_message_log", Integer.class));
                assertEquals(
                    1,
                    db.queryForObject(
                        "SELECT count(*) FROM solace_message_log WHERE status='QUARANTINED'",
                        Integer.class));
              });
      db.execute(
          "ALTER TABLE solace_message_log ADD CONSTRAINT temporary_failure CHECK(false) NOT VALID");
      String next =
          new String(raw, StandardCharsets.UTF_8)
              .replace("YARD-20261022-000001", "NEW-AFTER-FAILURE");
      mqtt.publish("yard", next.getBytes(StandardCharsets.UTF_8), 1, false);
      await()
          .atMost(Duration.ofSeconds(30))
          .until(() -> consumer.getState().equals("RECONNECTING"));
      assertEquals(1, db.queryForObject("SELECT count(*) FROM message_inbox", Integer.class));
      db.execute("ALTER TABLE solace_message_log DROP CONSTRAINT temporary_failure");
      await()
          .atMost(Duration.ofSeconds(60))
          .untilAsserted(
              () -> {
                assertEquals(
                    2, db.queryForObject("SELECT count(*) FROM message_inbox", Integer.class));
                assertEquals(
                    4, db.queryForObject("SELECT count(*) FROM solace_message_log", Integer.class));
              });
      // Exercise all dedicated bindings and their actual persisted queue/source/target metadata.
      var statusQueues = new StatusQueueProperties(true, false, "status-v", "status-o", "status-c");
      for (String queue : statusQueues.bindings().keySet()) {
        semp(
            "POST",
            "/queues",
            "{\"queueName\":\""
                + queue
                + "\",\"accessType\":\"exclusive\",\"permission\":\"consume\",\"ingressEnabled\":true,\"egressEnabled\":true}");
        semp(
            "POST",
            "/queues/" + queue + "/subscriptions",
            "{\"subscriptionTopic\":\"pub/" + queue + "\"}");
      }
      var statuses = new SolaceConsumer(p, ingress, fos, env, statusQueues);
      try {
        statuses.start();
        await().atMost(Duration.ofSeconds(30)).until(() -> statuses.getState().equals("CONNECTED"));
        var names =
            Map.of(
                "status-v",
                "vehicle-status",
                "status-o",
                "vehicle-operation-status",
                "status-c",
                "crane-operation-status");
        var mapper = new ObjectMapper();
        for (var entry : names.entrySet()) {
          var node =
              (com.fasterxml.jackson.databind.node.ObjectNode)
                  mapper.readTree(
                      Files.readString(
                          Path.of("contracts/examples/" + entry.getValue() + ".json")));
          node.put("msgId", entry.getKey());
          node.put("eventTimestamp", java.time.OffsetDateTime.now().toString());
          if (entry.getKey().equals("status-c")) {
            node.remove("vehicleId");
            node.putNull("craneId");
          }
          var body = mapper.writeValueAsBytes(node);
          mqtt.publish("pub/" + entry.getKey(), body, 1, false);
          mqtt.publish("pub/" + entry.getKey(), body, 1, false);
        }
        await()
            .atMost(Duration.ofSeconds(30))
            .untilAsserted(
                () -> {
                  assertEquals(
                      3,
                      db.queryForObject(
                          "SELECT count(*) FROM message_inbox WHERE msg_id IN"
                              + " ('status-v','status-o','status-c')",
                          Integer.class));
                  assertEquals(
                      6,
                      db.queryForObject(
                          "SELECT count(*) FROM solace_message_log WHERE queue_name IN"
                              + " ('status-v','status-o','status-c')",
                          Integer.class));
                });
        for (var entry : statusQueues.bindings().entrySet()) {
          var row =
              db.queryForMap(
                  "SELECT"
                      + " i.source,i.message_type,i.vehicle_id,d.target,i.transport_metadata->>'queue'"
                      + " queue FROM message_inbox i JOIN delivery d USING(receipt_id) WHERE"
                      + " msg_id=?",
                  entry.getKey());
          assertEquals(entry.getValue().source, row.get("source"));
          assertEquals(entry.getValue().target, row.get("target"));
          assertEquals(entry.getValue().name(), row.get("message_type"));
          assertEquals(entry.getKey(), row.get("queue"));
          if (entry.getKey().equals("status-c")) assertNull(row.get("vehicle_id"));
        }
      } finally {
        statuses.close();
      }
    } finally {
      consumer.close();
      if (mqtt.isConnected()) mqtt.disconnect();
      mqtt.close();
    }
  }
}
