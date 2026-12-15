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
      for (var t : p.get("tickets")) {
        var ticket = (ObjectNode) t;
        ticket.put("mode", mode(t));
        if (s(t, "job").equals("running") && s(t, "activity").isBlank()
            && s(t, "run").matches("cloud-[a-f0-9]{16}")) {
          Path runs = Path.of(System.getenv().getOrDefault("RELAY_CLOUD_ROOT", "/opt/relay-cloud"), "runs");
          Path log = runs.resolve(s(t, "run")).resolve(s(t, "stage").equals("Reviewing") ? "review.log" : "implementation.log");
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

  // Show only known event types. Commands, output and model messages stay on the worker.
  static String latestActivity(Path log) {
    try (var channel = Files.newByteChannel(log, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
      long start = Math.max(0, channel.size() - 65536);
      channel.position(start);
      ByteBuffer tail = ByteBuffer.allocate(65536);
      while (tail.hasRemaining() && channel.read(tail) > 0) {}
      String[] lines = StandardCharsets.UTF_8.decode(tail.flip()).toString().split("\n");
      for (int i = lines.length - 1; i >= (start == 0 ? 0 : 1); i--) {
        JsonNode event;
        try { event = parse(lines[i]); } catch (RuntimeException ignored) { continue; }
        var item = event.path("item");
        String type = s(event, "type");
        if (s(item, "type").equals("file_change") && type.equals("item.completed")) return "Updated files";
        if (!s(item, "type").equals("command_execution")) continue;
        if (type.equals("item.started")) return "Running a command";
        if (type.equals("item.completed") && item.path("exit_code").isInt()) {
          int exit = item.get("exit_code").intValue();
          return exit == 0 ? "Command succeeded" : "Command exited with code " + exit;
        }
      }
    } catch (IOException ignored) { /* A stage can be starting or its log may have rotated. */ }
    return "";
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
