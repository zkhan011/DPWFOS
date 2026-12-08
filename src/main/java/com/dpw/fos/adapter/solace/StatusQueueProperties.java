package com.dpw.fos.adapter.solace;

import com.dpw.fos.domain.MessageType;
import java.util.*;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("fos.solace.status-queues")
public record StatusQueueProperties(
    @DefaultValue("true") boolean enabled,
    @DefaultValue("false") boolean legacyEnabled,
    @DefaultValue("jebel_ali-v1-fms-vehicle_status") String vehicle,
    @DefaultValue("jebel_ali-v1-fms-vehicle_operation_status") String operation,
    @DefaultValue("jebel_ali-v1-ecs-crane_operation_status") String crane) {
  public Map<String, MessageType> bindings() {
    if (!enabled) return Map.of();
    var bindings = new LinkedHashMap<String, MessageType>();
    for (String q : List.of(vehicle, operation, crane))
      if (q.isBlank() || q.length() > 256 || q.chars().anyMatch(Character::isISOControl))
        throw new IllegalStateException(
            "Solace queue names must be nonblank and at most 256 characters");
    bindings.put(vehicle, MessageType.VEHICLE_STATUS);
    bindings.put(operation, MessageType.OPERATION_STATUS);
    bindings.put(crane, MessageType.CRANE_OPERATION_STATUS);
    if (bindings.size() != 3)
      throw new IllegalStateException("Solace status queues must be distinct");
    return bindings;
  }
}
