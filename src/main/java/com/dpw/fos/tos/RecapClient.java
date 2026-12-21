package com.dpw.fos.tos;

import com.dpw.fos.config.ConfigUpdate;

import com.dpw.fos.adapter.http.LimitedBodySubscriber;
import com.dpw.fos.admin.EndpointSettings;
import com.dpw.fos.domain.FosException;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.*;
import java.net.URI;
import java.net.http.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.springframework.stereotype.Component;
import org.springframework.web.util.UriComponentsBuilder;

@Component
class RecapClient {
  static final String COLUMNS =
      "container_number,che_carry,move_type,job_step,container_type,container_operator,container_dimension,current_container_position,mi_facility_out_name,mi_facility_in_name,mi_status_code,planned_position,on_truck_position,gross_weight_in_mt,mi_is_pier_twin,job_step_change_tm,out_vessel_bay,in_vessel_bay,carry_start_tm,dispatch_state_code,expected_pickup_time,is_dangerous,is_outof_gauge,is_active_reefer,reefer_plug_status,planned_yard_position,cntr_load_status_code,shipping_status_code,move_time,is_over_high,is_over_long,is_over_wide,container_length,last_cus_action_code,last_yard_position,is_in_vsl_twist_lock,is_out_vsl_twist_lock,crane_job_status,truck_mission_order,in_vessel_bay_deck,out_vessel_bay_deck,quay_crane,operation_visit,tractor_operation_lane,job_waiting_time";
  static final ObjectMapper JSON =
      new ObjectMapper()
          .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
          .enable(
              DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
              DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
  private volatile TosRules r;
  private final EndpointSettings endpoints;
  private volatile HttpClient client;

  private final PollConnection connection;

  RecapClient(TosRules r, EndpointSettings endpoints) {
    this(r, endpoints, null);
  }

  @org.springframework.beans.factory.annotation.Autowired
  RecapClient(TosRules r, EndpointSettings endpoints, PollConnection connection) {
    this.connection = connection;
    this.r = r;
    this.endpoints = endpoints;
    client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(r.connectSeconds())).build();
  }

  static boolean validId(String id) {
    return id != null && id.matches("[A-Za-z0-9_-]{1,128}");
  }

  URI uri(List<String> ids, int page) {
    return uri(ids, page, PollConnection.deployment(r, endpoints).endpoint());
  }

  private URI uri(List<String> ids, int page, String endpoint) {
    if (ids.isEmpty() || !ids.stream().allMatch(RecapClient::validId))
      throw new FosException(400, "INVALID_VEHICLE_FILTER");
    var cols = new LinkedHashSet<>(List.of(COLUMNS.split(",")));
    for (var field : Arrays.asList(r.assignmentField(), r.revisionField(), r.priorityField())) {
      if (field == null) continue;
      if (!field.matches("[a-zA-Z0-9_]+"))
        throw new FosException(409, "INVALID_COLUMN_CONFIGURATION");
      cols.add(field);
    }

    var builder =
        UriComponentsBuilder.fromUriString(endpoint)
            .queryParam("entityType", "UnitVO")
            .queryParam("displayColumns", String.join(",", cols))
            .queryParam(
                "conditions",
                "is_in_progress_cntr|EQ|true",
                "move_type|EQ|LOAD,DSCH,YARD,RIDS,RILD",
                "che_carry|EQ|" + String.join(",", ids),
                "che_carry|NOTEQ|")
            .queryParam("Accept", "application/json")
            .queryParam("Content-Type", "application/json");
    if (r.pageParameter() != null) builder.queryParam(r.pageParameter(), page);
    return builder.build().encode().toUri();
  }

  static List<JsonNode> envelope(JsonNode root) {
    if (root == null || !root.at("/recapObjs/recapObj").isArray())
      throw new FosException(502, "MISSING_RECAP_ARRAY");
    for (var node : List.of(root, root.path("recapObjs"))) {
      if (node.path("partial").asBoolean()
          || node.path("truncated").asBoolean()
          || node.hasNonNull("error")) throw new FosException(502, "INCOMPLETE_RECAP");
    }
    List<JsonNode> rows = new ArrayList<>();
    root.at("/recapObjs/recapObj").forEach(rows::add);
    return rows;
  }

  static class RateLimited extends FosException {
    final long seconds;

    RateLimited(long seconds) {
      super(429, "TOS_HTTP_429");
      this.seconds = seconds;
    }
  }

  List<JsonNode> fetch(List<String> ids) {
    var rows = new ArrayList<JsonNode>();
    if (ids.isEmpty()) return rows;
    var settings =
        connection == null ? PollConnection.deployment(r, endpoints) : connection.snapshot();
    var batches = new ArrayList<List<String>>();
    var batch = new ArrayList<String>();
    for (var id : ids) {
      batch.add(id);
      if (batch.size() > r.batchSize()
          || uri(batch, r.maxPages(), settings.endpoint()).toASCIIString().length() > r.maxUri()) {
        batch.removeLast();
        if (batch.isEmpty()) throw new FosException(409, "TOS_URI_LIMIT");
        batches.add(List.copyOf(batch));
        batch.clear();
        batch.add(id);
      }
    }
    if (!batch.isEmpty()) batches.add(batch);
    if (r.concurrency() <= 1 || batches.size() < 2) {
      for (var group : batches) pages(group, rows, settings);
      return rows;
    }
    try (var executor = java.util.concurrent.Executors.newFixedThreadPool(r.concurrency())) {
      var requests =
          batches.stream()
              .map(
                  group ->
                      executor.submit(
                          () -> {
                            List<JsonNode> result = new ArrayList<>();
                            pages(group, result, settings);
                            return result;
                          }))
              .toList();
      try {
        for (var request : requests) rows.addAll(request.get());
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new FosException(503, "TOS_INTERRUPTED");
      } catch (java.util.concurrent.ExecutionException e) {
        if (e.getCause() instanceof FosException ex) throw ex;
        throw new FosException(502, "BATCH_FAILED");
      } finally {
        requests.forEach(f -> f.cancel(true));
      }
    }
    return rows;
  }

  private void pages(List<String> batch, List<JsonNode> out, PollConnection.Request settings) {
    if (r.pageParameter() == null && !r.unpagedConfirmed())
      throw new FosException(409, "CONFIRM_TOS_PAGINATION");
    int pages = 1;
    int start = out.size();
    Integer total = null;
    Set<List<JsonNode>> seen = new HashSet<>();
    for (int page = 1; page <= pages; page++) {
      var uri = uri(batch, page, settings.endpoint());
      if (uri.toASCIIString().length() > r.maxUri()) throw new FosException(409, "TOS_URI_LIMIT");
      var req = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(r.responseSeconds()));
      settings.headers().forEach(req::header);
      var future =
          client.sendAsync(req.GET().build(), h -> new LimitedBodySubscriber(r.maxBytes()));
      try {
        var res = future.get(r.responseSeconds(), TimeUnit.SECONDS);
        if (res.statusCode() == 429) {
          String header = res.headers().firstValue("Retry-After").orElse("0");
          long wait = 0;
          try {
            wait = Long.parseLong(header);
          } catch (NumberFormatException ex) {
            try {
              wait =
                  Duration.between(
                          Instant.now(),
                          ZonedDateTime.parse(
                              header, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME))
                      .toSeconds();
            } catch (java.time.format.DateTimeParseException ignored) {
            }
          }
          throw new RateLimited(wait);
        }
        if (res.statusCode() != 200) throw new FosException(502, "TOS_HTTP_" + res.statusCode());
        var root = JSON.readTree(res.body());
        var rows = envelope(root);
        for (var meta : List.of(root, root.path("recapObjs"))) {
          if (meta.has("totalCount")) {
            var count = meta.get("totalCount");
            if (!count.isIntegralNumber()
                || !count.canConvertToInt()
                || (total != null && total != count.intValue()))
              throw new FosException(502, "INVALID_TOTAL_COUNT");
            total = count.intValue();
          }
          if (r.pageParameter() == null
              && (meta.path("hasMore").asBoolean()
                  || meta.hasNonNull("nextPage")
                  || meta.path("totalPages").asInt(1) > 1))
            throw new FosException(502, "INCOMPLETE_RECAP");
        }
        if (r.pageParameter() != null) {
          var count = root.at(Objects.requireNonNull(r.pagesPointer()));
          if (!count.isIntegralNumber()
              || !count.canConvertToInt()
              || count.intValue() < 1
              || count.intValue() > r.maxPages()
              || (page > 1 && count.intValue() != pages))
            throw new FosException(502, "INVALID_PAGE_COUNT");
          pages = count.intValue();
          if (!rows.isEmpty() && !seen.add(rows)) throw new FosException(502, "REPEATED_PAGE");
          if (root.has("page") && root.path("page").asInt(-1) != page)
            throw new FosException(502, "UNEXPECTED_PAGE");
          if (page == pages && (root.path("hasMore").asBoolean() || root.hasNonNull("nextPage")))
            throw new FosException(502, "INCOMPLETE_RECAP");
        }
        for (var row : rows) {
          if (row.hasNonNull("che_carry") && !batch.contains(row.get("che_carry").textValue()))
            throw new FosException(502, "UNREQUESTED_VEHICLE");
          out.add(row);
        }
      } catch (FosException ex) {
        throw ex;
      } catch (InterruptedException ex) {
        Thread.currentThread().interrupt();
        throw new FosException(503, "TOS_INTERRUPTED");
      } catch (Exception ex) {
        throw new FosException(502, "TOS_RESPONSE_FAILED_" + ex.getClass().getSimpleName());
      } finally {
        future.cancel(true);
      }
    }
    if (total != null && total != out.size() - start)
      throw new FosException(502, "INCOMPLETE_RECAP");
  }

  @org.springframework.context.event.EventListener
  public void applySettings(ConfigUpdate change) {
    if (!change.isTos()) return;
    var next = change.tos();
    if (r.connectSeconds() != next.connectSeconds()) {
      var old = client;
      client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(next.connectSeconds())).build();
      old.shutdown();
    }
    r = next;
  }
}
