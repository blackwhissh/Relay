package relay;

import static relay.Board.*;
import static relay.Json.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

class Presentation {
  // Atlas fixture dates are relative to 2000-01-01.
  static ObjectNode sample() {
    ObjectNode p = (ObjectNode) resource("atlas");
    long delta = today().toEpochDay() - date("2000-01-01").toEpochDay();
    for (var c : p.get("cycles"))
      for (String k : List.of("start", "end"))
        ((ObjectNode) c).put(k, date(s(c, k)).plusDays(delta).toString());
    for (var t : p.get("tickets")) {
      ((ObjectNode) t).put("due", date(s(t, "due")).plusDays(delta).toString());
      for (var c : t.get("comments")) ((ObjectNode) c).put("at", now());
    }
    p.putArray("events");
    event(p, "Example project created");
    return p;
  }

  static ObjectNode present(ObjectNode b) {
    b.put("today", today().toString());
    b.set("agents", JSON.valueToTree(Agents.NAMES));
    for (var p : b.get("projects")) {
      var project = (ObjectNode) p;
      project.put("agent", agent(p));
      project.put("autoQueue", flag(p, "autoQueue"));
      project.put("model", s(p, "model"));
      for (var t : p.get("tickets")) {
        var ticket = (ObjectNode) t;
        ticket.put("mode", mode(t));
        if (s(t, "job").equals("running") && s(t, "activity").isBlank()
            && s(t, "run").matches("cloud-[a-f0-9]{16}")) {
          Path log =
              cloudRuns()
                  .resolve(s(t, "run"))
                  .resolve(s(t, "stage").equals("Reviewing") ? "review.log" : "implementation.log");
          String seen = latestActivity(log);
          if (!seen.isBlank()) ticket.put("activity", seen);
        }
        ticket
            .put("ineligible", reason(p, t))
            .set("blockedBy", JSON.valueToTree(blockers(p, t)));
      }
      project.set("advice", advice(p));
    }
    return b;
  }

  record Tip(long rank, String id, String message) {}

  static Path cloudRuns() {
    String root =
        System.getProperty(
            "relay.cloud.root",
            System.getenv().getOrDefault("RELAY_CLOUD_ROOT", "/opt/relay-cloud"));
    return Path.of(root, "runs");
  }

  /**
   * Short safe status from an agent log. Codex JSONL and Cursor stream-json only — no paths,
   * commands, or raw model dumps.
   */
  static String latestActivity(Path log) {
    var events = liveEvents(log, 1);
    return events.isEmpty() ? "" : s(events.getLast(), "message");
  }

  /**
   * Chronological sanitized action lines from an agent log. Codex JSONL and Cursor stream-json
   * only — consecutive duplicates collapsed; never paths, URLs, commands, or raw dumps.
   */
  static List<ObjectNode> liveEvents(Path log, int max) {
    int limit = Math.max(1, Math.min(max, 80));
    var out = new ArrayList<ObjectNode>();
    try (var channel = Files.newByteChannel(log, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
      long start = Math.max(0, channel.size() - 65536);
      channel.position(start);
      ByteBuffer tail = ByteBuffer.allocate(65536);
      while (tail.hasRemaining() && channel.read(tail) > 0) {}
      String[] lines = StandardCharsets.UTF_8.decode(tail.flip()).toString().split("\n");
      String previous = "";
      for (int i = start == 0 ? 0 : 1; i < lines.length; i++) {
        JsonNode event;
        try {
          event = parse(lines[i]);
        } catch (RuntimeException ignored) {
          continue;
        }
        String seen = activityFromEvent(event);
        if (seen.isBlank() || seen.equals(previous)) continue;
        out.add(obj("message", seen));
        previous = seen;
      }
    } catch (IOException ignored) { /* A stage can be starting or its log may have rotated. */ }
    if (out.size() > limit) return new ArrayList<>(out.subList(out.size() - limit, out.size()));
    return out;
  }

  /** Browser live feed for one ticket — cloud logs on disk, otherwise the ticket live ring. */
  static ObjectNode liveView(ObjectNode board, String key, String tid) {
    var p = Board.project(board, key);
    var t = Board.ticket(p, tid);
    var result =
        obj(
            "tid",
            tid,
            "job",
            s(t, "job"),
            "stage",
            s(t, "stage"),
            "activity",
            s(t, "activity"),
            "heartbeatAt",
            s(t, "heartbeatAt"));
    var lines = result.putArray("lines");
    if (s(t, "job").equals("running") && s(t, "run").matches("cloud-[a-f0-9]{16}")) {
      Path log =
          cloudRuns()
              .resolve(s(t, "run"))
              .resolve(s(t, "stage").equals("Reviewing") ? "review.log" : "implementation.log");
      for (var line : liveEvents(log, 80)) lines.add(line);
    } else if (t.path("live").isArray()) {
      for (var line : t.get("live")) {
        String message = s(line, "message");
        if (!message.isBlank()) lines.add(obj("message", message, "at", s(line, "at")));
      }
    }
    return result;
  }

  static String activityFromEvent(JsonNode event) {
    if (event == null || !event.isObject()) return "";
    String type = s(event, "type");
    var item = event.path("item");
    if (s(item, "type").equals("file_change") && type.equals("item.completed")) return "Updated files";
    if (s(item, "type").equals("command_execution")) {
      if (type.equals("item.started")) return "Running a command";
      if (type.equals("item.completed") && item.path("exit_code").isInt()) {
        int exit = item.get("exit_code").intValue();
        return exit == 0 ? "Command succeeded" : "Command exited with code " + exit;
      }
    }
    if (type.equals("tool_call")) {
      String subtype = s(event, "subtype");
      var tool = event.path("tool_call");
      String kind = toolField(tool);
      if (subtype.equals("started")) {
        return switch (kind) {
          case "readToolCall", "lsToolCall", "globToolCall" -> "Reading files";
          case "writeToolCall", "editToolCall", "deleteToolCall" -> "Editing files";
          case "grepToolCall" -> "Searching the repo";
          case "shellToolCall" -> "Running a command";
          case "todoToolCall" -> "Updating the plan";
          default -> "Using a tool";
        };
      }
      if (subtype.equals("completed")) {
        return switch (kind) {
          case "readToolCall", "lsToolCall", "globToolCall" -> "Finished reading";
          case "writeToolCall", "editToolCall", "deleteToolCall" -> "Finished editing";
          case "grepToolCall" -> "Finished searching";
          case "shellToolCall" -> "Command finished";
          case "todoToolCall" -> "Updated the plan";
          default -> "Tool finished";
        };
      }
    }
    if (type.equals("assistant")) {
      String text = assistantText(event);
      return clipActivity(text);
    }
    if (type.equals("system") && s(event, "subtype").equals("init")) return "Agent session started";
    return "";
  }

  static String toolField(JsonNode tool) {
    if (tool == null || !tool.isObject()) return "";
    var names = tool.fieldNames();
    return names.hasNext() ? names.next() : "";
  }

  static String assistantText(JsonNode event) {
    var content = event.path("message").path("content");
    if (!content.isArray()) return s(event.path("message"), "content");
    var parts = new StringBuilder();
    for (var part : content)
      if (s(part, "type").equals("text") || part.path("text").isTextual())
        parts.append(s(part, "text"));
    return parts.toString();
  }

  /** Board activity rejects paths and shell-looking text. */
  static String clipActivity(String raw) {
    if (raw == null) return "";
    String text =
        raw.replace('\n', ' ')
            .replace('\r', ' ')
            .replace('`', '\'')
            .replace("://", " ")
            .replace('\\', ' ')
            .replace('/', ' ')
            .strip()
            .replaceAll("\\s+", " ");
    if (text.isBlank()) return "";
    int end = text.length();
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      if (c == '.' || c == '!' || c == '?') {
        end = i + 1;
        break;
      }
    }
    text = text.substring(0, Math.min(end, text.length())).strip();
    if (text.codePointCount(0, text.length()) > 80)
      text = text.substring(0, text.offsetByCodePoints(0, 77)) + "...";
    if (text.contains("/") || text.contains("\\") || text.contains("://") || text.contains("`"))
      return "";
    return text;
  }

  static JsonNode advice(JsonNode p) {
    var tips = new ArrayList<Tip>();
    var day = today();
    Map<String, Integer> counts = new HashMap<>();
    for (var t : p.get("tickets")) {
      if (done(t)) continue;
      counts.merge(s(t, "cycle"), 1, Integer::sum);
      String id = s(t, "id"), why = String.join(", ", blockers(p, t));
      long days =
          t.get("due").isNull()
              ? Long.MAX_VALUE
              : date(s(t, "due")).toEpochDay() - day.toEpochDay();
      if (days <= 2) {
        String urgency =
            days < 0
                ? "Overdue"
                : days == 0 ? "Due today" : days == 1 ? "Due in 1 day" : "Due in 2 days";
        tips.add(
            new Tip(
                days,
                id,
                urgency
                    + ". "
                    + (why.isEmpty() ? "Review scope and confirm the deadline" : "Resolve " + why)
                    + "."));
      } else if (!why.isEmpty()) tips.add(new Tip(3, id, "Unblock by resolving " + why + "."));
      if (Set.of("error", "failed").contains(s(t.path("result"), "state")))
        tips.add(new Tip(-10000, id, "Inspect the last run before retrying."));
    }
    for (var c : p.get("cycles")) {
      String name = s(c, "name"), end = s(c, "end");
      if (counts.containsKey(name) && !date(end).isAfter(day.plusDays(2)))
        tips.add(
            new Tip(
                1,
                "",
                name
                    + " ends "
                    + end
                    + " with "
                    + counts.get(name)
                    + " open. Adjust scope or move unfinished work."));
    }
    tips.sort(
        Comparator.comparingLong(Tip::rank).thenComparing(Tip::id).thenComparing(Tip::message));
    return JSON.valueToTree(tips.stream().map(t -> obj("id", t.id, "text", t.message)).toList());
  }
}
