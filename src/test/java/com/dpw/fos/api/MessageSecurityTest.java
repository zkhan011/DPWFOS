package com.dpw.fos.api;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.dpw.fos.application.AcceptanceService;
import com.dpw.fos.config.FosProperties;
import com.dpw.fos.persistence.InboxRepository;
import com.dpw.fos.security.SecurityConfiguration;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

// These tests exercise JWT authorization, independently of local launch settings.
@WebMvcTest(
    controllers = MessageController.class,
    properties = {"fos.dev-auth=false", "fos.admin.enabled=false"})
@ActiveProfiles("test")
@Import(SecurityConfiguration.class)
class MessageSecurityTest {
  @Autowired MockMvc mvc;
  @Autowired ApplicationContext context;
  @MockBean AcceptanceService acceptance;
  @MockBean InboxRepository repo;
  @MockBean FosProperties p;
  @MockBean JwtDecoder decoder;

  @BeforeEach
  void init() {
    when(p.principals()).thenReturn(Map.of("tos-client", "TOS", "fms-client", "FMS"));
    when(p.maxBytes()).thenReturn(262144);
  }

  @Test
  void jwtTestsNeverCreateLocalPasswordUsers() {
    assertFalse(context.containsBean("mockUsers"));
    assertFalse(context.containsBean("adminChain"));
  }

  @Test
  void noTokenAndWrongScopeAreRejected() throws Exception {
    mvc.perform(
            post("/fos/api/v1/inbound/tos/vehicle-jobs")
                .contentType("application/json")
                .content("{}"))
        .andExpect(status().isUnauthorized());
    mvc.perform(
            post("/fos/api/v1/inbound/tos/vehicle-jobs")
                .with(jwt())
                .contentType("application/json")
                .content("{}"))
        .andExpect(status().isForbidden());
    verifyNoInteractions(acceptance);
  }

  @Test
  void scopeDoesNotConferSourceIdentity() throws Exception {
    mvc.perform(
            post("/fos/api/v1/inbound/tos/vehicle-jobs")
                .with(
                    jwt()
                        .jwt(j -> j.subject("fms-client"))
                        .authorities(new SimpleGrantedAuthority("SCOPE_fos.jobs.write")))
                .contentType("application/json")
                .content("{}"))
        .andExpect(status().isForbidden());
    verifyNoInteractions(acceptance);
  }

  @Test
  void otherSourceCannotInspectReceipt() throws Exception {
    UUID id = UUID.randomUUID();
    when(repo.get(id)).thenReturn(new InboxRepository.Receipt(id, "job", "TOS", "PENDING", null));
    mvc.perform(get("/fos/api/v1/messages/" + id).with(jwt().jwt(j -> j.subject("fms-client"))))
        .andExpect(status().isNotFound());
    mvc.perform(get("/fos/api/v1/messages/" + id).with(jwt().jwt(j -> j.subject("tos-client"))))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.code").value("ACCEPTED"));
  }

  @Test
  void databaseFailureNeverReturnsAccepted() throws Exception {
    when(acceptance.accept(any(), any(), any()))
        .thenThrow(new DataAccessResourceFailureException("private database host"));
    mvc.perform(
            post("/fos/api/v1/inbound/tos/vehicle-jobs")
                .with(
                    jwt()
                        .jwt(j -> j.subject("tos-client"))
                        .authorities(new SimpleGrantedAuthority("SCOPE_fos.jobs.write")))
                .contentType("application/json")
                .content(Files.readAllBytes(Path.of("contracts/examples/vehicle-job.json"))))
        .andExpect(status().isServiceUnavailable())
        .andExpect(jsonPath("$.code").value("DURABLE_STORE_UNAVAILABLE"));
  }

  @Test
  void yardEventsRequireBothScopeAndFmsIdentity() throws Exception {
    String url = "/fos/api/v1/inbound/fms/vehicle-yard-events";
    mvc.perform(post(url).contentType("application/json").content("{}"))
        .andExpect(status().isUnauthorized());
    mvc.perform(
            post(url)
                .with(jwt().jwt(j -> j.subject("fms-client")))
                .contentType("application/json")
                .content("{}"))
        .andExpect(status().isForbidden());
    for (String subject : List.of("tos-client", "unmapped-client")) {
      mvc.perform(
              post(url)
                  .with(
                      jwt()
                          .jwt(j -> j.subject(subject))
                          .authorities(new SimpleGrantedAuthority("SCOPE_fos.yard.write")))
                  .contentType("application/json")
                  .content("{}"))
          .andExpect(status().isForbidden());
    }
    verifyNoInteractions(acceptance);
  }

  @Test
  void yardEventsReturnDurableReceiptAndBoundRequestSize() throws Exception {
    UUID id = UUID.randomUUID();
    byte[] body = Files.readAllBytes(Path.of("contracts/examples/vehicle-yard-event.json"));
    when(acceptance.accept(eq(com.dpw.fos.domain.MessageType.YARD_EVENT), any(), any()))
        .thenReturn(new InboxRepository.Receipt(id, "yard", "FMS", "PENDING", null));
    var auth =
        jwt()
            .jwt(j -> j.subject("fms-client"))
            .authorities(new SimpleGrantedAuthority("SCOPE_fos.yard.write"));
    String url = "/fos/api/v1/inbound/fms/vehicle-yard-events";
    mvc.perform(post(url).with(auth).contentType("application/json").content(body))
        .andExpect(status().isAccepted())
        .andExpect(header().string("Location", "/fos/api/v1/messages/" + id))
        .andExpect(jsonPath("$.data.receiptId").value(id.toString()));
    verify(acceptance)
        .accept(
            eq(com.dpw.fos.domain.MessageType.YARD_EVENT),
            org.mockito.AdditionalMatchers.aryEq(body),
            eq("{\"transport\":\"HTTP\"}"));
    clearInvocations(acceptance);
    mvc.perform(post(url).with(auth).contentType("application/json").content(new byte[262145]))
        .andExpect(status().isPayloadTooLarge());
    mvc.perform(post(url).with(auth).contentType("text/plain").content("{}"))
        .andExpect(status().isUnsupportedMediaType());
    verifyNoInteractions(acceptance);
  }
}
