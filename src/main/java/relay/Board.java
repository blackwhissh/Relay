package relay;

import static relay.Json.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;
import java.time.Instant;
import java.util.regex.Pattern;

class Board {
  static final Pattern SENSITIVE =
      Pattern.compile(
          "\\b(deploy|publish|merge|production|credentials?|invoice|pay|approve|call|interview|decide|choose|legal|customer|send|delete|rotate|permission|secret|password)\\b",
          Pattern.CASE_INSENSITIVE);
  static final Pattern CODE =
      Pattern.compile(
          "\\b(implement|add|test|fix|improve|refactor|write|update|cache|build|create|export|validate|document|debug|rename|remove|render|migrate|support|integrate|parse)\\b",
          Pattern.CASE_INSENSITIVE);

  static ObjectNode project(JsonNode b, String key) {
    return find(b.path("projects"), "key", key);
  }

  static ObjectNode ticket(JsonNode p, String id) {
    return find(p.path("tickets"), "id", id);
  }

  static boolean done(JsonNode t) {
    return s(t, "status").equals("Done");
  }

  static boolean busy(JsonNode t) {
    return !s(t, "job").isEmpty();
  }

  static String agent(JsonNode p) {
    return Agents.normalize(s(p, "agent"));
  }

  static String mode(JsonNode t) {
    String value = s(t, "mode");
    return value.equals("Codex") || value.equals("Agent") ? "Agent" : "Manual";
  }

  static String classify(JsonNode t) {
    String text =
        s(t, "title") + " " + s(t, "description") + " " + s(t, "criteria") + " " + s(t, "blocker");
    if (SENSITIVE.matcher(text).find()) return "Manual";
    if (CODE.matcher(text).find() && !s(t, "criteria").isBlank()) return "Agent";
    return "Manual";
  }

  /** Short status for the board. Rejects paths, URLs and command-looking text. */
  static String activity(JsonNode v) {
    String text = field((ObjectNode) v, "activity", 0, 80);
    check(!text.contains("/") && !text.contains("\\") && !text.contains("://") && !text.contains("`"),
        "Invalid activity");
    return text;
  }

  /** Append sanitized live transcript lines from a heartbeat. */
  static void appendLive(ObjectNode target, JsonNode live) {
    check(live != null && live.isArray() && live.size() <= 80, "Invalid live");
    var ring = target.withArray("live");
    String previous = ring.isEmpty() ? "" : s(ring.get(ring.size() - 1), "message");
    for (var entry : live) {
      String message;
      if (entry.isTextual()) message = entry.asText("").strip();
      else if (entry.isObject()) message = s(entry, "message").strip();
      else throw new IllegalArgumentException("Invalid live");
      check(
          !message.isEmpty()
              && message.codePointCount(0, message.length()) <= 80
              && !message.contains("/")
              && !message.contains("\\")
              && !message.contains("://")
              && !message.contains("`"),
          "Invalid activity");
      if (message.equals(previous)) continue;
      ring.add(obj("message", message, "at", now()));
      previous = message;
    }
    while (ring.size() > 80) ring.remove(0);
  }

  static void event(ObjectNode p, String message) {
    var events = p.withArray("events");
    events.insert(0, obj("message", message, "at", now()));
    while (events.size() > 150) events.remove(150);
  }

  static List<String> blockers(JsonNode p, JsonNode t) {
    List<String> why = new ArrayList<>();
    if (!s(t, "blocker").isEmpty()) why.add(s(t, "blocker"));
    for (String id : strings(t.get("depends"))) if (!done(ticket(p, id))) why.add(id);
    return why;
  }

  static String reason(JsonNode p, JsonNode t) {
    if (!s(t, "status").equals("To do") || busy(t)) return "Already assigned or started";
    var why = blockers(p, t);
    if (!why.isEmpty()) return "Blocked by " + String.join(", ", why);
    if (!mode(t).equals("Agent")) return "Marked for manual work";
    return s(t, "criteria").isBlank() ? "Add acceptance criteria first" : "";
  }

  /** Auto-queue may run on Local or Cloud when the owner turns it on. Sample projects stay out. */
  static boolean autoQueueEnabled(JsonNode p) {
    String execution = s(p, "execution");
    return flag(p, "autoQueue")
        && !flag(p, "sample")
        && (execution.equals("Local") || execution.equals("Cloud"));
  }

  static int runningCount(JsonNode p) {
    int n = 0;
    for (var t : p.get("tickets")) if (s(t, "job").equals("running")) n++;
    return n;
  }

  static int priorityRank(JsonNode t) {
    return switch (s(t, "priority")) {
      case "High" -> 0;
      case "Low" -> 2;
      default -> 1;
    };
  }

  /** Queue every ready Agent ticket when Auto-queue is on (backfill + create/edit). */
  static void enqueueReady(ObjectNode p) {
    if (!autoQueueEnabled(p)) return;
    var ids = new ArrayList<String>();
    for (var row : p.get("tickets")) {
      var t = (ObjectNode) row;
      if (!reason(p, t).isEmpty()) continue;
      t.put("job", "queued");
      t.remove("result");
      ids.add(s(t, "id"));
    }
    if (!ids.isEmpty()) event(p, "Auto-queued for " + agent(p) + " · " + String.join(", ", ids));
  }

  static void settings(ObjectNode p, ObjectNode v) {
    fields(v, "key name description repo sync plan agent execution autoQueue model");
    var before = s(p, "repo");
    boolean sync = flag(p, "sync");
    String key = s(p, "key");
    p.setAll(v);
    if (!p.has("agent") || s(p, "agent").isBlank()) p.put("agent", "Codex");
    if (!p.has("execution")) p.put("execution", "Local");
    if (!p.has("autoQueue")) p.put("autoQueue", false);
    if (!p.has("model")) p.put("model", "");
    check(Set.of("Local", "Cloud").contains(s(p, "execution")), "Choose Local or Cloud execution.");
    check(p.get("autoQueue").isBoolean(), "Auto-queue must be true or false.");
    check(
        field(p, "key", 2, 8).matches("[A-Z][A-Z0-9]+")
            && (key.isEmpty() || key.equals(s(p, "key"))),
        "Invalid or changed project key");
    field(p, "name", 1, 65);
    field(p, "description", 0, 2000);
    field(p, "plan", 0, 6000);
    field(p, "model", 0, 120);
    check(Agents.known(s(p, "agent")), "Preferred agent must be one of " + Agents.NAMES);
    p.put("agent", Agents.normalize(s(p, "agent")));
    String repo = field(p, "repo", 0, 140);
    check(
        p.get("sync").isBoolean()
            && (repo.isEmpty()
                ? !flag(p, "sync")
                : repo.matches("[a-zA-Z0-9][a-zA-Z0-9-]{0,38}/[a-zA-Z0-9_.-]{1,100}")
                    && !repo.endsWith("/.")
                    && !repo.endsWith("/..")),
        "Provide a GitHub repository as owner/name to enable sync.");
    if (!before.equals(repo))
      for (var t : p.get("tickets")) {
        check(!busy(t), "Finish or cancel jobs before changing repositories.");
        ((ObjectNode) t).put("sha", "");
      }
    if (!key.isEmpty() && (!before.equals(repo) || sync != flag(p, "sync"))) {
      p.put("epoch", p.get("epoch").asLong() + 1);
      p.putObject("report");
    }
  }

  static void action(ObjectNode b, JsonNode request) {
    fields(request, "op key tid values ids version");
    for (String k : List.of("op", "key", "tid"))
      check(!request.has(k) || request.get(k).isTextual(), "Invalid " + k);
    String op = s(request, "op"), key = s(request, "key"), id = s(request, "tid");
    check(!request.has("values") || request.get("values").isObject(), "Invalid values");
    ObjectNode v = request.has("values") ? request.get("values").deepCopy() : obj();
    if (op.equals("new") || op.equals("sample")) {
      ObjectNode p;
      if (op.equals("sample")) p = Presentation.sample();
      else {
        p =
            obj(
                "description",
                "",
                "plan",
                "",
                "repo",
                "",
                "sync",
                false,
                "autoQueue",
                false,
                "agent",
                "Codex",
                "model",
                "",
                "sample",
                false,
                "epoch",
                0,
                "report",
                obj(),
                "events",
                List.of(),
                "tickets",
                List.of(),
                "cycles",
                List.of());
        settings(p, v);
        event(p, "Project created");
        enqueueReady(p);
      }
      for (var other : b.get("projects"))
        check(!other.get("key").equals(p.get("key")), "Project key already taken.");
      b.withArray("projects").add(p);
      return;
    }
    var p = project(b, key);
    switch (op) {
      case "project" -> {
        settings(p, v);
        event(p, "Project settings updated");
        enqueueReady(p);
      }
      case "cycle" -> {
        fields(v, "name start end");
        String name = field(v, "name", 1, 60);
        check(!date(s(v, "start")).isAfter(date(s(v, "end"))), "The cycle ends before it starts.");
        for (var c : p.get("cycles"))
          check(!s(c, "name").equals(name), "Choose a unique cycle name.");
        p.withArray("cycles").add(v);
        event(p, "Added " + name);
      }
      case "comment" -> {
        ticket(p, id)
            .withArray("comments")
            .add(obj("text", field(v, "text", 1, 2000), "at", now()));
        event(p, id + " · Comment added");
      }
      case "ticket" -> edit(p, id, v);
      case "move" -> move(p, id, v);
      case "queue" -> {
        var ids = strings(request.path("ids"));
        check(
            !ids.isEmpty() && new HashSet<>(ids).size() == ids.size(), "Select distinct tickets.");
        for (String ref : ids) {
          var t = ticket(p, ref);
          String why = reason(p, t);
          check(why.isEmpty(), ref + " · " + why);
          t.put("job", "queued");
          t.remove("result");
        }
        event(p, "Queued for " + agent(p) + " · " + String.join(", ", ids));
      }
      case "cancel" -> {
        var t = ticket(p, id);
        check(s(t, "job").equals("queued"), "Only waiting jobs can be cancelled.");
        t.put("job", "");
        event(p, id + " removed from queue");
      }
      case "git_request" -> {
        fields(v, "kind");
        String kind = field(v, "kind", 4, 4);
        check(Set.of("pull", "push").contains(kind), "Choose pull or push.");
        check(!s(p, "repo").isEmpty() && !flag(p, "sample"), "Link a real GitHub repository first.");
        for (var pending : p.withArray("gitRequests"))
          check(!s(pending, "status").equals("queued") && !s(pending, "status").equals("running"),
              "Another Git operation is waiting.");
        p.withArray("gitRequests").add(obj("id", Auth.random(8), "kind", kind, "status", "queued", "at", now(), "message", ""));
        event(p, "Requested local Git " + kind);
      }
      case "git_result" -> {
        fields(v, "id status message");
        String requestId = field(v, "id", 1, 50);
        String status = field(v, "status", 1, 20);
        check(Set.of("running", "passed", "failed").contains(status), "Invalid Git result.");
        var job = find(p.withArray("gitRequests"), "id", requestId);
        check(s(job, "status").equals(status.equals("running") ? "queued" : "running"), "Git request state changed.");
        job.put("status", status).put("message", field(v, "message", 0, 1000)).put("updatedAt", now());
        event(p, "Local Git " + s(job, "kind") + " · " + status);
      }
      case "claim" -> {
        fields(v, "run worker leaseSeconds execution");
        String execution = v.has("execution") ? s(v, "execution") : "Local";
        check(Set.of("Local", "Cloud").contains(execution), "Invalid execution location.");
        check(execution.equals(p.path("execution").asText("Local")), "Project uses another execution location.");
        String run = field(v, "run", 3, 80), worker = field(v, "worker", 1, 120);
        int lease = v.path("leaseSeconds").asInt();
        check(lease >= 30 && lease <= 3600, "Invalid lease duration.");
        check(runningCount(p) < 2, "No eligible queued ticket.");
        ObjectNode claimed = null;
        for (var candidate : p.get("tickets")) {
          if (s(candidate, "status").equals("To do") && s(candidate, "job").equals("queued")
              && blockers(p, candidate).isEmpty() && mode(candidate).equals("Agent")
              && !s(candidate, "criteria").isBlank()) {
            if (claimed == null
                || priorityRank(candidate) < priorityRank(claimed)
                || (priorityRank(candidate) == priorityRank(claimed)
                    && s(candidate, "id").compareTo(s(claimed, "id")) < 0))
              claimed = (ObjectNode) candidate;
          }
        }
        check(claimed != null, "No eligible queued ticket.");
        claimed.put("job", "running").put("status", "In progress").put("run", run)
            .put("worker", worker).put("stage", "Starting").put("activity", "Preparing the workspace")
            .put("heartbeatAt", now())
            .put("leaseUntil", Instant.now().plusSeconds(lease).toString())
            .putArray("live");
        event(p, run + " · hosted worker claimed " + s(claimed, "id"));
      }
      case "heartbeat" -> {
        fields(v, "tid run leaseSeconds stage activity live");
        var target = ticket(p, field(v, "tid", 1, 80));
        check(s(target, "run").equals(field(v, "run", 3, 80)) && s(target, "job").equals("running"), "Job ownership changed.");
        int lease = v.path("leaseSeconds").asInt();
        check(lease >= 30 && lease <= 3600, "Invalid lease duration.");
        String stage = v.has("stage") ? field(v, "stage", 0, 40) : "";
        check(stage.isEmpty() || Set.of("Starting", "Implementing", "Reviewing").contains(stage), "Invalid worker stage.");
        var targetObject = (ObjectNode) target;
        targetObject.put("leaseUntil", Instant.now().plusSeconds(lease).toString()).put("heartbeatAt", now());
        if (!stage.isEmpty() && !stage.equals(s(target, "stage"))) {
          targetObject.put("stage", stage);
          event(p, s(target, "id") + " · " + stage);
        }
        if (v.has("activity")) targetObject.put("activity", activity(v));
        if (v.has("live")) appendLive(targetObject, v.get("live"));
      }
      case "worker_result" -> {
        fields(v, "tid run state note");
        var target = ticket(p, field(v, "tid", 1, 80));
        check(s(target, "run").equals(field(v, "run", 3, 80)) && s(target, "job").equals("running"), "Job ownership changed.");
        String state = field(v, "state", 1, 20);
        check(Set.of("passed", "failed", "interrupted").contains(state), "Invalid worker result.");
        var targetObject = (ObjectNode) target;
        targetObject.put("job", "");
        String worker = s(target, "worker"), run = s(target, "run");
        targetObject.remove("run");
        targetObject.remove("worker");
        targetObject.remove("stage");
        targetObject.remove("activity");
        targetObject.remove("heartbeatAt");
        targetObject.remove("leaseUntil");
        targetObject.remove("live");
        targetObject.put("status", "Review").set("result", obj("state", state, "at", now(), "note", field(v, "note", 0, 4000), "worker", worker, "run", run, "agent", agent(p)));
        event(p, s(target, "id") + " · hosted worker " + state + " · Awaiting owner review");
      }
      case "recover_ticket" -> {
        fields(v, "tid");
        var target = (ObjectNode) ticket(p, field(v, "tid", 1, 80));
        check(s(target, "job").equals("running") && !s(target, "leaseUntil").isBlank(), "Ticket has no active lease.");
        check(Instant.parse(s(target, "leaseUntil")).isBefore(Instant.now()), "The worker lease is still active.");
        target.put("job", "queued");
        target.remove("run");
        target.remove("worker");
        target.remove("stage");
        target.remove("activity");
        target.remove("heartbeatAt");
        target.remove("leaseUntil");
        target.remove("live");
        event(p, s(target, "id") + " · expired worker lease recovered");
      }
      default -> throw new IllegalArgumentException("Unknown board action");
    }
  }

  // Keep the worker's creation order independent of the visual order.
  static void move(ObjectNode p, String id, ObjectNode v) {
    fields(v, "status before");
    var t = ticket(p, id);
    String status = field(v, "status", 1, 20);
    String before = field(v, "before", 0, 40);
    check(!busy(t), "Release the job before moving it.");
    if (!before.isEmpty()) {
      check(!before.equals(id) && s(ticket(p, before), "status").equals(status),
          "Invalid drop position.");
    }
    if (!status.equals(s(t, "status"))) edit(p, id, obj("status", status));
    else event(p, id + " reordered");

    var ids = new LinkedHashSet<>(strings(p.withArray("boardOrder")));
    for (var row : p.get("tickets")) ids.add(s(row, "id"));
    ids.remove(id);
    var order = new ArrayList<>(ids);
    order.add(before.isEmpty() ? order.size() : order.indexOf(before), id);
    p.set("boardOrder", JSON.valueToTree(order));
  }

  static void edit(ObjectNode p, String id, ObjectNode v) {
    fields(
        v, "title description criteria status priority mode blocker depends steps due cycle sha");
    boolean create = id.isEmpty();
    boolean modeProvided = v.has("mode");
    ObjectNode t;
    if (create) {
      int next = 1;
      for (var existing : p.get("tickets")) {
        String oldId = s(existing, "id");
        if (oldId.matches(java.util.regex.Pattern.quote(s(p, "key")) + "-[0-9]+"))
          next = Math.max(next, Integer.parseInt(oldId.substring(s(p, "key").length() + 1)) + 1);
      }
      id = s(p, "key") + "-" + next;
      t =
          obj(
              "id",
              id,
              "job",
              "",
              "description",
              "",
              "criteria",
              "",
              "status",
              "To do",
              "priority",
              "Medium",
              "mode",
              "Manual",
              "blocker",
              "",
              "cycle",
              "",
              "sha",
              "",
              "due",
              null,
              "comments",
              List.of(),
              "depends",
              List.of(),
              "steps",
              List.of());
      p.withArray("tickets").add(t);
    } else t = ticket(p, id);
    check(!busy(t), "Release the job before editing.");
    String reviewed = "description title criteria steps sha";
    var old = pick(t, reviewed).deepCopy();
    t.setAll(v);
    field(t, "title", 1, 150);
    field(t, "description", 0, 4000);
    field(t, "criteria", 0, 3000);
    field(t, "blocker", 0, 350);
    check(field(t, "sha", 0, 40).matches("([a-f0-9]{40})?"), "Invalid commit hash");
    if (create && !modeProvided) t.put("mode", classify(t));
    else t.put("mode", mode(t));
    check(
        Set.of("To do", "In progress", "Review", "Done").contains(s(t, "status"))
            && Set.of("High", "Medium", "Low").contains(s(t, "priority"))
            && Set.of("Agent", "Manual").contains(s(t, "mode")),
        "Invalid status, priority or mode");
    if (!field(t, "cycle", 0, 60).isEmpty()) find(p.get("cycles"), "name", s(t, "cycle"));
    if (!t.get("due").isNull()) date(s(t, "due"));
    check(
        t.get("steps").isArray() && t.get("steps").size() <= 60 && t.get("depends").size() <= 60,
        "Invalid steps or dependencies");
    for (var step : t.get("steps")) {
      fields(step, "text done");
      var item = (ObjectNode) step;
      field(item, "text", 1, 300);
      if (!item.has("done")) item.put("done", false);
      check(item.get("done").isBoolean(), "Invalid step");
    }
    if (!old.equals(pick(t, reviewed))) t.remove("result");
    var pending = new ArrayDeque<>(strings(t.get("depends")));
    Set<String> seen = new HashSet<>();
    while (!pending.isEmpty()) {
      String ref = pending.pop();
      check(!id.equals(ref), "Circular dependency");
      if (seen.add(ref)) pending.addAll(strings(ticket(p, ref).get("depends")));
    }
    if (done(t)) check(blockers(p, t).isEmpty(), "Resolve the blockers first.");
    else
      for (var other : p.get("tickets"))
        check(
            !(busy(other) || done(other)) || !strings(other.get("depends")).contains(id),
            "Reopen dependent tickets or release their jobs first.");
    event(p, id + (create ? " created" : " updated") + " · " + s(t, "title"));
    enqueueReady(p);
  }
}
