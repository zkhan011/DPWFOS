package com.dpw.fos.tos;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;

record SourceRow(JsonNode raw) {
  static final class Hold extends RuntimeException {
    Hold(String reason) {
      super(reason);
    }
  }

  String optional(String key) {
    if (key == null || key.isBlank()) return null;
    var value = raw.get(key);
    if (value == null || value.isNull()) return null;
    if (!value.isValueNode()) throw new Hold(key + ": expected scalar");
    return value.asText();
  }

  String require(String key) {
    var value = optional(key);
    if (value == null || value.isBlank())
      throw new Hold(key + ": required value or mapping missing");
    return value;
  }

  String status() {
    var first = optional("mi_status_code");
    var alias = optional("mis_status_code");
    if (first != null && alias != null && !alias.equals(first))
      throw new Hold("mi_status_code: conflicting mis_status_code");
    return first == null ? require("mis_status_code") : first;
  }

  OffsetDateTime revision(String field) {
    try {
      var value = OffsetDateTime.parse(require(field));
      if (value.getNano() % 1000 != 0 || value.getYear() < 1 || value.getYear() > 9999)
        throw new Hold(field + ": timestamp outside supported precision or year");
      return value;
    } catch (DateTimeParseException e) {
      throw new Hold(field + ": offset-aware revision required");
    }
  }

  Integer kilograms() {
    String weight = optional("gross_weight_in_mt");
    if (weight == null) return null;
    try {
      var tonnes = new BigDecimal(weight);
      if (tonnes.signum() < 0 || tonnes.scale() < -10 || tonnes.scale() > 1000)
        throw new ArithmeticException();
      return tonnes.movePointRight(3).intValueExact();
    } catch (ArithmeticException | NumberFormatException ex) {
      throw new Hold("gross_weight_in_mt: expected nonnegative whole kilograms within int range");
    }
  }
}
