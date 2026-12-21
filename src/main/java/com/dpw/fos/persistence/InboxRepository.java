package com.dpw.fos.persistence;

import com.dpw.fos.contract.ContractValidator.Validated;
import com.dpw.fos.domain.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionTemplate;

@Repository
public class InboxRepository {
  private final JdbcTemplate db;
  private final TransactionTemplate tx;

  public InboxRepository(JdbcTemplate db, TransactionTemplate tx) {
    this.db = db;
    this.tx = tx;
  }

  public record Receipt(
      UUID receiptId, String msgId, String source, String state, String outcome) {}

  public Receipt accept(MessageType type, Validated v, String metadata) {
    return accept(type, v, metadata, "REAL");
  }

  public Receipt acceptSimulatedSession(Validated v) {
    return accept(MessageType.LOGIN_LOGOUT, v, "{\"transport\":\"SIMULATOR\"}", "SIMULATED");
  }

  private Receipt accept(MessageType type, Validated v, String metadata, String origin) {
    return tx.execute(
        s -> {
          db.queryForObject(
              "SELECT pg_advisory_xact_lock(hashtextextended(?,0)) IS NULL",
              Boolean.class,
              "ingress:" + type.source + ":" + type.name() + ":" + v.msgId());
          UUID id = UUID.randomUUID();
          int inserted =
              db.update(
                  """
INSERT INTO message_inbox(receipt_id,source,message_type,msg_id,vehicle_id,source_timestamp,source_timestamp_text,payload_hash,payload,raw_payload,transport_metadata,contract_version)
VALUES(?,?,?,?,?,?,?,?,?::jsonb,?,?::jsonb,'development-v1') ON CONFLICT(source,message_type,msg_id) DO NOTHING
""",
                  id,
                  type.source,
                  type.name(),
                  v.msgId(),
                  v.vehicleId(),
                  v.time(),
                  v.timestamp(),
                  v.hash(),
                  v.raw(),
                  v.raw(),
                  metadata);
          if (inserted == 0) {
            var rows =
                db.queryForList(
                    "SELECT receipt_id,payload_hash FROM message_inbox WHERE source=? AND"
                        + " message_type=? AND msg_id=?",
                    type.source,
                    type.name(),
                    v.msgId());
            var existing = rows.getFirst();
            if (!v.hash().equals(existing.get("payload_hash")))
              throw new FosException(409, "IDENTITY_CONFLICT");
            return get((UUID) existing.get("receipt_id"));
          }
          if (type == MessageType.VEHICLE_STATUS) recordPosition(db, origin, v);
          if (type == MessageType.LOGIN_LOGOUT) recordSession(id, v, origin);
          String stream = type.source + ":" + type.name() + ":" + v.orderingKey();
          db.update(
              "INSERT INTO ordering_stream(stream_key) VALUES(?) ON CONFLICT DO NOTHING", stream);
          Long seq =
              db.queryForObject(
                  "UPDATE ordering_stream SET next_sequence=next_sequence+1 WHERE stream_key=?"
                      + " RETURNING next_sequence",
                  Long.class,
                  stream);
          db.update(
              "INSERT INTO delivery(delivery_id,receipt_id,target,state,stream_key,sequence)"
                  + " VALUES(?,?,?,'PENDING',?,?)",
              UUID.randomUUID(),
              id,
              type.target,
              stream,
              seq);
          return get(id);
        });
  }

  public static void recordPosition(JdbcTemplate db, String origin, Validated v) {
    String position = v.json().path("currentPos").textValue();
    // A GPS-only status neither erases nor refreshes the last business position.
    if (position == null || position.isBlank()) return;
    db.update(
        """
        INSERT INTO tos_vehicle_position(origin,vehicle_id,event_time,current_pos) VALUES(?,?,?,?)
        ON CONFLICT(origin,vehicle_id) DO UPDATE SET event_time=excluded.event_time, manual_by=NULL,
        current_pos=CASE WHEN excluded.event_time=tos_vehicle_position.event_time
          AND excluded.current_pos IS DISTINCT FROM tos_vehicle_position.current_pos THEN NULL
          ELSE excluded.current_pos END
        WHERE excluded.event_time>=tos_vehicle_position.event_time
        """,
        origin,
        v.vehicleId(),
        v.time(),
        position);
  }

  // Called inside the admin transaction. Serialize with logout and profile revocation.
  public void confirmPosition(String vehicle, String position, String actor, int freshSeconds) {
    lockSession("REAL", vehicle);
    if (!Boolean.TRUE.equals(
        db.queryForObject(
            """
            SELECT EXISTS(SELECT 1 FROM vehicle_session s JOIN fms_vehicle_profile f
              USING(vehicle_id,user_id)
              WHERE s.origin='REAL' AND s.vehicle_id=? AND s.action='IN' AND f.enabled
                AND s.event_time>clock_timestamp()-
                  (SELECT session_ttl_seconds FROM operational_policy WHERE id=1)*interval '1 second')
            """,
            Boolean.class,
            vehicle))) throw new FosException(409, "VEHICLE_NOT_LOGGED_IN");
    int saved =
        db.update(
            """
            INSERT INTO tos_vehicle_position AS p(origin,vehicle_id,event_time,current_pos,manual_by)
            VALUES('REAL',?,clock_timestamp(),?,?)
            ON CONFLICT(origin,vehicle_id) DO UPDATE SET
              event_time=excluded.event_time,current_pos=excluded.current_pos,manual_by=excluded.manual_by
            WHERE p.event_time < excluded.event_time AND
              (p.current_pos IS NULL OR p.event_time < excluded.event_time-?*interval '1 second')
            """,
            vehicle,
            position,
            actor,
            freshSeconds);
    if (saved == 0) throw new FosException(409, "NEWER_OR_FRESH_POSITION_EXISTS");
    audit(actor, "MANUAL_POSITION", null, vehicle + " currentPos=" + position, "ACCEPTED");
  }

  private void lockSession(String origin, String vehicle) {
    db.queryForObject(
        "SELECT pg_advisory_xact_lock(hashtextextended(?,0)) IS NULL",
        Boolean.class,
        "session:" + origin + ":" + vehicle);
  }

  // Call inside the inbox or broker transaction. The admin update takes the same lock.
  public String realSessionDenial(Validated v) {
    lockSession("REAL", v.vehicleId());
    String operator = v.json().path("userId").asText();
    if (!Boolean.TRUE.equals(
        db.queryForObject(
            "SELECT EXISTS(SELECT 1 FROM fms_vehicle_profile WHERE vehicle_id=? AND user_id=? AND"
                + " enabled)",
            Boolean.class,
            v.vehicleId(),
            operator))) return "FMS_VEHICLE_USER_NOT_ALLOWED";
    if ("OUT".equals(v.json().path("action").asText())
        && Boolean.TRUE.equals(
            db.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM vehicle_session WHERE origin='REAL' AND vehicle_id=?"
                    + " AND action='IN' AND user_id<>? AND event_time<=?)",
                Boolean.class,
                v.vehicleId(),
                operator,
                v.time()))) return "FMS_SESSION_USER_MISMATCH";
    return null;
  }

  private void recordSession(UUID id, Validated v, String origin) {
    if ("REAL".equals(origin)) {
      String denial = realSessionDenial(v);
      if (denial != null) throw new FosException(403, denial);
    } else {
      lockSession(origin, v.vehicleId());
    }
    String action = v.json().path("action").asText();
    String user = v.json().path("userId").asText(), name = v.json().path("userName").asText();
    db.update(
        """
INSERT INTO vehicle_session_event(receipt_id,origin,vehicle_id,action,user_id,user_name,event_time)
VALUES(?,?,?,?,?,?,?)
""",
        id,
        origin,
        v.vehicleId(),
        action,
        user,
        name,
        v.time());
    db.update(
        """
INSERT INTO vehicle_session(origin,vehicle_id,action,user_id,user_name,event_time,receipt_id)
VALUES(?,?,?,?,?,?,?) ON CONFLICT(origin,vehicle_id) DO UPDATE SET
action=EXCLUDED.action,user_id=EXCLUDED.user_id,user_name=EXCLUDED.user_name,
event_time=EXCLUDED.event_time,received_at=clock_timestamp(),receipt_id=EXCLUDED.receipt_id
WHERE EXCLUDED.event_time>vehicle_session.event_time
   OR (EXCLUDED.event_time=vehicle_session.event_time AND EXCLUDED.action='OUT')
""",
        origin,
        v.vehicleId(),
        action,
        user,
        name,
        v.time(),
        id);
  }

  public Receipt get(UUID id) {
    var r =
        db.query(
            """
SELECT i.receipt_id,i.msg_id,i.source,d.state,d.last_outcome FROM message_inbox i JOIN delivery d USING(receipt_id) WHERE i.receipt_id=?
""",
            (rs, n) ->
                new Receipt(
                    rs.getObject(1, UUID.class),
                    rs.getString(2),
                    rs.getString(3),
                    rs.getString(4),
                    rs.getString(5)),
            id);
    if (r.isEmpty()) throw new FosException(404, "NOT_FOUND");
    return r.getFirst();
  }

  public List<Map<String, Object>> list(int page, int size, String state) {
    if (page < 0 || page > 10000 || size < 1 || size > 100)
      throw new FosException(400, "INVALID_PAGE");
    return db.queryForList(
        """
SELECT i.receipt_id,i.message_type,i.received_at,d.target,d.state,d.attempt_count,d.last_outcome
FROM message_inbox i JOIN delivery d USING(receipt_id) WHERE (?::text IS NULL OR d.state=?)
ORDER BY i.received_at DESC,i.receipt_id LIMIT ? OFFSET ?
""",
        state,
        state,
        size,
        page * size);
  }

  public void audit(String actor, String action, UUID id, String reason, String result) {
    db.update(
        "INSERT INTO audit_event(audit_id,actor,action,receipt_id,reason,result)"
            + " VALUES(?,?,?,?,?,?)",
        UUID.randomUUID(),
        actor,
        action,
        id,
        reason,
        result);
  }

  public void replay(UUID id, String actor, String token, String reason) {
    tx.executeWithoutResult(
        s -> {
          // Serialize tokens across deliveries before taking a delivery lock: no check-then-insert
          // race.
          db.queryForObject(
              "SELECT pg_advisory_xact_lock(hashtextextended(?,0)) IS NULL",
              Boolean.class,
              actor + ":" + token);
          var prior =
              db.queryForList(
                  "SELECT receipt_id,reason FROM replay_request WHERE actor=? AND request_token=?",
                  actor,
                  token);
          if (!prior.isEmpty()) {
            if (!id.equals(prior.getFirst().get("receipt_id"))
                || !reason.equals(prior.getFirst().get("reason")))
              throw new FosException(409, "REPLAY_TOKEN_CONFLICT");
            return;
          }
          var rows =
              db.queryForList(
                  "SELECT d.state,i.message_type,i.raw_payload FROM delivery d JOIN message_inbox i"
                      + " USING(receipt_id) WHERE receipt_id=? FOR UPDATE OF d",
                  id);
          if (rows.isEmpty()) throw new FosException(404, "NOT_FOUND");
          var row = rows.getFirst();
          // Ambiguous, completed, expired and remote-accepted deliveries need counterpart
          // reconciliation, never blind replay.
          if (!Set.of("BUSINESS_REJECTED", "EXHAUSTED").contains(row.get("state"))
              || row.get("raw_payload") == null
              || MessageType.valueOf((String) row.get("message_type")).realtimeStatus())
            throw new FosException(409, "REPLAY_REQUIRES_RECONCILIATION");
          db.update(
              "INSERT INTO replay_request(actor,request_token,receipt_id,reason) VALUES(?,?,?,?)",
              actor,
              token,
              id,
              reason);
          db.update(
              "UPDATE delivery SET"
                  + " state='PENDING',retry_cycle_start=attempt_count,next_attempt_at=clock_timestamp(),last_outcome='MANUAL_REPLAY'"
                  + " WHERE receipt_id=?",
              id);
          audit(actor, "REPLAY", id, reason, "PENDING");
        });
  }
}
