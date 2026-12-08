package com.dpw.fos.adapter.solace;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.dpw.fos.TestProperties;
import com.solacesystems.jcsmp.*;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.mock.env.MockEnvironment;

class SolaceConsumerTest {
  static SolaceProperties properties(boolean enabled, String host) {
    return new SolaceProperties(
        enabled,
        host,
        "default",
        "test",
        "test-only",
        "fos.events",
        "test",
        "yard",
        "operation",
        "session",
        "",
        "");
  }

  @Test
  void validatesTlsAndDistinctTopics() {
    assertThrows(
        IllegalStateException.class,
        () -> properties(true, "tcp://localhost:55555").validate(true, false));
    assertThrows(
        IllegalStateException.class,
        () -> properties(true, "tcp://localhost:55555").validate(false, false));
    properties(true, "tcp://localhost:55555").validate(false, true);
    properties(true, "tcps://localhost:55443").validate(true, false);
    assertThrows(
        IllegalStateException.class,
        () -> properties(true, "tcps://u:p@localhost:55443").validate(true, false));
  }

  @Test
  void neverAcknowledgesDatabaseFailureAndAcknowledgesCommittedQuarantine() {
    var ingress = mock(SolaceIngress.class);
    var env = new MockEnvironment();
    env.setActiveProfiles("local");
    var consumer =
        new SolaceConsumer(
            properties(false, "tcp://localhost:55555"), ingress, TestProperties.create(), env);
    var msg = mock(BytesMessage.class);
    when(msg.getData()).thenReturn("{}".getBytes());
    when(msg.getDestination()).thenReturn(JCSMPFactory.onlyInstance().createTopic("yard"));
    when(ingress.accept(anyString(), any(), anyBoolean(), any(), any()))
        .thenThrow(new DataAccessResourceFailureException("down"));
    assertThrows(DataAccessResourceFailureException.class, () -> consumer.process(msg));
    verify(msg, never()).ackMessage();
    doReturn("QUARANTINED").when(ingress).accept(anyString(), any(), anyBoolean(), any(), any());
    consumer.process(msg);
    var order = inOrder(ingress, msg);
    order.verify(ingress, times(2)).accept(anyString(), any(), anyBoolean(), any(), any());
    order.verify(msg).ackMessage();
    assertEquals(1, consumer.getQuarantined());
    consumer.close();
  }

  @Test
  void acceptsTextAndRejectsOversizedBodyBeforeAck() {
    var ingress = mock(SolaceIngress.class);
    var consumer =
        new SolaceConsumer(
            properties(false, "tcp://localhost:55555"),
            ingress,
            TestProperties.create(),
            new MockEnvironment());
    var msg = mock(TextMessage.class);
    when(msg.getText()).thenReturn("{}".repeat(150000));
    when(ingress.accept(anyString(), any(), anyBoolean(), any(), eq("PAYLOAD_TOO_LARGE")))
        .thenReturn("QUARANTINED");
    consumer.process(msg);
    verify(ingress).accept(eq(""), any(), eq(false), any(), eq("PAYLOAD_TOO_LARGE"));
    verify(msg).ackMessage();
    consumer.close();
  }

  @Test
  void reportsLinkageFailureInsteadOfRemainingConnecting() {
    var consumer =
        new SolaceConsumer(
            properties(true, "tcps://localhost:55443"),
            mock(SolaceIngress.class),
            TestProperties.create(),
            new MockEnvironment());
    consumer.runGuarded(
        () -> {
          throw new NoClassDefFoundError("io/netty/channel/MultiThreadIoEventLoopGroup");
        });
    assertEquals("FAILED", consumer.getState());
    assertTrue(consumer.getError().contains("NoClassDefFoundError"));
    assertEquals(
        org.springframework.boot.actuate.health.Status.DOWN,
        new SolaceHealthIndicator(consumer).health().getStatus());
    consumer.close();
  }

  @Test
  void sdkCanInitializeTransportWithManagedNetty() {
    assertTimeoutPreemptively(
        java.time.Duration.ofSeconds(15),
        () -> {
          // Reserve an unused local port, then close it: exercise real SDK transport without a
          // broker.
          int port;
          try (var socket =
              new java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
            port = socket.getLocalPort();
          }
          var config = new JCSMPProperties();
          config.setProperty(JCSMPProperties.HOST, "tcp://localhost:" + port);
          config.setProperty(JCSMPProperties.VPN_NAME, "default");
          config.setProperty(JCSMPProperties.USERNAME, "test");
          var channel = new JCSMPChannelProperties();
          channel.setConnectTimeoutInMillis(1000);
          channel.setConnectRetries(0);
          channel.setReconnectRetries(0);
          config.setProperty(JCSMPProperties.CLIENT_CHANNEL_PROPERTIES, channel);
          var session = JCSMPFactory.onlyInstance().createSession(config);
          try {
            // A connection refusal is expected; a linkage error is a dependency regression.
            assertThrows(JCSMPException.class, session::connect);
          } finally {
            session.closeSession();
          }
        });
  }

  @Test
  void dedicatedQueuesRouteIndependentlyAndAcknowledgeOnlyAfterCommit() {
    var ingress = mock(SolaceIngress.class);
    var queues = new StatusQueueProperties(true, false, "vehicle", "operation", "crane");
    var consumer =
        new SolaceConsumer(
            properties(true, "tcps://localhost:55443"),
            ingress,
            TestProperties.create(),
            new MockEnvironment(),
            queues);
    try {
      assertEquals(3, consumer.getConnections().size());
      var types =
          new com.dpw.fos.domain.MessageType[] {
            com.dpw.fos.domain.MessageType.VEHICLE_STATUS,
            com.dpw.fos.domain.MessageType.OPERATION_STATUS,
            com.dpw.fos.domain.MessageType.CRANE_OPERATION_STATUS
          };
      for (int i = 0; i < 3; i++) {
        var child = consumer.getConnections().get(i);
        var msg = mock(TextMessage.class);
        when(msg.getText()).thenReturn("{}");
        when(msg.getDestination())
            .thenReturn(JCSMPFactory.onlyInstance().createTopic("publisher/topic"));
        when(ingress.acceptBound(
                eq(child.getQueue()), eq(types[i]), anyString(), any(), anyBoolean(), any(), any()))
            .thenReturn("ACCEPTED");
        child.process(msg);
        var ordered = inOrder(ingress, msg);
        ordered
            .verify(ingress)
            .acceptBound(
                eq(child.getQueue()),
                eq(types[i]),
                eq("publisher/topic"),
                any(),
                eq(false),
                any(),
                isNull());
        ordered.verify(msg).ackMessage();
      }
      assertEquals(3, consumer.getAccepted());
      consumer
          .getConnections()
          .getFirst()
          .runGuarded(
              () -> {
                throw new NoClassDefFoundError("test");
              });
      assertEquals("FAILED", consumer.getState());
      assertEquals("DISABLED", consumer.getConnections().get(1).getState());
      var msg = mock(TextMessage.class);
      when(msg.getText()).thenReturn("{}");
      when(ingress.acceptBound(eq("crane"), any(), anyString(), any(), anyBoolean(), any(), any()))
          .thenThrow(new DataAccessResourceFailureException("down"));
      assertThrows(
          DataAccessResourceFailureException.class,
          () -> consumer.getConnections().get(2).process(msg));
      verify(msg, never()).ackMessage();
    } finally {
      consumer.close();
    }
  }

  @Test
  void rejectsDuplicateQueuesAndEmptySelection() {
    assertThrows(
        IllegalStateException.class,
        () -> new StatusQueueProperties(true, false, "same", "same", "crane").bindings());
    assertThrows(
        IllegalStateException.class,
        () ->
            new SolaceConsumer(
                properties(true, "tcps://localhost:55443"),
                mock(SolaceIngress.class),
                TestProperties.create(),
                new MockEnvironment(),
                new StatusQueueProperties(false, false, "v", "o", "c")));
  }
}
