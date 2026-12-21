package com.dpw.fos.tos;

import com.dpw.fos.config.ConfigUpdate;

import com.dpw.fos.domain.FosException;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
class TosPoller {
  private final JdbcTemplate db;
  private volatile TosRules rules;
  private final TransactionTemplate tx;
  private final RecapClient client;
  private final JobIngestion jobs;

  TosPoller(
      JdbcTemplate db,
      TosRules rules,
      TransactionTemplate tx,
      RecapClient client,
      JobIngestion jobs) {
    this.db = db;
    this.rules = rules;
    this.tx = tx;
    this.client = client;
    this.jobs = jobs;
  }

  List<String> vehicles() {
    return db.queryForList(
        """
SELECT vehicle_id FROM vehicle_session WHERE origin='REAL' AND action='IN'
AND event_time>now()-((SELECT session_ttl_seconds FROM operational_policy WHERE id=1)*interval '1 second')
ORDER BY vehicle_id
""",
        String.class);
  }

  // Recap I/O must not monopolise Spring's shared scheduler or delay delivery workers.
  private final java.util.concurrent.ExecutorService cycles =
      new java.util.concurrent.ThreadPoolExecutor(
          0,
          1,
          30,
          java.util.concurrent.TimeUnit.SECONDS,
          new java.util.concurrent.SynchronousQueue<>(),
          Thread.ofVirtual().name("tos-poll-", 0).factory(),
          new java.util.concurrent.ThreadPoolExecutor.DiscardPolicy());

  @jakarta.annotation.PreDestroy
  void stop() {
    cycles.shutdownNow();
  }

  @Scheduled(fixedDelay = 1000, initialDelayString = "${fos.tos.initial-delay-ms:10000}")
  public void scheduled() {
    if (rules.enabled()) cycles.execute(() -> cycle(false, false));
  }

  List<JobIngestion.Result> cycle(boolean manual, boolean preview) {
    return report(manual, preview).results();
  }

  record PollReport(int vehiclesQueried, int rowsReceived, List<JobIngestion.Result> results) {}

  PollReport report(boolean manual, boolean preview) {
    var lock = ConfigUpdate.RULES.readLock();
    lock.lock();
    try {
      return runCycle(manual, preview);
    } finally {
      lock.unlock();
    }
  }

  private PollReport runCycle(boolean manual, boolean preview) {
    if (!rules.enabled()) throw new FosException(409, "TOS_ADAPTER_DISABLED");
    UUID owner = UUID.randomUUID();
    if (manual
        && !Boolean.TRUE.equals(
            db.queryForObject("SELECT adapter_enabled FROM tos_control WHERE id=1", Boolean.class)))
      throw new FosException(409, "TOS_ADAPTER_DISABLED");
    if (!preview
        && db.update(
                """
UPDATE tos_control SET owner=?,lease_until=clock_timestamp()+(?*interval '1 second'),last_attempt=clock_timestamp()
WHERE id=1 AND adapter_enabled AND (owner IS NULL OR lease_until<=clock_timestamp())
AND (? OR (scheduler_enabled AND next_poll<=clock_timestamp()))
""",
                owner,
                rules.leaseSeconds(),
                manual)
            == 0) {
      if (manual) throw new FosException(409, "TOS_CYCLE_BUSY");
      return new PollReport(0, 0, List.of());
    }
    try {
      var eligible = vehicles();
      var ids = eligible.stream().filter(RecapClient::validId).toList();
      List<JsonNode> rows = client.fetch(ids);
      var invalid = eligible.stream().filter(v -> !RecapClient.validId(v)).toList();
      if (preview)
        return new PollReport(
            ids.size(), rows.size(), jobs.process(rows, JobIngestion.Route.poll(), true));
      return tx.execute(
          s -> {
            if (db.queryForList(
                    "SELECT id FROM tos_control WHERE owner=? AND lease_until>clock_timestamp() FOR"
                        + " UPDATE",
                    owner)
                .isEmpty()) throw new FosException(409, "TOS_LEASE_LOST");
            var outcomes = jobs.process(rows, JobIngestion.Route.poll(), false);
            var counts =
                outcomes.stream()
                    .collect(
                        Collectors.groupingBy(JobIngestion.Result::status, Collectors.counting()));
            long queued = counts.getOrDefault("QUEUED", 0L);
            String summary =
                "Returned "
                    + rows.size()
                    + " · unchanged "
                    + counts.getOrDefault("UNCHANGED", 0L)
                    + " · mapped "
                    + (queued + counts.getOrDefault("INPROGRESS", 0L))
                    + " · queued "
                    + queued
                    + " · held "
                    + counts.getOrDefault("HOLD_FOR_REVIEW", 0L)
                    + " · rejected IDs "
                    + invalid.size();
            if (db.update(
                    """
UPDATE tos_control SET owner=null,lease_until=null,failures=0,last_success=clock_timestamp(),
next_poll=clock_timestamp()+interval_seconds*interval '1 second',result=?
WHERE owner=? AND lease_until>clock_timestamp()
""",
                    summary,
                    owner)
                != 1) throw new FosException(409, "TOS_LEASE_LOST");
            return new PollReport(ids.size(), rows.size(), outcomes);
          });
    } catch (RuntimeException e) {
      if (!preview)
        db.update(
            """
UPDATE tos_control SET owner=null,lease_until=null,failures=least(failures+1,20),result=?,
next_poll=clock_timestamp()+least(?,greatest(?::bigint,interval_seconds*power(2,least(failures,16))))*interval '1 second'
WHERE owner=? AND lease_until>clock_timestamp()
""",
            e instanceof FosException f ? f.code : "CYCLE_FAILED",
            rules.maxBackoffSeconds(),
            e instanceof RecapClient.RateLimited rate ? rate.seconds : 0L,
            owner);
      if (manual || preview) throw e;
      return new PollReport(0, 0, List.of());
    }
  }

  @org.springframework.context.event.EventListener
  public void applySettings(ConfigUpdate change) {
    if (change.isTos()) rules = change.tos();
  }
}
