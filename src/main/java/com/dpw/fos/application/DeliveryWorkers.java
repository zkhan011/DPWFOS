package com.dpw.fos.application;

import com.dpw.fos.config.ConfigUpdate;

import com.dpw.fos.adapter.http.ReceiverClient;
import com.dpw.fos.adapter.http.ReceiverClient.Outcome;
import com.dpw.fos.config.FosProperties;
import com.dpw.fos.persistence.DeliveryRepository;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.slf4j.*;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class DeliveryWorkers {
  @org.springframework.beans.factory.annotation.Value("${fos.workers.enabled:false}")
  private volatile boolean enabled = true;
  private static final Logger log = LoggerFactory.getLogger(DeliveryWorkers.class);
  private final Map<String, ThreadPoolExecutor> pools = new HashMap<>();
  private final Map<String, Instant> openUntil = new ConcurrentHashMap<>();
  private final Map<String, Integer> failures = new ConcurrentHashMap<>();
  private final DeliveryRepository repo;
  private final ReceiverClient client;
  private volatile FosProperties p;
  private final MeterRegistry metrics;
  private final UUID owner = UUID.randomUUID();

  public DeliveryWorkers(
      DeliveryRepository repo, ReceiverClient client, FosProperties p, MeterRegistry metrics) {
    this.repo = repo;
    this.client = client;
    this.p = p;
    this.metrics = metrics;
    for (String target : List.of("FMS", "TOS"))
      pools.put(
          target,
          new ThreadPoolExecutor(
              p.concurrencyPerTarget(),
              p.concurrencyPerTarget(),
              0,
              TimeUnit.SECONDS,
              new SynchronousQueue<>(),
              new ThreadPoolExecutor.AbortPolicy()));
  }

  @Scheduled(fixedDelayString = "${fos.workers.poll-ms:100}")
  public void tick() {
    if (!enabled) return;
    pools.forEach(
        (target, pool) -> {
          if (Instant.now().isBefore(openUntil.getOrDefault(target, Instant.EPOCH))) return;
          for (int i = 0; i < p.concurrencyPerTarget(); i++)
            try {
              pool.execute(() -> process(target));
            } catch (RejectedExecutionException ignored) {
              break;
            }
        });
  }

  private void process(String target) {
    try {
      repo.claim(target, owner)
          .ifPresent(
              w -> {
                long start = System.nanoTime();
                Outcome o;
                if (repo.expiredUnsentDispatch(w))
                  o = Outcome.of("EXPIRED", "JOB_WAIT_DEADLINE_EXCEEDED");
                else if (w.simulatorMode() != null && !repo.simulatorReady(w))
                  o = Outcome.of("WAITING_SESSION", "SIMULATOR_DISABLED_OR_VEHICLE_LOGGED_OUT");
                else if (!repo.sessionReady(w))
                  o = Outcome.of("WAITING_SESSION", "FRESH_VEHICLE_LOGIN_REQUIRED");
                else if (!repo.positionReady(w))
                  o =
                      new Outcome(
                          "WAITING_SESSION",
                          "MATCHING_POSITION_REQUIRED",
                          null,
                          null,
                          Duration.ofSeconds(5));
                else if (w.type().realtimeStatus()
                    && w.sourceTime().isBefore(Instant.now().minus(p.maxOperationAge())))
                  o = Outcome.of("EXPIRED", "STALE_STATUS");
                else o = client.send(w);
                boolean stored =
                    repo.finish(w, o, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
                metrics
                    .counter("fos.delivery.outcomes", "target", target, "state", o.state())
                    .increment();
                if (o.state().equals("RETRY_WAIT") || o.state().equals("UNKNOWN")) {
                  if (failures.merge(target, 1, Integer::sum) >= 5)
                    openUntil.put(target, Instant.now().plusSeconds(30));
                } else failures.put(target, 0);
                log.info(
                    "delivery receiptId={} target={} attempt={} outcome={} fenced={}",
                    w.receipt(),
                    target,
                    w.attempt(),
                    o.category(),
                    !stored);
              });
    } catch (Exception e) {
      metrics.counter("fos.worker.errors", "target", target).increment();
      log.warn("Worker failure target={} category={}", target, e.getClass().getSimpleName());
    }
  }

  @PreDestroy
  public void close() {
    pools.values().forEach(ExecutorService::shutdown);
    for (var pool : pools.values())
      try {
        if (!pool.awaitTermination(
            p.requestTimeout().plusSeconds(5).toMillis(), TimeUnit.MILLISECONDS))
          pool.shutdownNow();
      } catch (InterruptedException e) {
        pool.shutdownNow();
        Thread.currentThread().interrupt();
      }
  }

  @org.springframework.context.event.EventListener
  public void applySettings(ConfigUpdate change) {
    if (!change.group().equals("Delivery")) return;
    int size = change.fos().concurrencyPerTarget();
    pools.values().forEach(pool -> {
      if (size > pool.getMaximumPoolSize()) pool.setMaximumPoolSize(size);
      pool.setCorePoolSize(size);
      pool.setMaximumPoolSize(size);
    });
    p = change.fos();
    enabled = change.enabled("fos.workers.enabled");
  }
}
