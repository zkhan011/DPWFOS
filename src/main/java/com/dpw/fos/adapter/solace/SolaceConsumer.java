package com.dpw.fos.adapter.solace;

import com.dpw.fos.config.FosProperties;
import com.solacesystems.jcsmp.*;
import jakarta.annotation.*;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

@Component
@EnableConfigurationProperties(SolaceProperties.class)
public class SolaceConsumer {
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
    if (p.enabled()) worker.submit(this::run);
  }

  private void run() {
    int failures = 0;
    while (!stopping) {
      try {
        state = "CONNECTING";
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
        session = JCSMPFactory.onlyInstance().createSession(config);
        session.connect();
        var options = new ConsumerFlowProperties();
        options.setEndpoint(JCSMPFactory.onlyInstance().createQueue(p.queue()));
        options.setAckMode(JCSMPProperties.SUPPORTED_MESSAGE_ACK_CLIENT);
        options.setTransportWindowSize(1);
        flow = session.createFlow(null, options);
        flow.start();
        state = "CONNECTED";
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
          error = e.getClass().getSimpleName();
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
