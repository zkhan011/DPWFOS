package com.dpw.fos.config;

import static org.junit.jupiter.api.Assertions.*;

import com.dpw.fos.tos.TosRules;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.StandardEnvironment;

class ConsoleSettingsTest {
  @TempDir Path directory;

  @Test
  void persistsMappingsAndRejectsStaleEdits() throws Exception {
    Path file = directory.resolve("settings.json");
    var original = ConsoleSettings.read(file);
    var values = Map.of("fos.tos.pools", "{\"GC17\":\"POOL-1\"}", "fos.tos.enabled", "true");
    ConsoleSettings.save(file, original.revision(), values);
    assertThrows(
        ConcurrentModificationException.class,
        () -> ConsoleSettings.save(file, original.revision(), Map.of()));
    var env = new StandardEnvironment();
    ConsoleSettings.install(env, ConsoleSettings.source(ConsoleSettings.read(file).values()));
    var rules = Binder.get(env).bindOrCreate("fos.tos", TosRules.class);
    assertTrue(rules.enabled());
    assertEquals("POOL-1", rules.pools().get("GC17"));
  }

  @Test
  void rejectsSecretsAndUnmanagedProperties() {
    assertThrows(
        IllegalArgumentException.class,
        () -> ConsoleSettings.source(Map.of("fos.solace.password", "secret")));
    assertThrows(
        IllegalArgumentException.class,
        () -> ConsoleSettings.source(Map.of("fos.tos.version", "${FOS_DB_PASSWORD}")));
  }
}
