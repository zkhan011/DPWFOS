package com.dpw.fos.api;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.dpw.fos.adapter.solace.SolaceConsumer;
import java.nio.file.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.*;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;

@Testcontainers
@SpringBootTest(
    properties = {
      "fos.local-password=rest-integration-test-only",
      "fos.workers.enabled=false",
      "fos.admin.enabled=false"
    })
@ActiveProfiles({"local", "rest"})
@AutoConfigureMockMvc
class YardRestIT {
  @Container
  static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16.6-alpine");

  @DynamicPropertySource
  static void database(DynamicPropertyRegistry r) {
    r.add("spring.datasource.url", postgres::getJdbcUrl);
    r.add("spring.datasource.username", postgres::getUsername);
    r.add("spring.datasource.password", postgres::getPassword);
    r.add("spring.flyway.user", postgres::getUsername);
    r.add("spring.flyway.password", postgres::getPassword);
  }

  @Autowired MockMvc mvc;
  @Autowired JdbcTemplate db;
  @Autowired ApplicationContext context;
  @Autowired SolaceConsumer solace;

  @Test
  void restOnlyAcceptsTracksAndDeduplicatesWithoutBrokers() throws Exception {
    assertTrue(context.getBeansOfType(com.dpw.fos.adapter.kafka.EventListener.class).isEmpty());
    assertEquals("DISABLED", solace.getState());
    assertFalse(context.getEnvironment().getProperty("fos.simulator.available", Boolean.class));
    String body = Files.readString(Path.of("contracts/examples/vehicle-yard-event.json"));
    String url = "/fos/api/v1/inbound/fms/vehicle-yard-events";
    var auth = httpBasic("fms-local", "rest-integration-test-only");
    var first =
        mvc.perform(post(url).with(auth).contentType("application/json").content(body))
            .andExpect(status().isAccepted())
            .andReturn()
            .getResponse();
    String location = first.getHeader("Location");
    mvc.perform(post(url).with(auth).contentType("application/json").content(body))
        .andExpect(status().isAccepted())
        .andExpect(header().string("Location", location));
    mvc.perform(get(location).with(auth))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.state").value("PENDING"));
    mvc.perform(get(location).with(httpBasic("tos-local", "rest-integration-test-only")))
        .andExpect(status().isNotFound());
    mvc.perform(
            post(url)
                .with(auth)
                .contentType("application/json")
                .content(body.replace("T501", "T502")))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("IDENTITY_CONFLICT"));
    for (String invalid : new String[] {"{}", "{", body.replace("\"TZ\"", "\"BAD\"")}) {
      mvc.perform(post(url).with(auth).contentType("application/json").content(invalid))
          .andExpect(status().isBadRequest());
    }
    assertEquals(1, db.queryForObject("SELECT count(*) FROM message_inbox", Integer.class));
    assertEquals(
        1, db.queryForObject("SELECT count(*) FROM delivery WHERE target='TOS'", Integer.class));
    assertEquals(
        "HTTP",
        db.queryForObject(
            "SELECT transport_metadata->>'transport' FROM message_inbox", String.class));
    // A later retry observes the original receipt's completion, rather than creating another
    // delivery.
    db.update("UPDATE delivery SET state='DELIVERED'");
    mvc.perform(post(url).with(auth).contentType("application/json").content(body))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.code").value("0"))
        .andExpect(header().string("Location", location));
  }
}
