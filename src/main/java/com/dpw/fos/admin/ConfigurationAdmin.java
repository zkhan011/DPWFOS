package com.dpw.fos.admin;

import com.dpw.fos.adapter.solace.*;
import com.dpw.fos.config.*;
import com.dpw.fos.simulator.SimulatorProperties;
import com.dpw.fos.tos.TosRules;
import com.dpw.fos.uitv.UitvProperties;
import java.io.IOException;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.bind.*;
import org.springframework.core.env.*;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

@Controller
@RequestMapping("/admin/configuration")
@ConditionalOnProperty(name = "fos.admin.enabled", havingValue = "true")
@PreAuthorize("hasRole('ADMIN')")
public class ConfigurationAdmin {
  private final ConfigurableEnvironment env;

  private final org.springframework.context.ApplicationEventPublisher publisher;

  public ConfigurationAdmin(ConfigurableEnvironment env,
      org.springframework.context.ApplicationEventPublisher publisher) {
    this.publisher = publisher;
    this.env = env;
  }

  @GetMapping
  public String page(Model model) throws IOException {
    var saved = ConsoleSettings.read(ConsoleSettings.file(env));
    Map<String, String> active = new LinkedHashMap<>();
    var binder = Binder.get(env);
    for (var group : ConsoleSettings.GROUPS.values())
      for (String key : group) {
        if (ConsoleSettings.MAPS.contains(key)) {
          var map = binder.bind(key, Bindable.mapOf(String.class, String.class)).orElse(Map.of());
          active.put(key, ConsoleSettings.JSON.writeValueAsString(map));
        } else active.put(key, env.getProperty(key, ""));
      }
    var bound = binder.bindOrCreate("fos.tos", TosRules.class);
    for (var component : TosRules.class.getRecordComponents()) {
      String key = "fos.tos." + component.getName().replaceAll("([A-Z])", "-$1").toLowerCase(Locale.ROOT);
      if (!"".equals(active.get(key))) continue;
      try {
        var value = component.getAccessor().invoke(bound);
        if (value != null) active.put(key, value.toString());
      } catch (ReflectiveOperationException ex) {
        throw new IllegalStateException(ex);
      }
    }
    var help = new Properties();
    try (var in = getClass().getResourceAsStream("/console-help.properties")) {
      help.load(new java.io.InputStreamReader(in, java.nio.charset.StandardCharsets.UTF_8));
    }
    Map<String,String> labels = new HashMap<>();
    for (String key : active.keySet()) {
      String label = key.replaceFirst("^(fos[.](tos|kafka|solace|simulator|uitv)|spring[.]kafka|fos)[.]", "")
          .replace("-", " ").replace(".", " ").replace("uri", "URL").replace("tls", "TLS")
          .replace("api base url", "API base URL").replace("vpn", "VPN");
      labels.put(key, Character.toUpperCase(label.charAt(0)) + label.substring(1));
    }
    labels.put("fos.tos.recap-load-pickup", "Approve single LOAD pickup rule");
    labels.put("fos.tos.yard-grammar", "Yard address pattern");
    labels.put("fos.tos.pools", "Crane to work pool");
    labels.put("fos.tos.vehicle-positions", "Container slots on the truck");
    labels.put("fos.tos.locations", "Vehicle origin locations");
    labels.put("fos.tos.pages-pointer", "Page count pointer");
    labels.put("fos.tos.enabled", "Enable real TOS queries");
    labels.put("fos.tos.dispatch-enabled", "Allow real job dispatch");
    model.addAttribute("labels", labels);
    model.addAttribute("help", help);
    model.addAttribute("section", "configuration");
    model.addAttribute("groups", ConsoleSettings.GROUPS);
    model.addAttribute("booleanKeys", ConsoleSettings.BOOLEANS);
    model.addAttribute("mappingKeys", ConsoleSettings.MAPS);
    model.addAttribute("active", active);
    model.addAttribute("saved", saved.values());
    model.addAttribute("revision", saved.revision());
    return "configuration";
  }

  @PostMapping
  public synchronized String save(
      @RequestParam String group,
      @RequestParam String revision,
      @RequestParam Map<String, String> form,
      java.security.Principal actor,
      RedirectAttributes flash) {
    var keys = ConsoleSettings.GROUPS.get(group);
    try {
      if (keys == null) throw new IllegalArgumentException();
      var file = ConsoleSettings.file(env);
      var saved = ConsoleSettings.read(file);
      var values = new TreeMap<>(saved.values());
      for (String key : keys) {
        String value = Objects.requireNonNull(form.get(key)).strip();
        if (value.isEmpty()) values.remove(key);
        else values.put(key, value);
      }
      var next = validate(group, values);
      var before = snapshot(group, env);
      var oldSource = (MapPropertySource) env.getPropertySources().get(ConsoleSettings.SOURCE);
      var source = ConsoleSettings.source(values);
      var lock = ConfigUpdate.RULES.writeLock();
      lock.lock();
      try {
        String appliedRevision = ConsoleSettings.save(file, revision, values);
        try {
          ConsoleSettings.install(env, source);
          publisher.publishEvent(next);
        } catch (RuntimeException failed) {
          ConsoleSettings.install(env, oldSource == null ? ConsoleSettings.source(Map.of()) : oldSource);
          try {
            ConsoleSettings.save(file, appliedRevision, saved.values());
          } finally {
            publisher.publishEvent(before);
          }
          flash.addFlashAttribute("notice", group + " could not be activated. Previous settings restored. Check the service log.");
          org.slf4j.LoggerFactory.getLogger(ConfigurationAdmin.class)
              .warn("Could not apply {} settings ({})", group, failed.getClass().getSimpleName());
          return "redirect:/admin/configuration";
        }
      } finally {
        lock.unlock();
      }
      org.slf4j.LoggerFactory.getLogger(ConfigurationAdmin.class)
          .info("Console configuration group {} saved by {}", group, actor.getName());
      flash.addFlashAttribute("notice", group + " settings applied on this server." +
          (Set.of("Kafka","Solace","UITV").contains(group) ? " Check broker connection status." : ""));
    } catch (ConcurrentModificationException ex) {
      flash.addFlashAttribute(
          "notice", "Another administrator saved changes. Refresh and try again.");
    } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
      flash.addFlashAttribute("notice", "Use a JSON object with unique keys for each mapping.");
    } catch (IOException ex) {
      flash.addFlashAttribute(
          "notice",
          "Could not read or save configuration. Check the settings file and directory"
              + " permissions.");
    } catch (RuntimeException ex) {
      String field = ex instanceof BindException b ? b.getName().toString() : group;
      flash.addFlashAttribute(
          "notice",
          "Invalid settings in " + field + ". Check values, mapping JSON and related fields.");
    }
    return "redirect:/admin/configuration";
  }

  private ConfigUpdate snapshot(String group, Environment source) {
    var binder = Binder.get(source);
    return new ConfigUpdate(group, source,
        binder.bindOrCreate("fos.tos", TosRules.class),
        binder.bindOrCreate("fos", FosProperties.class),
        binder.bindOrCreate("fos.simulator", SimulatorProperties.class),
        binder.bindOrCreate("fos.uitv", UitvProperties.class),
        binder.bindOrCreate("fos.solace", SolaceProperties.class),
        binder.bindOrCreate("fos.solace.status-queues", StatusQueueProperties.class));
  }

  private ConfigUpdate validate(String group, Map<String, String> values) throws IOException {
    var candidate = new StandardEnvironment();
    var sources = candidate.getPropertySources();
    for (String name : List.of("systemProperties", "systemEnvironment")) sources.remove(name);
    for (var source : env.getPropertySources())
      if (!source.getName().equals("configurationProperties")) sources.addLast(source);
    candidate.setActiveProfiles(env.getActiveProfiles());
    ConsoleSettings.install(candidate, ConsoleSettings.source(values));
    var binder = Binder.get(candidate);
    var rules = binder.bindOrCreate("fos.tos", TosRules.class);
    if (rules.yardGrammar() != null) {
      var groups = java.util.regex.Pattern.compile(rules.yardGrammar()).namedGroups();
      if (!groups.keySet().containsAll(Set.of("block", "bay"))) throw new IllegalArgumentException();
    }
    for (var column : Arrays.asList(rules.assignmentField(), rules.priorityField(), rules.revisionField()))
      if (column != null && !column.matches("[a-zA-Z0-9_]+")) throw new IllegalArgumentException();
    var fos = binder.bindOrCreate("fos", FosProperties.class);
    new RuntimeGuard(fos, candidate);
    if (rules.locations() != null) {
      var validator = new com.dpw.fos.contract.ContractValidator(fos);
      for (var position : rules.locations().values())
        validator.validatePosition(ConsoleSettings.JSON.readTree(position));
    }
    boolean local = candidate.matchesProfiles("local");
    binder.bindOrCreate("fos.solace", SolaceProperties.class).validate(fos.production(), local);
    binder.bindOrCreate("fos.solace.status-queues", StatusQueueProperties.class).bindings();
    var uitv = binder.bindOrCreate("fos.uitv", UitvProperties.class);
    if (uitv.port() < 1
        || uitv.port() > 65535
        || uitv.maxBytes() < 1
        || uitv.confirmTimeoutMs() < 1) throw new IllegalArgumentException();
    var simulator = binder.bindOrCreate("fos.simulator", SimulatorProperties.class);
    new com.dpw.fos.modules.ModuleGuard(fos, uitv, simulator, candidate);
    new com.dpw.fos.uitv.UitvTransformer(uitv, java.time.Clock.systemUTC());
    var change = snapshot(group, candidate);
    var queues = change.queues();
    if (change.solace().enabled() && ((queues.legacyEnabled() &&
        queues.bindings().containsKey(change.solace().queue())) ||
        (!queues.legacyEnabled() && queues.bindings().isEmpty()))) throw new IllegalArgumentException();
    if (candidate.getProperty("fos.operations-log.payload-retention-days", Integer.class, 7) > 3650
        || candidate.getRequiredProperty("fos.kafka.cluster-id").length() > 128)
      throw new IllegalArgumentException();
    if (candidate.getRequiredProperty("fos.kafka.yard-topic").equals(
        candidate.getRequiredProperty("fos.kafka.operation-topic"))) throw new IllegalArgumentException();
    if (simulator.port() < 1 || simulator.port() > 65535) throw new IllegalArgumentException();
    for (String key : List.of("fos.kafka.enabled", "fos.workers.enabled", "fos.retention.enabled"))
      candidate.getProperty(key, Boolean.class);
    for (String key :
        List.of(
            "spring.kafka.consumer.max-poll-records",
            "spring.kafka.listener.concurrency",
            "fos.operations-log.payload-retention-days"))
      if (candidate.getProperty(key, Integer.class, 1) < 1) throw new IllegalArgumentException();
    return change;
  }
}
