package com.dpw.fos.application;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class DeliveryMaintenance {
  private final JdbcTemplate db;

  public DeliveryMaintenance(JdbcTemplate db) {
    this.db = db;
  }

  @Scheduled(
      initialDelayString = "${fos.recovery.interval-ms:10000}",
      fixedDelayString = "${fos.recovery.interval-ms:10000}")
  public void sweep() {
    // Runs even when workers are disabled or their circuit is open. Never blindly resend a lease.
    db.update(
        "UPDATE delivery SET"
            + " state='UNKNOWN',last_outcome='LEASE_EXPIRED',lease_generation=lease_generation+1,lease_owner=NULL,lease_until=NULL"
            + " WHERE state='IN_FLIGHT' AND lease_until<clock_timestamp()");
    db.update(
        """
UPDATE delivery d SET state='EXPIRED',last_outcome='JOB_WAIT_DEADLINE_EXCEEDED'
FROM message_inbox i WHERE i.receipt_id=d.receipt_id AND i.message_type='VEHICLE_JOB'
AND i.payload->>'jobState'='DISPATCH' AND d.state IN ('PENDING','WAITING_SESSION')
AND NOT EXISTS(SELECT 1 FROM delivery_attempt a WHERE a.delivery_id=d.delivery_id AND a.destination IS NOT NULL)
AND i.received_at<clock_timestamp()-((SELECT job_wait_seconds FROM operational_policy WHERE id=1)*interval '1 second')
""");
  }
}
