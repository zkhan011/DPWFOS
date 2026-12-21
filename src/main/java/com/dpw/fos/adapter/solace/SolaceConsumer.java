package com.dpw.fos.adapter.solace;

import com.dpw.fos.config.FosProperties;
import com.dpw.fos.domain.MessageType;
import com.solacesystems.jcsmp.*;
import jakarta.annotation.*;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

@Component
@EnableConfigurationProperties({SolaceProperties.class, StatusQueueProperties.class})
public class SolaceConsumer {
  private static final Logger log = LoggerFactory.getLogger(SolaceConsumer.class);
  private volatile String phase = "IDLE";
  private volatile List<SolaceConsumer> connections;
  private MessageType bindingType;
  private volatile SolaceProperties p;
  private final SolaceIngress ingress;
  private volatile FosProperties fos;
  private final ExecutorService worker =
      Executors.newSingleThreadExecutor(
          r -> {
            var t = new Thread(r, "fos-solace-consumer");
            t.setDaemon(true);
            return t;
          });
  private volatile boolean stopping;
  private volatile String state = "DISABLED", error = "";
  private volatile Instant lastMessage;
  private volatile long accepted, quarantined;
  private volatile JCSMPSession session;
  private volatile FlowReceiver flow;

  public SolaceConsumer(
      SolaceProperties p, SolaceIngress ingress, FosProperties fos, Environment env) {
    this.p = p;
    this.ingress = ingress;
    this.fos = fos;
    p.validate(fos.production(), Arrays.asList(env.getActiveProfiles()).contains("local"));
  }

  @Autowired
  public SolaceConsumer(
      SolaceProperties p,
      SolaceIngress ingress,
      FosProperties fos,
      Environment env,
      StatusQueueProperties queues) {
    this(p, ingress, fos, env);
    if (!p.enabled()) return;
    connections = new ArrayList<>();
    var bindings = queues.bindings();
    if (queues.legacyEnabled() && bindings.containsKey(p.queue()))
      throw new IllegalStateException("Legacy and status queue names must be distinct");
    bindings.forEach(
        (queue, type) -> {
          var configured =
              new SolaceProperties(
                  p.enabled(),
                  p.host(),
                  p.vpn(),
                  p.username(),
                  p.password(),
                  queue,
                  p.brokerId(),
                  p.yardTopic(),
                  p.operationTopic(),
                  p.sessionTopic(),
                  p.trustStore(),
                  p.trustStorePassword());
          var child = new SolaceConsumer(configured, ingress, fos, env);
          child.bindingType = type;
          connections.add(child);
        });
    if (queues.legacyEnabled()) connections.add(new SolaceConsumer(p, ingress, fos, env));
    if (connections.isEmpty())
      throw new IllegalStateException("Enable at least one Solace queue group");
  }

  @org.springframework.context.event.EventListener
  public synchronized void applySettings(com.dpw.fos.config.ConfigUpdate change) {
    if (change.group().equals("Delivery")) {
      fos = change.fos();
      if (connections != null) connections.forEach(c -> c.fos = fos);
    }
    if (!change.group().equals("Solace")) return;
    var next = new SolaceConsumer(change.solace(), ingress, change.fos(), change.environment(), change.queues());
    if (connections != null) connections.forEach(SolaceConsumer::close);
    ingress.useBroker(change.solace());
    p = change.solace();
    connections = next.connections;
    if (connections != null) connections.forEach(SolaceConsumer::start);
  }

  public synchronized List<SolaceConsumer> getConnections() {
    return connections == null ? List.of(this) : List.copyOf(connections);
  }

  public String getContract() {
    return bindingType == null ? "Legacy topic routing" : bindingType.name();
  }

  @PostConstruct
  public void start() {
    if (connections != null) connections.forEach(SolaceConsumer::start);
    else if (p.enabled()) worker.execute(() -> runGuarded(this::run));
  }

  // LinkageError is not an Exception. ExecutorService.submit used to hide it in an unread Future.
  void runGuarded(Runnable task) {
    try {
      task.run();
    } catch (LinkageError e) {
      state = "FAILED";
      error =
          e.getClass().getSimpleName()
              + ": incompatible Java dependencies; rebuild the application";
      log.error("Solace consumer failed during {}: incompatible runtime dependencies", phase, e);
    }
  }

  public synchronized String getPhase() {
    return connections == null ? phase : "MULTIPLE_QUEUES";
  }

  private void run() {
    int failures = 0;
    while (!stopping) {
      try {
        state = "CONNECTING";
        phase = "CONFIGURING_TLS";
        log.info("Solace connection attempt: configuring client and TLS");
        var config = new JCSMPProperties();
        config.setProperty(JCSMPProperties.HOST, p.host());
        config.setProperty(JCSMPProperties.VPN_NAME, p.vpn());
        config.setProperty(JCSMPProperties.USERNAME, p.username());
        config.setProperty(JCSMPProperties.PASSWORD, p.password());
        config.setProperty(JCSMPProperties.SSL_VALIDATE_CERTIFICATE, true);
        config.setProperty(JCSMPProperties.SSL_VALIDATE_CERTIFICATE_HOST, true);
        if (!p.trustStore().isBlank()) {
          config.setProperty(JCSMPProperties.SSL_TRUST_STORE, p.trustStore());
          config.setProperty(JCSMPProperties.SSL_TRUST_STORE_PASSWORD, p.trustStorePassword());
        }
        var channel = new JCSMPChannelProperties();
        channel.setConnectTimeoutInMillis(5000);
        channel.setConnectRetries(0);
        channel.setReconnectRetries(0);
        config.setProperty(JCSMPProperties.CLIENT_CHANNEL_PROPERTIES, channel);
        phase = "CREATING_SESSION";
        session = JCSMPFactory.onlyInstance().createSession(config);
        phase = "CONNECTING_BROKER";
        log.info("Solace phase: {}", phase);
        session.connect();
        phase = "BINDING_QUEUE";
        log.info("Solace phase: {}", phase);
        var options = new ConsumerFlowProperties();
        options.setEndpoint(JCSMPFactory.onlyInstance().createQueue(p.queue()));
        options.setAckMode(JCSMPProperties.SUPPORTED_MESSAGE_ACK_CLIENT);
        options.setTransportWindowSize(1);
        flow = session.createFlow(null, options);
        flow.start();
        phase = "RECEIVING";
        state = "CONNECTED";
        log.info("Solace queue consumer connected");
        error = "";
        while (!stopping) {
          BytesXMLMessage message = flow.receive(1000);
          if (message == null) continue;
          process(message);
          failures = 0;
          lastMessage = Instant.now();
        }
      } catch (Exception e) {
        if (!stopping) {
          state = "RECONNECTING";
          error = phase + ": " + e.getClass().getSimpleName();
          // Do not log exception messages here: processing errors can contain event payloads.
          log.warn("Solace retry after failure during {} ({})", phase, e.getClass().getName());
        }
      } finally {
        disconnect();
      }
      if (!stopping)
        try {
          Thread.sleep(Math.min(30000, 1000L << Math.min(5, failures++)));
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          break;
        }
    }
    state = "STOPPED";
  }

  // Deliberately synchronous: only one unacknowledged business transaction is processed at a time.
  void process(BytesXMLMessage message) {
    byte[] raw;
    String failure = null;
    if (message instanceof TextMessage text)
      raw = text.getText() == null ? new byte[0] : text.getText().getBytes(StandardCharsets.UTF_8);
    else if (message instanceof BytesMessage bytes)
      raw = bytes.getData() == null ? new byte[0] : bytes.getData();
    else {
      raw = new byte[0];
      failure = "UNSUPPORTED_MESSAGE_BODY";
    }
    if (raw.length > fos.maxBytes()) failure = "PAYLOAD_TOO_LARGE";
    String topic = message.getDestination() == null ? "" : message.getDestination().getName();
    String result =
        bindingType == null
            ? ingress.accept(
                topic, message.getApplicationMessageId(), message.getRedelivered(), raw, failure)
            : ingress.acceptBound(
                p.queue(),
                bindingType,
                topic,
                message.getApplicationMessageId(),
                message.getRedelivered(),
                raw,
                failure);
    message.ackMessage(); // Only after the inbox/quarantine and log transaction commits.
    if ("ACCEPTED".equals(result)) accepted++;
    else quarantined++;
  }

  private void disconnect() {
    var f = flow;
    flow = null;
    if (f != null)
      try {
        f.close();
      } catch (Exception ignored) {
      }
    var s = session;
    session = null;
    if (s != null)
      try {
        s.closeSession();
      } catch (Exception ignored) {
      }
  }

  @PreDestroy
  public synchronized void close() {
    if (connections != null) connections.forEach(SolaceConsumer::close);
    stopping = true;
    disconnect();
    worker.shutdownNow();
    try {
      worker.awaitTermination(10, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  public synchronized String getState() {
    if (connections == null) return state;
    if (connections.stream().anyMatch(c -> c.getState().equals("FAILED"))) return "FAILED";
    if (connections.stream().allMatch(c -> c.getState().equals("CONNECTED"))) return "CONNECTED";
    if (connections.stream().anyMatch(c -> c.getState().equals("CONNECTED"))) return "DEGRADED";
    return connections.getFirst().getState();
  }

  public synchronized String getError() {
    return connections == null
        ? error
        : connections.stream()
            .filter(c -> !c.getError().isBlank())
            .map(c -> c.getQueue() + ": " + c.getError())
            .collect(java.util.stream.Collectors.joining("; "));
  }

  public synchronized Instant getLastMessage() {
    return connections == null
        ? lastMessage
        : connections.stream()
            .map(SolaceConsumer::getLastMessage)
            .filter(Objects::nonNull)
            .max(Comparator.naturalOrder())
            .orElse(null);
  }

  public synchronized long getAccepted() {
    return connections == null
        ? accepted
        : connections.stream().mapToLong(SolaceConsumer::getAccepted).sum();
  }

  public synchronized long getQuarantined() {
    return connections == null
        ? quarantined
        : connections.stream().mapToLong(SolaceConsumer::getQuarantined).sum();
  }

  public boolean isEnabled() {
    return p.enabled();
  }

  public synchronized String getQueue() {
    return connections == null
        ? p.queue()
        : connections.stream()
            .map(SolaceConsumer::getQueue)
            .collect(java.util.stream.Collectors.joining(", "));
  }

  public String getBrokerId() {
    return p.brokerId();
  }

  public List<String> getTopics() {
    return List.of(p.yardTopic(), p.operationTopic(), p.sessionTopic());
  }
}
