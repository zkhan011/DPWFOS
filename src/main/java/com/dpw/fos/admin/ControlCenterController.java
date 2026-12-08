package com.dpw.fos.admin;

import com.dpw.fos.adapter.solace.SolaceConsumer;
import com.dpw.fos.domain.FosException;
import com.dpw.fos.persistence.InboxRepository;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

@Controller
@ConditionalOnProperty(name = "fos.admin.enabled", havingValue = "true")
public class ControlCenterController {
  private final RecoveryOperations recovery;
  private final MessageHistory history;
  private final SolaceConsumer solace;
  private final InboxRepository audit;
  private final Environment env;

  public ControlCenterController(
      RecoveryOperations recovery,
      MessageHistory history,
      SolaceConsumer solace,
      InboxRepository audit,
      Environment env) {
    this.recovery = recovery;
    this.history = history;
    this.solace = solace;
    this.audit = audit;
    this.env = env;
  }

  @GetMapping("/admin/control-center")
  public String center(Model m) {
    m.addAttribute("section", "control");
    m.addAttribute("summary", recovery.summary());
    m.addAttribute("attention", recovery.attention());
    m.addAttribute("sessions", recovery.sessions());
    var policy = recovery.policy();
    m.addAttribute("policy", policy);
    m.addAttribute(
        "sessionMinutes",
        policy.get("session_ttl_seconds") instanceof Number n ? n.intValue() / 60 : 720);
    m.addAttribute(
        "waitMinutes",
        policy.get("job_wait_seconds") instanceof Number n ? n.intValue() / 60 : 1440);
    m.addAttribute("solace", solace);
    m.addAttribute("workersEnabled", env.getProperty("fos.workers.enabled", Boolean.class, false));
    m.addAttribute("kafkaEnabled", env.getProperty("fos.kafka.enabled", Boolean.class, false));
    return "control-center";
  }

  @PostMapping("/admin/recovery/policy")
  @PreAuthorize("hasRole('ADMIN')")
  public String policy(
      @RequestParam int sessionMinutes,
      @RequestParam int waitMinutes,
      @RequestParam long revision,
      @RequestParam String reason,
      Authentication auth,
      RedirectAttributes flash) {
    recovery.policy(sessionMinutes, waitMinutes, revision, auth.getName(), reason);
    flash.addFlashAttribute(
        "notice",
        "Session and queue limits saved. Existing sessions are evaluated against the new limit.");
    return "redirect:/admin/control-center";
  }

  @PostMapping("/admin/messages/{id}/recover")
  @PreAuthorize("hasRole('ADMIN')")
  public String recover(
      @PathVariable UUID id,
      @RequestParam UUID token,
      @RequestParam String action,
      @RequestParam String reason,
      @RequestParam(defaultValue = "false") boolean verified,
      Authentication auth,
      RedirectAttributes flash) {
    try {
      recovery.act(id, token, action, reason, verified, auth.getName());
      flash.addFlashAttribute(
          "notice",
          "Recovery action recorded. Workers still enforce ordering, session freshness and retry"
              + " backoff.");
    } catch (FosException e) {
      flash.addFlashAttribute("notice", explain(e.code));
    }
    return "redirect:/admin/messages/" + id;
  }

  @GetMapping("/admin/solace")
  public String logs(
      @RequestParam(defaultValue = "0") int page,
      @RequestParam(defaultValue = "") String search,
      @RequestParam(defaultValue = "") String status,
      Model m) {
    var rows = history.solace(page, search.trim(), status);
    m.addAttribute("rows", rows.stream().limit(25).toList());
    m.addAttribute("hasNext", rows.size() > 25);
    m.addAttribute("page", page);
    m.addAttribute("search", search);
    m.addAttribute("status", status);
    m.addAttribute("section", "solace");
    m.addAttribute("solace", solace);
    return "solace";
  }

  @GetMapping("/admin/solace/{id}")
  public String detail(@PathVariable UUID id, Model m, Authentication auth) {
    m.addAttribute("record", history.solaceDetail(id));
    m.addAttribute("section", "solace");
    audit.audit(auth.getName(), "SOLACE_DETAIL_VIEW", null, id.toString(), "OK");
    return "solace-detail";
  }

  static String explain(String code) {
    return switch (code) {
      case "RECOVERY_REASON_REQUIRED" ->
          "Enter a clear reason or evidence reference (8–1,024 characters).";
      case "RECEIVER_EVIDENCE_REQUIRED", "RECONCILIATION_REQUIRED" ->
          "Confirm the result with the receiving team before resolving or resending this message.";
      case "RETRY_BACKOFF_ACTIVE" ->
          "The scheduled retry delay is still active. FOS will retry automatically when it is due.";
      case "STALE_OPERATION_CANNOT_RESEND" ->
          "This operation status is too old to resend. Obtain a fresh event from FMS.";
      case "DELIVERY_NOT_RECOVERABLE" ->
          "This message is already completed, closed or in flight. Refresh its status.";
      case "INVALID_POLICY_LIMIT" ->
          "Use 5–4,320 minutes for login validity and 5–10,080 minutes for unsent-job waiting.";
      default -> OperationsController.friendly(code);
    };
  }

  @ExceptionHandler(FosException.class)
  public String error(FosException e, RedirectAttributes flash) {
    flash.addFlashAttribute("notice", explain(e.code));
    return "redirect:/admin/control-center";
  }
}
