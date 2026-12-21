package com.dpw.fos.tos;

import java.util.Map;
import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.context.annotation.Configuration;

@ConfigurationProperties("fos.tos")
public record TosRules(
    boolean enabled,
    boolean dispatchEnabled,
    String endpoint,
    String bearerToken,
    @DefaultValue("5") int connectSeconds,
    @DefaultValue("10") int responseSeconds,
    @DefaultValue("1") int concurrency,
    @DefaultValue("40") int batchSize,
    @DefaultValue("8192") int maxUri,
    @DefaultValue("2097152") int maxBytes,
    @DefaultValue("120") int leaseSeconds,
    @DefaultValue("300") int maxBackoffSeconds,
    @DefaultValue("30") int freshSeconds,
    boolean unpagedConfirmed,
    String pageParameter,
    String pagesPointer,
    @DefaultValue("100") int maxPages,
    boolean recapLoadPickup,
    String assignmentField,
    String revisionField,
    String priorityField,
    String conePlan,
    String yardGrammar,
    @DefaultValue("1") String version,
    Map<String, String> twinFlags,
    Map<String, String> vehiclePositions,
    Map<String, String> pools,
    Map<String, String> destinations,
    Map<String, String> locations,
    Set<String> recognisedStages,
    Set<String> activeCraneStatuses,
    Set<String> cancellationStatuses,
    boolean cancellationApproved,
    Set<String> completionStatuses,
    Set<String> operationalUpdates) {
  public TosRules {
    if (assignmentField != null && assignmentField.isBlank()) assignmentField = null;
    if (concurrency < 1
        || concurrency > 16
        || batchSize < 1
        || maxPages < 1
        || maxUri < 1
        || maxBytes < 1
        || freshSeconds < 1
        || connectSeconds < 1
        || responseSeconds < 1
        || leaseSeconds < 1
        || maxBackoffSeconds < 1)
      throw new IllegalArgumentException("Invalid TOS processing bounds");
    if ((pageParameter == null) != (pagesPointer == null)
        || (pageParameter != null
            && (!pageParameter.matches("[a-zA-Z0-9_]+") || !pagesPointer.startsWith("/"))))
      throw new IllegalArgumentException("Specify page-parameter and pages-pointer together");
    if (operationalUpdates != null
        && !Set.of("seqNo", "jobDetails", "vesselVisit").containsAll(operationalUpdates))
      throw new IllegalArgumentException("Unsupported TOS update policy");
  }

  @Override
  public String toString() {
    return "TosRules[version=" + version + ",enabled=" + enabled + "]";
  }

  @Configuration
  @EnableConfigurationProperties(TosRules.class)
  static class Config {}
}
