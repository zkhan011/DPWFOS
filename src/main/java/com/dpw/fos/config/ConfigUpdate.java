package com.dpw.fos.config;

import com.dpw.fos.adapter.solace.*;
import com.dpw.fos.simulator.SimulatorProperties;
import com.dpw.fos.tos.TosRules;
import com.dpw.fos.uitv.UitvProperties;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import org.springframework.core.env.Environment;

/** Published synchronously after validation. Keep a TOS cycle on one rule version. */
public record ConfigUpdate(String group, Environment environment, TosRules tos, FosProperties fos,
    SimulatorProperties simulator, UitvProperties uitv, SolaceProperties solace, StatusQueueProperties queues) {
  public static final ReentrantReadWriteLock RULES = new ReentrantReadWriteLock(true);

  public boolean isTos() { return group.startsWith("TOS "); }
  public boolean enabled(String key) { return environment.getProperty(key, Boolean.class, false); }
  @Override public String toString() { return "Settings change: " + group; }
}
