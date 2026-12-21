package com.dpw.fos.config;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.*;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.*;

/** Operational overrides loaded before Spring creates clients and conditional beans. */
public final class ConsoleSettings implements EnvironmentPostProcessor, Ordered {
  public static final String SOURCE = "fosConsoleSettings";
  public static final Map<String, List<String>> GROUPS = new LinkedHashMap<>();
  public static final Set<String> BOOLEANS =
      Set.of(
          "fos.tos.enabled",
          "fos.tos.recap-load-pickup",
          "fos.tos.dispatch-enabled",
          "fos.tos.unpaged-confirmed",
          "fos.tos.cancellation-approved",
          "fos.kafka.enabled",
          "fos.solace.enabled",
          "fos.solace.status-queues.enabled",
          "fos.solace.status-queues.legacy-enabled",
          "fos.simulator.available",
          "fos.uitv.available",
          "fos.uitv.tls",
          "fos.workers.enabled",
          "fos.retention.enabled");
  public static final Set<String> MAPS =
      Set.of(
          "fos.tos.twin-flags",
          "fos.tos.vehicle-positions",
          "fos.tos.pools",
          "fos.tos.destinations",
          "fos.tos.locations");
  public static final ObjectMapper JSON =
      new ObjectMapper()
          .enable(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

  static {
    group(
        "TOS processing",
        "fos.tos.",
        "enabled dispatch-enabled connect-seconds response-seconds concurrency batch-size max-uri"
            + " max-bytes lease-seconds max-backoff-seconds fresh-seconds unpaged-confirmed"
            + " page-parameter pages-pointer max-pages");
    group(
        "TOS mapping",
        "fos.tos.",
        "recap-load-pickup assignment-field revision-field priority-field cone-plan yard-grammar version twin-flags"
            + " vehicle-positions pools destinations locations recognised-stages"
            + " active-crane-statuses cancellation-statuses cancellation-approved"
            + " completion-statuses operational-updates");
    group("Kafka", "fos.kafka.", "enabled cluster-id yard-topic operation-topic");
    group(
        "Kafka",
        "spring.kafka.",
        "bootstrap-servers consumer.group-id consumer.max-poll-records listener.concurrency");
    group(
        "Solace",
        "fos.solace.",
        "enabled host vpn username queue broker-id yard-topic operation-topic session-topic"
            + " status-queues.enabled status-queues.legacy-enabled status-queues.vehicle"
            + " status-queues.operation status-queues.crane");
    group(
        "Simulator",
        "fos.simulator.",
        "available port api-base-url tos-user fms-user real-fms-allowed-hosts");
    group(
        "UITV",
        "fos.uitv.",
        "available host port username virtual-host tls input-queue output-exchange routing-key"
            + " default-vehicle-type default-equipment-type default-fuel-type low-fuel-threshold"
            + " low-battery-threshold max-bytes confirm-timeout-ms");
    group(
        "Delivery",
        "fos.",
        "workers.enabled max-bytes max-identifier max-operator-name max-operation-age"
            + " max-future-skew lease-duration request-timeout max-attempts concurrency-per-target"
            + " operations-log.payload-retention-days retention.enabled");
  }

  private static void group(String title, String prefix, String keys) {
    var entries = GROUPS.computeIfAbsent(title, k -> new ArrayList<>());
    for (String key : keys.split(" ")) entries.add(prefix + key);
  }

  public static Path file(Environment env) {
    return Path.of(env.getProperty("fos.console.settings-file", "config/fos-console.json"))
        .toAbsolutePath()
        .normalize();
  }

  public record Saved(Map<String, String> values, String revision) {}

  public static Saved read(Path file) throws IOException {
    byte[] bytes = Files.notExists(file) ? new byte[0] : Files.readAllBytes(file);
    if (bytes.length > 256 * 1024) throw new IOException("Console settings too large");
    Map<String, String> values =
        bytes.length == 0
            ? Map.of()
            : JSON.readValue(bytes, new TypeReference<TreeMap<String, String>>() {});
    return new Saved(values, revision(bytes));
  }

  private static String revision(byte[] bytes) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException ex) {
      throw new IllegalStateException(ex);
    }
  }

  public static MapPropertySource source(Map<String, String> values) throws IOException {
    Map<String, Object> result = new LinkedHashMap<>();
    for (var entry : values.entrySet()) {
      String key = entry.getKey(), value = entry.getValue();
      if (GROUPS.values().stream().noneMatch(group -> group.contains(key))
          || value == null
          || value.length() > 32768
          || value.contains("${")
          || value.contains("#{")) throw new IllegalArgumentException("Invalid console setting");
      if (MAPS.contains(key)) {
        var map = new LinkedHashMap<String,String>();
        var object = JSON.readTree(value);
        if (!object.isObject()) throw new IllegalArgumentException("Expected a mapping object");
        for (var field : object.properties()) {
          var node = field.getValue();
          if (node.isObject() && key.equals("fos.tos.locations")) map.put(field.getKey(), node.toString());
          else if (node.isValueNode() && !node.isNull()) map.put(field.getKey(), node.asText());
          else throw new IllegalArgumentException("Invalid mapping value");
        }
        for (var item : map.entrySet()) {
          if (!item.getKey().matches("[A-Za-z0-9_-]{1,128}")
              || item.getValue() == null
              || item.getValue().contains("${")
              || item.getValue().contains("#{"))
            throw new IllegalArgumentException("Invalid mapping entry");
          result.put(key + "[" + item.getKey() + "]", item.getValue());
        }
      } else result.put(key, value);
    }
    return new MapPropertySource(SOURCE, result);
  }

  @Override
  public int getOrder() {
    return Ordered.LOWEST_PRECEDENCE;
  }

  @Override
  public void postProcessEnvironment(ConfigurableEnvironment env, SpringApplication app) {
    try {
      install(env, source(read(file(env)).values()));
    } catch (IOException ex) {
      throw new IllegalStateException("Cannot load FOS console settings", ex);
    }
  }

  public static void install(ConfigurableEnvironment env, MapPropertySource source) {
    var sources = env.getPropertySources();
    if (sources.contains(SOURCE)) {
      sources.replace(SOURCE, source);
      return;
    }
    if (sources.contains("commandLineArgs")) sources.addAfter("commandLineArgs", source);
    else sources.addFirst(source);
  }

  public static synchronized String save(Path file, String expected, Map<String, String> values)
      throws IOException {
    Files.createDirectories(file.getParent());
    try (var channel =
            FileChannel.open(
                file.resolveSibling(file.getFileName() + ".lock"),
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE);
        var lock = channel.lock()) {
      if (!read(file).revision().equals(expected)) throw new ConcurrentModificationException();
      byte[] bytes = JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(values);
      if (bytes.length > 256 * 1024) throw new IllegalArgumentException("Settings exceed 256 KB");
      Path temp = Files.createTempFile(file.getParent(), ".fos-console-", ".tmp");
      try {
        Files.write(temp, bytes);
        Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        return revision(bytes);
      } finally {
        Files.deleteIfExists(temp);
      }
    }
  }
}
