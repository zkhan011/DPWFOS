package com.dpw.fos.admin;

import com.dpw.fos.config.ConfigUpdate;

import com.dpw.fos.config.FosProperties;
import com.dpw.fos.domain.FosException;
import com.dpw.fos.domain.MessageType;
import com.dpw.fos.persistence.InboxRepository;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class RecoveryOperations {
  private final JdbcTemplate db;
  private final TransactionTemplate tx;
  private final InboxRepository inbox;
  private volatile FosProperties p;

  public RecoveryOperations(
      JdbcTemplate db, TransactionTemplate tx, InboxRepository inbox, FosProperties p) {
    this.db = db;
    this.tx = tx;
    this.inbox = inbox;
    this.p = p;
  }

  public Map<String, Object> policy() {
    return db.queryForMap("SELECT * FROM operational_policy WHERE id=1");
  }

  public void policy(
      int sessionMinutes, int waitMinutes, long revision, String actor, String reason) {
    reason(reason);
    if (sessionMinutes < 5 || sessionMinutes > 4320 || waitMinutes < 5 || waitMinutes > 10080)
      throw new FosException(400, "INVALID_POLICY_LIMIT");
    tx.executeWithoutResult(
        s -> {
          if (db.update(
                  "UPDATE operational_policy SET"
                      + " session_ttl_seconds=?,job_wait_seconds=?,revision=revision+1,updated_by=?,updated_at=clock_timestamp()"
                      + " WHERE id=1 AND revision=?",
                  sessionMinutes * 60,
                  waitMinutes * 60,
                  actor,
                  revision)
              != 1) throw new FosException(409, "SETTINGS_CHANGED_REFRESH");
          inbox.audit(
              actor,
              "RECOVERY_POLICY",
              null,
              "sessionMinutes=" + sessionMinutes + ",waitMinutes=" + waitMinutes + ": " + reason,
              "OK");
        });
  }

  public Map<String, Object> summary() {
    return db.queryForMap(
        """
SELECT count(*) FILTER(WHERE state='DELIVERED') AS delivered,
 count(*) FILTER(WHERE state IN ('PENDING','RETRY_WAIT','IN_FLIGHT')) AS queued,
 count(*) FILTER(WHERE state='WAITING_SESSION') AS waiting,
 count(*) FILTER(WHERE state IN ('UNKNOWN','REMOTE_ACCEPTED','EXHAUSTED','BUSINESS_REJECTED','QUARANTINED','EXPIRED')) AS review
FROM delivery
""");
  }

  public List<Map<String, Object>> sessions() {
    return db.queryForList(
        """
SELECT origin,vehicle_id,user_name,action,event_time,
CASE WHEN action='OUT' THEN 'Logged out' WHEN event_time<=clock_timestamp()-((SELECT session_ttl_seconds FROM operational_policy WHERE id=1)*interval '1 second') THEN 'Session expired' ELSE 'Logged in' END AS status
FROM vehicle_session ORDER BY received_at DESC LIMIT 100
""");
  }

  public List<Map<String, Object>> attention() {
    return db.queryForList(
        """
SELECT i.receipt_id,i.msg_id,i.vehicle_id,d.state,d.last_outcome,d.next_attempt_at,i.received_at,
 (SELECT h.receipt_id FROM delivery h WHERE h.stream_key=d.stream_key AND h.sequence<d.sequence AND h.state NOT IN ('DELIVERED','CLOSED') ORDER BY h.sequence LIMIT 1) AS blocked_by
FROM delivery d JOIN message_inbox i USING(receipt_id) WHERE d.state NOT IN ('DELIVERED','CLOSED')
ORDER BY i.received_at LIMIT 100
""");
  }

  public void act(
      UUID id, UUID token, String action, String reason, boolean verified, String actor) {
    reason(reason);
    if (!Set.of("WAKE", "RETRY", "CONFIRM_DELIVERED", "CONFIRM_NOT_PROCESSED", "CLOSE")
        .contains(action)) throw new FosException(400, "INVALID_RECOVERY_ACTION");
    tx.executeWithoutResult(
        s -> {
          db.queryForObject(
              "SELECT pg_advisory_xact_lock(hashtextextended(?,0)) IS NULL",
              Boolean.class,
              "recovery:" + token);
          var prior =
              db.queryForList("SELECT * FROM recovery_request WHERE request_token=?", token);
          if (!prior.isEmpty()) {
            var old = prior.getFirst();
            if (!id.equals(old.get("receipt_id"))
                || !actor.equals(old.get("actor"))
                || !action.equals(old.get("action"))
                || !reason.equals(old.get("reason")))
              throw new FosException(409, "RECOVERY_TOKEN_CONFLICT");
            return;
          }
          var rows =
              db.queryForList(
                  """
SELECT d.*,i.message_type,i.raw_payload,i.source_timestamp,
 (d.next_attempt_at>clock_timestamp()) AS backoff_active,
 (i.source_timestamp<clock_timestamp()-(? * interval '1 millisecond')) AS stale_operation
FROM delivery d JOIN message_inbox i USING(receipt_id) WHERE d.receipt_id=? FOR UPDATE OF d
""",
                  p.maxOperationAge().toMillis(),
                  id);
          if (rows.isEmpty()) throw new FosException(404, "NOT_FOUND");
          var row = rows.getFirst();
          String state = (String) row.get("state");
          if (Set.of("DELIVERED", "CLOSED", "IN_FLIGHT").contains(state))
            throw new FosException(409, "DELIVERY_NOT_RECOVERABLE");
          String next = "PENDING";
          switch (action) {
            case "WAKE" -> {
              if (!Set.of("PENDING", "RETRY_WAIT").contains(state))
                throw new FosException(409, "NOT_AUTOMATICALLY_RETRYABLE");
              if ("RETRY_WAIT".equals(state) && Boolean.TRUE.equals(row.get("backoff_active")))
                throw new FosException(409, "RETRY_BACKOFF_ACTIVE");
            }
            case "RETRY" -> {
              if (!Set.of("EXHAUSTED", "BUSINESS_REJECTED", "QUARANTINED").contains(state))
                throw new FosException(409, "RECONCILIATION_REQUIRED");
            }
            case "CONFIRM_NOT_PROCESSED" -> {
              if (!verified || !Set.of("UNKNOWN", "REMOTE_ACCEPTED", "EXHAUSTED").contains(state))
                throw new FosException(409, "RECEIVER_EVIDENCE_REQUIRED");
            }
            case "CONFIRM_DELIVERED" -> {
              if (!verified
                  || !Set.of("UNKNOWN", "REMOTE_ACCEPTED", "EXHAUSTED", "BUSINESS_REJECTED")
                      .contains(state)) throw new FosException(409, "RECEIVER_EVIDENCE_REQUIRED");
              next = "DELIVERED";
            }
            case "CLOSE" -> {
              if (!verified) throw new FosException(409, "RECEIVER_EVIDENCE_REQUIRED");
              next = "CLOSED";
            }
          }
          if (next.equals("PENDING")) {
            if (row.get("raw_payload") == null) throw new FosException(409, "PAYLOAD_NOT_RETAINED");
            if (MessageType.valueOf((String) row.get("message_type")).realtimeStatus()
                && Boolean.TRUE.equals(row.get("stale_operation")))
              throw new FosException(409, "STALE_OPERATION_CANNOT_RESEND");
          }
          db.update(
              "INSERT INTO recovery_request(request_token,receipt_id,actor,action,reason)"
                  + " VALUES(?,?,?,?,?)",
              token,
              id,
              actor,
              action,
              reason);
          db.update(
              """
UPDATE delivery SET state=?,last_outcome=?,next_attempt_at=clock_timestamp(),
 retry_cycle_start=CASE WHEN ? THEN attempt_count ELSE retry_cycle_start END,
 completed_at=CASE WHEN ?='DELIVERED' THEN clock_timestamp() ELSE completed_at END WHERE receipt_id=?
""",
              next,
              "MANUAL_" + action,
              !action.equals("WAKE"),
              next,
              id);
          inbox.audit(actor, "RECOVERY_" + action, id, reason, next);
        });
  }

  private void reason(String reason) {
    if (reason == null || reason.trim().length() < 8 || reason.length() > 1024)
      throw new FosException(400, "RECOVERY_REASON_REQUIRED");
  }

  @org.springframework.context.event.EventListener
  public void applySettings(ConfigUpdate change) {
    if (change.group().equals("Delivery")) p = change.fos();
  }
}
