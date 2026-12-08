package com.dpw.fos.adapter.solace;

import org.springframework.boot.actuate.health.*;
import org.springframework.stereotype.Component;

@Component("solaceHealthIndicator")
public class SolaceHealthIndicator implements HealthIndicator {
  private final SolaceConsumer consumer;

  public SolaceHealthIndicator(SolaceConsumer consumer) {
    this.consumer = consumer;
  }

  @Override
  public Health health() {
    boolean ready = !consumer.isEnabled() || "CONNECTED".equals(consumer.getState());
    return (ready ? Health.up() : Health.down()).withDetail("state", consumer.getState()).build();
  }
}
