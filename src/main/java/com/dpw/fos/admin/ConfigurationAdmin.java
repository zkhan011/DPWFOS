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

  public ConfigurationAdmin(ConfigurableEnvironment env) {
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
  public String save(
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
      validate(values);
      ConsoleSettings.save(file, revision, values);
      org.slf4j.LoggerFactory.getLogger(ConfigurationAdmin.class)
          .info("Console configuration group {} saved by {}", group, actor.getName());
      flash.addFlashAttribute("notice", group + " settings saved. Restart FOS to apply.");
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

  private void validate(Map<String, String> values) throws IOException {
    var candidate = new StandardEnvironment();
    var sources = candidate.getPropertySources();
    for (String name : List.of("systemProperties", "systemEnvironment")) sources.remove(name);
    for (var source : env.getPropertySources())
      if (!source.getName().equals("configurationProperties")) sources.addLast(source);
    candidate.setActiveProfiles(env.getActiveProfiles());
    ConsoleSettings.install(candidate, ConsoleSettings.source(values));
    var binder = Binder.get(candidate);
    var rules = binder.bindOrCreate("fos.tos", TosRules.class);
    if (rules.yardGrammar() != null) java.util.regex.Pattern.compile(rules.yardGrammar());
    var fos = binder.bindOrCreate("fos", FosProperties.class);
    new RuntimeGuard(fos, candidate);
    boolean local = candidate.matchesProfiles("local");
    binder.bindOrCreate("fos.solace", SolaceProperties.class).validate(fos.production(), local);
    binder.bindOrCreate("fos.solace.status-queues", StatusQueueProperties.class).bindings();
    var uitv = binder.bindOrCreate("fos.uitv", UitvProperties.class);
    if (uitv.port() < 1
        || uitv.port() > 65535
        || uitv.maxBytes() < 1
        || uitv.confirmTimeoutMs() < 1) throw new IllegalArgumentException();
    var simulator = binder.bindOrCreate("fos.simulator", SimulatorProperties.class);
    if (simulator.port() < 1 || simulator.port() > 65535) throw new IllegalArgumentException();
    for (String key : List.of("fos.kafka.enabled", "fos.workers.enabled", "fos.retention.enabled"))
      candidate.getProperty(key, Boolean.class);
    for (String key :
        List.of(
            "spring.kafka.consumer.max-poll-records",
            "spring.kafka.listener.concurrency",
            "fos.operations-log.payload-retention-days"))
      if (candidate.getProperty(key, Integer.class, 1) < 1) throw new IllegalArgumentException();
  }
}
