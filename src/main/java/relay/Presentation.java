package relay;

import static relay.Board.*;
import static relay.Json.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
    for (var p : b.get("projects")) {
      var project = (ObjectNode) p;
      project.put("agent", agent(p));
      for (var t : p.get("tickets")) {
        var ticket = (ObjectNode) t;
        ticket.put("mode", mode(t));
        ticket
            .put("ineligible", reason(p, t))
            .set("blockedBy", JSON.valueToTree(blockers(p, t)));
      }
      project.set("advice", advice(p));
    }
    return b;
  }

  record Tip(long rank, String id, String message) {}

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
