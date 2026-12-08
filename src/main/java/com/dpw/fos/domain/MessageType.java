package com.dpw.fos.domain;

public enum MessageType {
  VEHICLE_JOB("TOS", "FMS", "vehicle-job"),
  LOGIN_LOGOUT("FMS", "TOS", "vehicle-login-logout"),
  YARD_EVENT("FMS", "TOS", "vehicle-yard-event"),
  OPERATION_STATUS("FMS", "TOS", "vehicle-operation-status"),
  VEHICLE_STATUS("FMS", "TOS", "vehicle-status"),
  CRANE_OPERATION_STATUS("TOS", "FMS", "crane-operation-status");

  public boolean realtimeStatus() {
    return this == OPERATION_STATUS || this == VEHICLE_STATUS || this == CRANE_OPERATION_STATUS;
  }

  public final String source, target, route;

  MessageType(String source, String target, String route) {
    this.source = source;
    this.target = target;
    this.route = route;
  }
}
