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
}
