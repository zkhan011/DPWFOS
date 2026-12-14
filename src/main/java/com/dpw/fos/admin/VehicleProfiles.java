package com.dpw.fos.admin;

import com.dpw.fos.domain.FosException;
import com.dpw.fos.persistence.InboxRepository;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

@Controller
@RequestMapping("/admin/vehicle-profiles")
@ConditionalOnProperty(name = "fos.admin.enabled", havingValue = "true")
@PreAuthorize("hasRole('ADMIN')")
public class VehicleProfiles {
  private final JdbcTemplate db;
  private final InboxRepository inbox;

  public VehicleProfiles(JdbcTemplate db, InboxRepository inbox) {
    this.db = db;
    this.inbox = inbox;
  }

  @GetMapping
  public String list(
      Model model,
      @RequestParam(defaultValue = "") String search,
      @RequestParam(defaultValue = "0") int page) {
    if (search.length() > 128 || page < 0 || page > 100000)
      throw new FosException(400, "INVALID_SEARCH");
    model.addAttribute("section", "profiles");
    model.addAttribute("search", search);
    model.addAttribute("page", page);
    var rows =
        db.queryForList(
            """
            SELECT vehicle_id,user_id,enabled,updated_by,updated_at FROM fms_vehicle_profile
            WHERE ?='' OR vehicle_id=? OR user_id=? ORDER BY vehicle_id,user_id LIMIT 51 OFFSET ?
            """,
            search,
            search,
            search,
            page * 50);
    model.addAttribute("more", rows.size() > 50);
    model.addAttribute("profiles", rows.subList(0, Math.min(rows.size(), 50)));
    return "vehicle-profiles";
  }

  @PostMapping
  @Transactional
  public String save(
      @RequestParam String vehicle,
      @RequestParam String operator,
      @RequestParam boolean enabled,
      Authentication auth,
      RedirectAttributes flash) {
    if (vehicle.isBlank()
        || operator.isBlank()
        || vehicle.length() > 128
        || operator.length() > 128
        || vehicle.chars().anyMatch(Character::isISOControl)
        || operator.chars().anyMatch(Character::isISOControl))
      throw new FosException(400, "INVALID_PROFILE_IDENTIFIERS");
    vehicle = vehicle.strip();
    operator = operator.strip();
    db.queryForObject(
        "SELECT pg_advisory_xact_lock(hashtextextended(?,0)) IS NULL",
        Boolean.class,
        "session:REAL:" + vehicle);
    db.update(
        """
INSERT INTO fms_vehicle_profile(vehicle_id,user_id,enabled,updated_by) VALUES(?,?,?,?)
ON CONFLICT(vehicle_id,user_id) DO UPDATE SET enabled=excluded.enabled,updated_by=excluded.updated_by,
updated_at=clock_timestamp()
""",
        vehicle,
        operator,
        enabled,
        auth.getName());
    if (!enabled)
      db.update(
          """
          UPDATE vehicle_session SET action='OUT',event_time=greatest(event_time,clock_timestamp())
          WHERE origin='REAL' AND vehicle_id=? AND user_id=? AND action='IN'
          """,
          vehicle,
          operator);
    inbox.audit(
        auth.getName(),
        enabled ? "VEHICLE_PROFILE_ALLOW" : "VEHICLE_PROFILE_DISABLE",
        null,
        vehicle + " / " + operator,
        "OK");
    flash.addFlashAttribute(
        "notice",
        enabled
            ? "Vehicle login profile allowed."
            : "Profile disabled. Any matching real session was closed.");
    return "redirect:/admin/vehicle-profiles";
  }
}
