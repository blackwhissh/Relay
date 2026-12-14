package relay;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import java.io.*;
import java.time.*;
import java.util.*;

class Json {
  static final ObjectMapper JSON =
      new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

  static JsonNode parse(String input) {
    try {
      return JSON.readTree(input);
    } catch (IOException e) {
      throw new IllegalArgumentException("Invalid JSON");
    }
  }

  static JsonNode resource(String name) {
    try (var in = Json.class.getResourceAsStream("/" + name + ".json")) {
      return JSON.readTree(in);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  static ObjectNode obj(Object... pairs) {
    ObjectNode n = JSON.createObjectNode();
    for (int i = 0; i < pairs.length; i += 2)
      n.set((String) pairs[i], JSON.valueToTree(pairs[i + 1]));
    return n;
  }

  static String s(JsonNode n, String key) {
    return n.path(key).asText("");
  }

  static boolean flag(JsonNode n, String k) {
    return n.path(k).isBoolean() && n.path(k).booleanValue();
  }

  static void check(boolean ok, String message) {
    if (!ok) throw new IllegalArgumentException(message);
  }

  static ObjectNode find(JsonNode rows, String field, String value) {
    for (var row : rows) if (s(row, field).equals(value)) return (ObjectNode) row;
    throw new IllegalArgumentException("Unknown " + field + " " + value);
  }

  static String now() {
    return Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS).toString();
  }

  static LocalDate today() {
    return LocalDate.now(ZoneId.of(System.getenv().getOrDefault("RELAY_TZ", "Europe/Berlin")));
  }

  static LocalDate date(String v) {
    try {
      check(v.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}") && !v.startsWith("0000"), "Invalid date");
      return LocalDate.parse(v);
    } catch (DateTimeException e) {
      throw new IllegalArgumentException("Invalid date");
    }
  }

  static long version(JsonNode n) {
    var v = n.path("version");
    check(v.isIntegralNumber() && v.canConvertToLong(), "Read the board version first.");
    return v.longValue();
  }

  static ObjectNode pick(JsonNode n, String keys) {
    ObjectNode o = obj();
    for (String k : keys.split(" ")) if (n.has(k)) o.set(k, n.get(k));
    return o;
  }

  static void fields(JsonNode n, String allowed) {
    check(n.isObject() && pick(n, allowed).size() == n.size(), "Unexpected fields");
  }

  static String field(ObjectNode n, String k, int min, int max) {
    String v = s(n, k).strip();
    int size = v.codePointCount(0, v.length());
    check(n.path(k).isTextual() && size >= min && size <= max, "Invalid " + k);
    n.put(k, v);
    return v;
  }

  static List<String> strings(JsonNode n) {
    check(n.isArray(), "Expected a list");
    List<String> out = new ArrayList<>();
    for (var v : n) {
      check(v.isTextual(), "Expected text");
      out.add(v.textValue());
    }
    return out;
  }
}
