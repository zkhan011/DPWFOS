package com.dpw.fos.adapter.solace;

import java.net.URI;
import java.util.*;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("fos.solace")
public record SolaceProperties(
    @DefaultValue("false") boolean enabled,
    @DefaultValue("tcps://localhost:55443") String host,
    @DefaultValue("default") String vpn,
    @DefaultValue("") String username,
    @DefaultValue("") String password,
    @DefaultValue("fos.fms.events.v1") String queue,
    @DefaultValue("primary") String brokerId,
    @DefaultValue("fos/fms/vehicle-yard-event/v1") String yardTopic,
    @DefaultValue("fos/fms/vehicle-operation-status/v1") String operationTopic,
    @DefaultValue("fos/fms/vehicle-login-logout/v1") String sessionTopic,
    @DefaultValue("") String trustStore,
    @DefaultValue("") String trustStorePassword) {
  public void validate(boolean production, boolean local) {
    if (!enabled) return;
    URI uri = URI.create(host);
    if (uri.getHost() == null
        || uri.getUserInfo() != null
        || uri.getQuery() != null
        || uri.getFragment() != null
        || (uri.getPath() != null && !uri.getPath().isEmpty())
        || uri.getPort() < 1
        || uri.getPort() > 65535
        || !("tcps".equals(uri.getScheme())
            || (!production && local && "tcp".equals(uri.getScheme()))))
      throw new IllegalStateException(
          "Solace requires an SMF TLS URL; tcp is allowed only in local development");
    if (username.isBlank()
        || password.isBlank()
        || vpn.isBlank()
        || queue.isBlank()
        || queue.length() > 256
        || brokerId.isBlank()
        || brokerId.length() > 128)
      throw new IllegalStateException("Solace credentials, VPN, queue and broker ID are required");
    Set<String> topics = new HashSet<>();
    for (String t : List.of(yardTopic, operationTopic, sessionTopic))
      if (t.isBlank()
          || t.length() > 1024
          || t.contains("*")
          || t.contains(">")
          || t.contains("#")
          || t.contains("+")
          || !topics.add(t))
        throw new IllegalStateException("Solace event topics must be distinct exact names");
  }
}
