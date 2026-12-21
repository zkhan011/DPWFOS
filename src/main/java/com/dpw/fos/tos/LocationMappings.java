package com.dpw.fos.tos;

import com.dpw.fos.config.ConfigUpdate;

import com.dpw.fos.contract.ContractValidator;
import com.dpw.fos.domain.FosException;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class LocationMappings {
  private final JdbcTemplate db;
  private volatile TosRules rules;
  private final ContractValidator validator;

  public LocationMappings(JdbcTemplate db, TosRules rules, ContractValidator validator) {
    this.db = db;
    this.rules = rules;
    this.validator = validator;
  }

  private Map<String, String> configured() {
    return rules.locations() == null ? Map.of() : rules.locations();
  }

  public Set<String> keys() {
    var keys = new TreeSet<>(configured().keySet());
    keys.addAll(db.queryForList("SELECT position_key FROM tos_location_mapping", String.class));
    return keys;
  }

  public String resolve(String key) {
    if (key == null || key.isBlank()) return null;
    if (configured().containsKey(key)) return configured().get(key);
    var rows = db.queryForList(
        "SELECT from_position::text FROM tos_location_mapping WHERE position_key=?",
        String.class, key);
    return rows.isEmpty() ? null : rows.getFirst();
  }

  // Insert only. Changing an existing location could invalidate a queued job's origin.
  String approve(String key, String type, String facility, String bay, String lane, String actor) {
    if (key.isBlank() || key.length() > 128 || key.chars().anyMatch(Character::isISOControl)
        || Set.of("UNKNOWN", "NULL", "N/A", "UNDEFINED").contains(key.strip().toUpperCase(Locale.ROOT))
        || !Set.of("YARD", "QC").contains(type))
      throw new FosException(400, "INVALID_LOCATION");
    if (configured().containsKey(key)) throw new FosException(409, "LOCATION_ALREADY_MAPPED");
    var position = JsonNodeFactory.instance.objectNode().put("type", type);
    boolean yard = type.equals("YARD");
    var detail = position.putObject(yard ? "yardPosition" : "cranePosition");
    detail.put(yard ? "blockId" : "QCId", facility.strip()).put("laneNo", lane.strip());
    if (yard || !bay.isBlank()) detail.put("bay", bay.strip());
    validator.validatePosition(position);
    int inserted = db.update(
        """
        INSERT INTO tos_location_mapping(position_key,from_position,approved_by)
        VALUES (?,?::jsonb,?) ON CONFLICT DO NOTHING
        """, key, position.toString(), actor);
    if (inserted == 0) throw new FosException(409, "LOCATION_ALREADY_MAPPED");
    return position.toString();
  }

  @org.springframework.context.event.EventListener
  public void applySettings(ConfigUpdate change) {
    if (change.isTos()) rules = change.tos();
  }
}
