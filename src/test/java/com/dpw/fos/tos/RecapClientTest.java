package com.dpw.fos.tos;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.dpw.fos.admin.EndpointSettings;
import com.dpw.fos.domain.FosException;
import com.sun.net.httpserver.HttpServer;
import java.net.*;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class RecapClientTest {
  private final TosRules rules = MappingTest.rules();
  private final List<URI> requests = new CopyOnWriteArrayList<>();
  private final HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
  private RecapClient client;
  private volatile int status = 200;
  private volatile String body = "{\"recapObjs\":{\"recapObj\":[]}}";

  RecapClientTest() throws Exception {}

  @BeforeEach
  void start() {
    server.createContext(
        "/",
        exchange -> {
          requests.add(exchange.getRequestURI());
          if (!"application/json".equals(exchange.getRequestHeaders().getFirst("Accept")))
            status = 400;
          exchange.getResponseHeaders().set("Retry-After", "25");
          var bytes = body.getBytes(java.nio.charset.StandardCharsets.UTF_8);
          exchange.sendResponseHeaders(status, bytes.length);
          exchange.getResponseBody().write(bytes);
          exchange.close();
        });
    server.start();
    when(rules.endpoint())
        .thenReturn("http://127.0.0.1:" + server.getAddress().getPort() + "/rest/recap/Listing");
    when(rules.connectSeconds()).thenReturn(1);
    when(rules.responseSeconds()).thenReturn(2);
    when(rules.maxBytes()).thenReturn(2048);
    when(rules.maxUri()).thenReturn(4096);
    when(rules.batchSize()).thenReturn(2);
    when(rules.maxPages()).thenReturn(3);
    when(rules.unpagedConfirmed()).thenReturn(true);
    var settings = mock(EndpointSettings.class);
    when(settings.validate(anyString())).thenAnswer(a -> a.getArgument(0));
    client = new RecapClient(rules, settings);
  }

  @AfterEach
  void close() {
    server.stop(0);
  }

  @Test
  void dynamicBatches() {
    assertTrue(client.fetch(List.of()).isEmpty());
    assertTrue(requests.isEmpty());
    client.fetch(List.of("T1449", "TH1400", "T0001"));
    assertEquals(2, requests.size());
    var query = requests.getFirst().getRawQuery();
    assertEquals(4, query.split("conditions=").length - 1);
    assertTrue(query.contains("che_carry%7CEQ%7CT1449,TH1400"));
    assertTrue(query.contains("che_carry%7CNOTEQ%7C"));
    assertFalse(query.contains("%257C"));
    assertThrows(FosException.class, () -> client.uri(List.of("A,B"), 1));
    assertThrows(FosException.class, () -> client.uri(List.of(), 1));
  }

  @Test
  void concurrentAndOversizedBatches() {
    when(rules.concurrency()).thenReturn(2);
    client.fetch(List.of("A", "B", "C", "D"));
    assertEquals(2, requests.size());
    when(rules.maxUri()).thenReturn(10);
    assertThrows(FosException.class, () -> client.fetch(List.of("A")));
    when(rules.maxUri()).thenReturn(4096);
    when(rules.maxBytes()).thenReturn(2);
    assertThrows(FosException.class, () -> client.fetch(List.of("A")));
  }

  @Test
  void pagination() {
    when(rules.pageParameter()).thenReturn("page");
    when(rules.pagesPointer()).thenReturn("/totalPages");
    body = "{\"totalPages\":2,\"recapObjs\":{\"recapObj\":[]}}";
    client.fetch(List.of("T1"));
    assertTrue(requests.getLast().getQuery().endsWith("page=2"));
    body = body.replace(":2", ":4");
    assertThrows(FosException.class, () -> client.fetch(List.of("T1")));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "{}",
        "{",
        "{\"recapObjs\":{}}",
        "{\"partial\":true,\"recapObjs\":{\"recapObj\":[]}}",
        "{\"recapObjs\":{\"recapObj\":[{\"che_carry\":\"T2\"}]}}"
      })
  void rejectsIncompleteOrUnexpected(String value) {
    body = value;
    assertThrows(FosException.class, () -> client.fetch(List.of("T1")));
  }

  @ParameterizedTest
  @ValueSource(ints = {401, 403, 429, 500, 206})
  void failures(int value) {
    status = value;
    var ex = assertThrows(FosException.class, () -> client.fetch(List.of("T1")));
    assertEquals("TOS_HTTP_" + value, ex.code);
    if (value == 429) assertEquals(25, ((RecapClient.RateLimited) ex).seconds);
  }
}
