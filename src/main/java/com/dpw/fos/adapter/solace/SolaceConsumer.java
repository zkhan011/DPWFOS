package com.dpw.fos.adapter.solace;

import com.dpw.fos.config.FosProperties;
import com.solacesystems.jcsmp.*;
import jakarta.annotation.*;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

@Component
@EnableConfigurationProperties(SolaceProperties.class)
public class SolaceConsumer {
  private static final Logger log = LoggerFactory.getLogger(SolaceConsumer.class);
  private volatile String phase = "IDLE";
  private final SolaceProperties p;
  private final SolaceIngress ingress;
  private final FosProperties fos;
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

  @PostConstruct
  public void start() {
    if (p.enabled()) worker.execute(() -> runGuarded(this::run));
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

  public String getPhase() {
    return phase;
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
        ingress.accept(
            topic, message.getApplicationMessageId(), message.getRedelivered(), raw, failure);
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
  public void close() {
    stopping = true;
    disconnect();
    worker.shutdownNow();
    try {
      worker.awaitTermination(10, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  public String getState() {
    return state;
  }

  public String getError() {
    return error;
  }

  public Instant getLastMessage() {
    return lastMessage;
  }

  public long getAccepted() {
    return accepted;
  }

  public long getQuarantined() {
    return quarantined;
  }

  public boolean isEnabled() {
    return p.enabled();
  }

  public String getQueue() {
    return p.queue();
  }

  public String getBrokerId() {
    return p.brokerId();
  }

  public List<String> getTopics() {
    return List.of(p.yardTopic(), p.operationTopic(), p.sessionTopic());
  }
}
