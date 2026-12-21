package com.dpw.fos.tos;

import com.dpw.fos.config.ConfigUpdate;

import com.dpw.fos.admin.EndpointSettings;
import com.dpw.fos.domain.FosException;
import com.dpw.fos.persistence.InboxRepository;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.*;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class PollConnection {
  private final JdbcTemplate db;
  private volatile TosRules rules;
  private final EndpointSettings endpoints;
  private final InboxRepository inbox;
  private final String key;
  private final SecureRandom random = new SecureRandom();

  PollConnection(
      JdbcTemplate db,
      TosRules rules,
      EndpointSettings endpoints,
      InboxRepository inbox,
      @Value("${fos.tos.header-key:}") String key) {
    this.db = db;
    this.rules = rules;
    this.endpoints = endpoints;
    this.inbox = inbox;
    this.key = key;
  }

  record Request(String endpoint, Map<String, String> headers) {
    @Override
    public String toString() {
      return "TOS polling connection";
    }
  }

  Map<String, Object> view() {
    return db.queryForMap(
        "SELECT endpoint,approved_host,header_names,revision FROM tos_connection WHERE id=1");
  }

  Request snapshot() {
    var row =
        db.queryForMap(
            "SELECT endpoint,approved_host,header_names,encrypted_headers FROM tos_connection WHERE"
                + " id=1");
    String url = (String) row.get("endpoint");
    if (url == null) return deployment(rules, endpoints);
    url = validate(url, (String) row.get("approved_host"));
    byte[] blob = (byte[]) row.get("encrypted_headers");
    var headers =
        blob == null
            ? jsonHeaders((String) row.get("header_names"))
            : parse(new String(crypt(false, url, blob), StandardCharsets.UTF_8));
    headers.putIfAbsent("Accept", "application/json");
    return new Request(url, headers);
  }

  static Request deployment(TosRules rules, EndpointSettings endpoints) {
    if (rules.endpoint() == null) throw new FosException(409, "TOS_ENDPOINT_REQUIRED");
    var headers = new HashMap<String, String>();
    headers.put("Accept", "application/json");
    if (rules.bearerToken() != null && !rules.bearerToken().isBlank())
      headers.put("Authorization", "Bearer " + rules.bearerToken());
    return new Request(endpoints.validate(rules.endpoint()), headers);
  }

  private static boolean jsonHeaderName(String name) {
    return "Accept".equalsIgnoreCase(name) || "Content-Type".equalsIgnoreCase(name);
  }

  // With no ciphertext, only these two names can represent the fixed public JSON media type.
  private static TreeMap<String, String> jsonHeaders(String names) {
    var headers = new TreeMap<String, String>(String.CASE_INSENSITIVE_ORDER);
    if (names != null && !names.isBlank()) {
      for (String name : names.split(", ")) {
        if (!jsonHeaderName(name)) throw new FosException(409, "TOS_SAVED_HEADERS_INVALID");
        headers.put(name, "application/json");
      }
    }
    return headers;
  }

  static TreeMap<String, String> parse(String lines) {
    var headers = new TreeMap<String, String>(String.CASE_INSENSITIVE_ORDER);
    if (lines.length() > 16384) throw new FosException(400, "HEADERS_TOO_LARGE");
    for (String line : lines.split("\\r?\\n", -1)) {
      if (line.isBlank()) continue;
      int sep = line.indexOf(':');
      if (sep < 1) throw new FosException(400, "USE_NAME_COLON_VALUE");
      String name = line.substring(0, sep).strip(), value = line.substring(sep + 1).strip();
      String lower = name.toLowerCase(Locale.ROOT);
      if (!name.matches("[A-Za-z][A-Za-z0-9-]{0,63}")
          || value.isEmpty()
          || value.length() > 8192
          || value.chars().anyMatch(c -> c < 32 || c > 126)
          || Set.of(
                  "host",
                  "connection",
                  "content-length",
                  "transfer-encoding",
                  "upgrade",
                  "expect",
                  "te",
                  "trailer",
                  "forwarded",
                  "keep-alive")
              .contains(lower)
          || lower.startsWith("proxy-")
          || lower.startsWith("x-forwarded-")
          || headers.putIfAbsent(name, value) != null
          || headers.size() > 32) throw new FosException(400, "INVALID_OR_DUPLICATE_HTTP_HEADER");
    }
    return headers;
  }

  private byte[] crypt(boolean encrypt, String endpoint, byte[] input) {
    try {
      byte[] material = Base64.getDecoder().decode(key);
      if (material.length != 32) throw new IllegalArgumentException();
      byte[] nonce = new byte[12];
      var buffer = ByteBuffer.wrap(input);
      if (encrypt) random.nextBytes(nonce);
      else buffer.get(nonce);
      var cipher = Cipher.getInstance("AES/GCM/NoPadding");
      cipher.init(
          encrypt ? Cipher.ENCRYPT_MODE : Cipher.DECRYPT_MODE,
          new SecretKeySpec(material, "AES"),
          new GCMParameterSpec(128, nonce));
      cipher.updateAAD(endpoint.getBytes(StandardCharsets.UTF_8));
      byte[] result = cipher.doFinal(input, buffer.position(), buffer.remaining());
      return encrypt
          ? ByteBuffer.allocate(12 + result.length).put(nonce).put(result).array()
          : result;
    } catch (GeneralSecurityException
        | IllegalArgumentException
        | java.nio.BufferUnderflowException ex) {
      throw new FosException(409, "TOS_HEADER_KEY_INVALID_OR_MISSING");
    }
  }

  private String validate(String url, String approvedHost) {
    return approvedHost == null
        ? endpoints.validate(url)
        : endpoints.validatePollingDestination(url, approvedHost);
  }

  static String listingBase(String input) {
    String text = input.strip();
    if (text.isEmpty()) throw new FosException(400, "TOS_ENDPOINT_REQUIRED");
    if (text.contains("#")) throw new FosException(400, "REMOVE_URL_FRAGMENT");
    int query = text.indexOf('?');
    if (query < 0) return text;
    for (String part : text.substring(query + 1).split("&")) {
      if (part.isEmpty()) continue;
      String name = part.split("=", 2)[0];
      if (!Set.of("entityType", "displayColumns", "conditions", "Accept", "Content-Type")
          .contains(name)) throw new FosException(400, "USE_BASE_URL_OR_RECAP_QUERY");
    }
    return text.substring(0, query);
  }

  @Transactional
  public void save(String endpoint, String action, String lines, long revision, String actor) {
    save(endpoint, action, lines, revision, actor, false);
  }

  @Transactional
  public void save(
      String endpoint,
      String action,
      String lines,
      long revision,
      String actor,
      boolean approveHost) {
    var current = db.queryForMap("SELECT * FROM tos_connection WHERE id=1 FOR UPDATE");
    if (((Number) current.get("revision")).longValue() != revision)
      throw new FosException(409, "SETTINGS_CHANGED_REFRESH");
    String url = null, names = "";
    byte[] encrypted = null;
    String approvedHost = null;
    if (!"reset".equals(action)) {
      String base = listingBase(endpoint);
      java.net.URI uri;
      try {
        uri = java.net.URI.create(base);
      } catch (IllegalArgumentException ex) {
        throw new FosException(400, "INVALID_TOS_URL");
      }
      if (approveHost
          || (uri.getHost() != null
              && uri.getHost().equalsIgnoreCase((String) current.get("approved_host"))))
        approvedHost = uri.getHost();
      url = validate(base, approvedHost);
      if ("auto".equals(action)) action = lines.isBlank() ? "keep" : "replace";
      if ("keep".equals(action)) {
        if (!lines.isBlank()) throw new FosException(400, "SELECT_REPLACE_HEADERS");
        if (!url.equals(current.get("endpoint")) && current.get("encrypted_headers") != null)
          throw new FosException(409, "REPLACE_OR_CLEAR_HEADERS_FOR_NEW_URL");
        encrypted = (byte[]) current.get("encrypted_headers");
        names = (String) current.get("header_names");
      } else if ("replace".equals(action)) {
        var headers = parse(lines);
        names = String.join(", ", headers.keySet());
        if (!headers.entrySet().stream()
            .allMatch(h -> jsonHeaderName(h.getKey()) && "application/json".equals(h.getValue())))
          encrypted = crypt(true, url, lines.getBytes(StandardCharsets.UTF_8));
      } else throw new FosException(400, "INVALID_CONNECTION_ACTION");
    }
    db.update(
        "UPDATE tos_connection SET"
            + " endpoint=?,approved_host=?,header_names=?,encrypted_headers=?,revision=revision+1"
            + " WHERE id=1",
        url,
        approvedHost,
        names,
        encrypted);
    inbox.audit(actor, "TOS_CONNECTION", null, action, "OK");
  }

  @org.springframework.context.event.EventListener
  public void applySettings(ConfigUpdate change) {
    if (change.isTos()) rules = change.tos();
  }
}
