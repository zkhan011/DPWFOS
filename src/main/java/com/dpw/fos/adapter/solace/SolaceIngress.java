package com.dpw.fos.adapter.solace;

import com.dpw.fos.config.ConfigUpdate;
import com.dpw.fos.config.FosProperties;
import com.dpw.fos.contract.ContractValidator;
import com.dpw.fos.domain.*;
import com.dpw.fos.persistence.InboxRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.security.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class SolaceIngress {
  private volatile SolaceProperties p;

  void useBroker(SolaceProperties broker) { p = broker; }
  private volatile FosProperties fos;
  private final ContractValidator validator;
  private final InboxRepository inbox;
  private final JdbcTemplate db;
  private final TransactionTemplate tx;
  private final ObjectMapper mapper;

  public SolaceIngress(
      SolaceProperties p,
      FosProperties fos,
      ContractValidator validator,
      InboxRepository inbox,
      JdbcTemplate db,
      TransactionTemplate tx,
      ObjectMapper mapper) {
    this.p = p;
    this.fos = fos;
    this.validator = validator;
    this.inbox = inbox;
    this.db = db;
    this.tx = tx;
    this.mapper = mapper;
  }

  public MessageType type(String topic) {
    if (p.yardTopic().equals(topic)) return MessageType.YARD_EVENT;
    if (p.operationTopic().equals(topic)) return MessageType.OPERATION_STATUS;
    if (p.sessionTopic().equals(topic)) return MessageType.LOGIN_LOGOUT;
    throw new FosException(400, "UNEXPECTED_SOLACE_TOPIC");
  }

  public String accept(
      String topic,
      String brokerMessageId,
      boolean redelivered,
      byte[] raw,
      String transportFailure) {
    return acceptBound(p.queue(), null, topic, brokerMessageId, redelivered, raw, transportFailure);
  }

  public String acceptBound(
      String queue,
      MessageType boundType,
      String topic,
      String brokerMessageId,
      boolean redelivered,
      byte[] raw,
      String transportFailure) {
    // Validation happens before opening the DB transaction. Identity conflicts are checked before
    // inbox.accept to avoid catching an exception from a nested REQUIRED transaction.
    ContractValidator.Validated value = null;
    MessageType type = null;
    String failure = transportFailure;
    if (failure == null)
      try {
        type = boundType == null ? type(topic) : boundType;
        value = validator.validate(type, raw);
      } catch (FosException e) {
        failure = e.code;
      }
    final var validated = value;
    final var messageType = type;
    final String validationFailure = failure;
    return tx.execute(
        s -> {
          String result = validationFailure;
          UUID receipt = null;
          if (result == null) {
            db.queryForObject(
                "SELECT pg_advisory_xact_lock(hashtextextended(?,0)) IS NULL",
                Boolean.class,
                "ingress:"
                    + messageType.source
                    + ":"
                    + messageType.name()
                    + ":"
                    + validated.msgId());
            var prior =
                db.queryForList(
                    "SELECT receipt_id,payload_hash FROM message_inbox WHERE source=? AND"
                        + " message_type=? AND msg_id=?",
                    messageType.source,
                    messageType.name(),
                    validated.msgId());
            if (!prior.isEmpty() && !validated.hash().equals(prior.getFirst().get("payload_hash")))
              result = "IDENTITY_CONFLICT";
            else if (prior.isEmpty() && messageType == MessageType.LOGIN_LOGOUT)
              result = inbox.realSessionDenial(validated);
            if (result == null)
              receipt = inbox.accept(messageType, validated, metadata(queue, topic)).receiptId();
          }
          db.update(
              """
INSERT INTO solace_message_log(log_id,broker_id,queue_name,topic,broker_message_id,redelivered,status,failure_code,receipt_id,payload_hash,raw_bytes,payload_size)
VALUES(?,?,?,?,?,?,?,?,?,?,?,?)
""",
              UUID.randomUUID(),
              p.brokerId(),
              queue,
              safe(topic, 1024),
              safe(brokerMessageId, 256),
              redelivered,
              result == null ? "ACCEPTED" : "QUARANTINED",
              result,
              receipt,
              hash(raw),
              raw.length <= fos.maxBytes() ? raw : null,
              raw.length);
          return result == null ? "ACCEPTED" : "QUARANTINED";
        });
  }

  private String metadata(String queue, String topic) {
    try {
      return mapper.writeValueAsString(
          Map.of("transport", "SOLACE", "broker", p.brokerId(), "queue", queue, "topic", topic));
    } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
      throw new IllegalStateException(e);
    }
  }

  private static String safe(String value, int max) {
    return value == null
        ? ""
        : value.substring(0, Math.min(value.length(), max)).replace("\u0000", "\uFFFD");
  }

  private static String hash(byte[] raw) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  @org.springframework.context.event.EventListener
  public void applySettings(ConfigUpdate change) {
    if (change.group().equals("Delivery")) fos = change.fos();
  }
}
