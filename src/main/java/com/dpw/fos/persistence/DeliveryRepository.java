package com.dpw.fos.persistence;

import com.dpw.fos.config.ConfigUpdate;

import com.dpw.fos.adapter.http.ReceiverClient.Outcome;
import com.dpw.fos.config.FosProperties;
import com.dpw.fos.domain.MessageType;
import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionTemplate;

@Repository
public class DeliveryRepository {
  private final JdbcTemplate db;
  private final TransactionTemplate tx;
  private volatile FosProperties p;

  public DeliveryRepository(JdbcTemplate db, TransactionTemplate tx, FosProperties p) {
    this.db = db;
    this.tx = tx;
    this.p = p;
  }

  public record Work(
      UUID id,
      UUID receipt,
      MessageType type,
      String msgId,
      String payload,
      int attempt,
      long generation,
      UUID owner,
      Instant sourceTime,
      String simulatorMode,
      String simulatorUrl,
      boolean simulatorIdempotency,
      String vehicleId) {
    public Work(
        UUID id,
        UUID receipt,
        MessageType type,
        String msgId,
        String payload,
        int attempt,
        long generation,
        UUID owner,
        Instant sourceTime) {
      this(
          id,
          receipt,
          type,
          msgId,
          payload,
          attempt,
          generation,
          owner,
          sourceTime,
          null,
          null,
          false,
          null);
    }
  }

  public boolean simulatorReady(Work w) {
    if (p.production() || !p.devAuth()) return false;
    return Boolean.TRUE.equals(
        db.queryForObject(
            """
SELECT EXISTS(SELECT 1 FROM vehicle_session WHERE origin=? AND vehicle_id=? AND action='IN' AND event_time>clock_timestamp()-((SELECT session_ttl_seconds FROM operational_policy WHERE id=1)*interval '1 second'))
AND EXISTS(SELECT 1 FROM module_control WHERE name='simulator' AND enabled)
""",
            Boolean.class,
            w.simulatorMode(),
            w.vehicleId()));
  }

  public boolean expiredUnsentDispatch(Work w) {
    if (w.type() != MessageType.VEHICLE_JOB) return false;
    return Boolean.TRUE.equals(
        db.queryForObject(
            """
SELECT i.payload->>'jobState'='DISPATCH'
 AND i.received_at<clock_timestamp()-((SELECT job_wait_seconds FROM operational_policy WHERE id=1)*interval '1 second')
 AND NOT EXISTS(SELECT 1 FROM delivery_attempt a WHERE a.delivery_id=? AND a.destination IS NOT NULL)
FROM message_inbox i WHERE i.receipt_id=?
""",
            Boolean.class,
            w.id(),
            w.receipt()));
  }

  public boolean positionReady(Work w) {
    if (w.type() != MessageType.VEHICLE_JOB || "SIMULATED".equals(w.simulatorMode())) return true;
    return Boolean.TRUE.equals(
        db.queryForObject(
            """
SELECT NOT EXISTS(
  SELECT 1 FROM tos_dispatch_position guard
  LEFT JOIN tos_vehicle_position p ON p.origin='REAL' AND p.vehicle_id=?
  WHERE guard.receipt_id=? AND (p.current_pos IS DISTINCT FROM guard.current_pos
    OR p.event_time IS NULL OR p.event_time > clock_timestamp())
  AND NOT EXISTS(SELECT 1 FROM delivery_attempt WHERE delivery_id=? AND destination IS NOT NULL))
""",
            Boolean.class,
            w.vehicleId(),
            w.receipt(),
            w.id()));
  }

  public boolean sessionReady(Work w) {
    if (w.type() != MessageType.VEHICLE_JOB) return true;
    if (w.simulatorMode() != null) return simulatorReady(w);
    // Cancellation/finish/update commands must reach FMS even after logout.
    return Boolean.TRUE.equals(
        db.queryForObject(
            """
SELECT (i.payload->>'jobState')<>'DISPATCH' OR EXISTS(
 SELECT 1 FROM vehicle_session v WHERE v.origin='REAL' AND v.vehicle_id=i.vehicle_id AND v.action='IN'
 AND v.event_time>clock_timestamp()-((SELECT session_ttl_seconds FROM operational_policy WHERE id=1)*interval '1 second'))
FROM message_inbox i WHERE i.receipt_id=?
""",
            Boolean.class,
            w.receipt()));
  }

  public Optional<Work> claim(String target, UUID owner) {
    return tx.execute(
        s -> {
          // A process dying during HTTP leaves an ambiguous effect. Expired leases always require
          // reconciliation.
          db.update(
              "UPDATE delivery SET"
                  + " state='UNKNOWN',last_outcome='LEASE_EXPIRED',lease_generation=lease_generation+1"
                  + " WHERE target=? AND state='IN_FLIGHT' AND lease_until<clock_timestamp()",
              target);
          var rows =
              db.queryForList(
                  """
SELECT d.delivery_id FROM delivery d WHERE d.target=? AND d.state IN ('PENDING','RETRY_WAIT','WAITING_SESSION') AND d.next_attempt_at<=clock_timestamp()
AND (d.state<>'WAITING_SESSION' OR EXISTS(
 SELECT 1 FROM message_inbox mi LEFT JOIN simulator_dispatch sd USING(receipt_id)
 JOIN vehicle_session vs ON vs.origin=coalesce(sd.mode,'REAL') AND vs.vehicle_id=mi.vehicle_id
 WHERE mi.receipt_id=d.receipt_id AND vs.action='IN'
 AND vs.event_time>clock_timestamp()-((SELECT session_ttl_seconds FROM operational_policy WHERE id=1)*interval '1 second')
 AND (sd.mode IS NULL OR EXISTS(SELECT 1 FROM module_control WHERE name='simulator' AND enabled))))
AND NOT EXISTS(SELECT 1 FROM delivery h WHERE h.stream_key=d.stream_key AND h.sequence<d.sequence AND h.state NOT IN ('DELIVERED','CLOSED'))
ORDER BY d.next_attempt_at,d.delivery_id FOR UPDATE OF d SKIP LOCKED LIMIT 1
""",
                  target);
          if (rows.isEmpty()) return Optional.empty();
          UUID id = (UUID) rows.getFirst().get("delivery_id");
          db.update(
              "UPDATE delivery SET"
                  + " state='IN_FLIGHT',attempt_count=attempt_count+1,lease_owner=?,lease_until=clock_timestamp()+(?"
                  + " * interval '1 millisecond'),lease_generation=lease_generation+1 WHERE"
                  + " delivery_id=?",
              owner,
              p.leaseDuration().toMillis(),
              id);
          return Optional.of(
              db.queryForObject(
                  """
SELECT d.delivery_id,i.receipt_id,i.message_type,i.msg_id,i.raw_payload,d.attempt_count,d.lease_generation,i.source_timestamp,s.mode,s.destination,s.idempotency_confirmed,i.vehicle_id
FROM delivery d JOIN message_inbox i USING(receipt_id) LEFT JOIN simulator_dispatch s USING(receipt_id) WHERE d.delivery_id=?
""",
                  (rs, n) ->
                      new Work(
                          rs.getObject(1, UUID.class),
                          rs.getObject(2, UUID.class),
                          MessageType.valueOf(rs.getString(3)),
                          rs.getString(4),
                          rs.getString(5),
                          rs.getInt(6),
                          rs.getLong(7),
                          owner,
                          rs.getTimestamp(8).toInstant(),
                          rs.getString(9),
                          rs.getString(10),
                          rs.getBoolean(11),
                          rs.getString(12)),
                  id));
        });
  }

  public boolean finish(Work w, Outcome o, long duration) {
    return Boolean.TRUE.equals(
        tx.execute(
            s -> {
              String state = o.state();
              Integer cycleStart =
                  db.queryForObject(
                      "SELECT retry_cycle_start FROM delivery WHERE delivery_id=?",
                      Integer.class,
                      w.id());
              if (state.equals("RETRY_WAIT") && w.attempt() - cycleStart >= p.maxAttempts())
                state = "EXHAUSTED";
              int n =
                  db.update(
                      """
UPDATE delivery SET state=?,last_outcome=?,next_attempt_at=clock_timestamp()+(? * interval '1 millisecond'),
 retry_cycle_start=retry_cycle_start+CASE WHEN ?='WAITING_SESSION' THEN 1 ELSE 0 END,
 lease_owner=null,lease_until=null,completed_at=CASE WHEN ?='DELIVERED' THEN clock_timestamp() ELSE NULL END
WHERE delivery_id=? AND state='IN_FLIGHT' AND lease_owner=? AND lease_generation=? AND lease_until>clock_timestamp()
""",
                      state,
                      o.category(),
                      o.delay().toMillis(),
                      state,
                      state,
                      w.id(),
                      w.owner(),
                      w.generation());
              if (n == 0) return false;
              db.update(
                  "INSERT INTO"
                      + " delivery_attempt(attempt_id,delivery_id,attempt_number,http_code,business_code,duration_ms,outcome,destination,response_body,idempotency_confirmed)"
                      + " VALUES(?,?,?,?,?,?,?,?,?,?)",
                  UUID.randomUUID(),
                  w.id(),
                  w.attempt(),
                  o.httpCode(),
                  o.businessCode(),
                  duration,
                  o.category(),
                  o.destination(),
                  o.responseBody(),
                  o.idempotencyConfirmed());
              return true;
            }));
  }

  @org.springframework.context.event.EventListener
  public void applySettings(ConfigUpdate change) {
    if (change.group().equals("Delivery")) p = change.fos();
  }
}
