package relay;

import static relay.Json.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.regex.*;

/** GitHub Issues owns ticket content for projects with GitHub sync enabled. */
class GitIssues {
  private static final Pattern ID = Pattern.compile("<!-- relay-id: ([A-Z][A-Z0-9]+-[0-9]+) -->");
  private static final Pattern DATA = Pattern.compile("<!-- relay-ticket: ([A-Za-z0-9_-]+) -->");
  private static final Pattern FIELD = Pattern.compile("(?m)^Relay ([a-z ]+): (.*)$");
  private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

  static String token() throws Exception {
    String value = System.getenv("RELAY_GITHUB_TOKEN");
    if (value != null && !value.isBlank()) return value;
    String file = System.getenv().getOrDefault("RELAY_GITHUB_ENV_FILE", "/opt/relay/relay.env");
    return token(Path.of(file));
  }

  static String token(Path path) throws Exception {
    if (Files.isRegularFile(path))
      for (String line : Files.readAllLines(path, StandardCharsets.UTF_8))
        if (line.startsWith("RELAY_GITHUB_TOKEN="))
          return line.substring("RELAY_GITHUB_TOKEN=".length()).strip();
    return "";
  }

  JsonNode request(String repo, String suffix, String method, JsonNode body) throws Exception {
    String token = token();
    check(!token.isBlank(), "GitHub Issues need RELAY_GITHUB_TOKEN on the Relay server.");
    var builder = HttpRequest.newBuilder(URI.create("https://api.github.com/repos/" + repo + suffix))
        .timeout(Duration.ofSeconds(20))
        .header("Accept", "application/vnd.github+json")
        .header("Authorization", "Bearer " + token)
        .header("User-Agent", "relay-personal-board");
    builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody() :
        HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8));
    if (body != null) builder.header("Content-Type", "application/json");
    var response = client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    if (response.statusCode() < 200 || response.statusCode() >= 300)
      throw new IllegalArgumentException("GitHub Issues returned " + response.statusCode() + ". Check Issues permissions.");
    return parse(response.body());
  }

  static String body(JsonNode t) {
    var data = pick(t, "id description criteria status priority mode blocker depends steps due cycle sha");
    String encoded = Base64.getUrlEncoder().withoutPadding()
        .encodeToString(data.toString().getBytes(StandardCharsets.UTF_8));
    var text = new StringBuilder();
    text.append("<!-- relay-id: ").append(s(t, "id")).append(" -->\n");
    text.append("<!-- relay-ticket: ").append(encoded).append(" -->\n\n");
    text.append(s(t, "description"));
    if (!s(t, "criteria").isBlank()) text.append("\n\nAcceptance criteria\n\n").append(s(t, "criteria"));
    text.append("\n\nRelay status: ").append(s(t, "status"));
    text.append("\nRelay priority: ").append(s(t, "priority"));
    text.append("\nRelay work type: ").append(s(t, "mode"));
    if (!s(t, "cycle").isBlank()) text.append("\nRelay cycle: ").append(s(t, "cycle"));
    if (!s(t, "due").isBlank()) text.append("\nRelay due: ").append(s(t, "due"));
    return text.toString();
  }

  static ObjectNode ticket(JsonNode issue) {
    String raw = s(issue, "body");
    Matcher marker = ID.matcher(raw), encoded = DATA.matcher(raw);
    if (!marker.find()) return null;
    String id = marker.group(1);
    ObjectNode t = obj("id", id, "title", s(issue, "title").replaceFirst("^\\[" + Pattern.quote(id) + "\\] ", ""),
        "description", "", "criteria", "", "status", "To do", "priority", "Medium", "mode", "Manual",
        "blocker", "", "depends", List.of(), "steps", List.of(), "due", null, "cycle", "", "sha", "",
        "job", "", "comments", List.of());
    boolean canonical = encoded.find();
    if (canonical) {
      try {
        var saved = parse(new String(Base64.getUrlDecoder().decode(encoded.group(1)), StandardCharsets.UTF_8));
        fields(saved, "id description criteria status priority mode blocker depends steps due cycle sha");
        check(id.equals(s(saved, "id")), "Issue ticket ID changed.");
        t.setAll((ObjectNode) saved);
      } catch (RuntimeException e) {
        throw new IllegalArgumentException("Invalid Relay ticket metadata on GitHub Issue #" + issue.path("number").asInt());
      }
    }
    String visible = canonical ? raw.substring(encoded.end()).strip() :
        raw.replaceFirst("(?s)^<!-- relay-id: .*? -->\\s*", "").strip();
    String[] parts = visible.split("(?m)^Acceptance criteria\\s*$", 2);
    t.put("description", parts[0].split("(?m)^Relay status:", 2)[0].strip());
    t.put("criteria", parts.length > 1 ? parts[1].split("(?m)^Relay status:", 2)[0].strip() : "");
    Matcher field = FIELD.matcher(visible);
    while (field.find()) {
        String name = field.group(1), value = field.group(2).strip();
        switch (name) {
          case "status" -> t.put("status", value);
          case "priority" -> t.put("priority", value);
          case "work type" -> t.put("mode", value);
          case "cycle" -> t.put("cycle", value);
          case "due" -> t.put("due", value);
        }
    }
    if (s(issue, "state").equals("closed")) t.put("status", "Done");
    else if (s(t, "status").equals("Done")) t.put("status", "Review");
    t.put("issueNumber", issue.path("number").asInt());
    t.put("issueUrl", s(issue, "html_url"));
    return t;
  }

  private List<JsonNode> pages(String repo, String path) throws Exception {
    var rows = new ArrayList<JsonNode>();
    for (int page = 1; ; page++) {
      var batch = request(repo, path + "per_page=100&page=" + page, "GET", null);
      check(batch.isArray(), "Expected a GitHub list.");
      batch.forEach(rows::add);
      if (batch.size() < 100) return rows;
    }
  }

  List<ObjectNode> read(String repo) throws Exception {
    // Read oldest first so new issues and PRs don't shift earlier pages during a refresh.
    var issues = pages(repo, "/issues?state=all&sort=created&direction=asc&");
    var tickets = new ArrayList<ObjectNode>();
    for (var issue : issues) {
      if (issue.has("pull_request")) continue;
      var t = ticket(issue);
      if (t == null) continue;
      var list = t.putArray("comments");
      if (issue.path("comments").asInt(-1) != 0) {
        for (var c : pages(repo, "/issues/" + t.path("issueNumber").asInt() + "/comments?"))
          list.add(obj("text", s(c, "body"), "at", s(c, "created_at"), "url", s(c, "html_url")));
      }
      tickets.add(t);
    }
    tickets.sort(Comparator.comparingInt(t -> t.path("issueNumber").asInt()));
    return tickets;
  }

  void refresh(Store store, JsonNode project) throws Exception {
    String key = s(project, "key"), repo = s(project, "repo");
    long expected = version(store.read("board"));
    var remote = read(repo);
    try { store.modify(expected, board -> {
      var live = Board.project(board, key);
      if (!flag(live, "sync") || !s(live, "repo").equals(repo)) throw new Store.Conflict();
      for (var t : remote) {
        for (var old : live.withArray("tickets")) if (s(old, "id").equals(s(t, "id"))) {
          for (String field : List.of("job", "result", "run", "worker", "stage", "activity", "heartbeatAt", "leaseUntil"))
            if (old.has(field)) t.set(field, old.get(field));
          // Worker lifecycle is local until GitHub is patched; do not let a stale Issue body
          // wipe In progress / Review while a job or result is still on the board.
          if (s(old, "job").equals("running")) t.put("status", "In progress");
          else if (s(old, "status").equals("Review") && old.has("result") && !old.path("result").isNull())
            t.put("status", "Review");
          break;
        }
      }
      var tickets = JSON.valueToTree(remote);
      if (live.get("tickets").equals(tickets)) throw new Store.Conflict();
      live.set("tickets", tickets);
    }); } catch (Store.Conflict unchanged) {
      // The remote tickets already match the board, or the project changed during the read.
    }
  }

  void apply(ObjectNode before, ObjectNode after, JsonNode change) throws Exception {
    String op = s(change, "op"), key = s(change, "key");
    // worker_result must patch the Issue or the next refresh reloads Relay status: To do.
    if (!Set.of("ticket", "comment", "move", "worker_result").contains(op)) return;
    var p = Board.project(after, key);
    if (!flag(p, "sync")) return;
    String repo = s(p, "repo"), id = s(change, "tid");
    if (id.isEmpty() && op.equals("worker_result")) id = s(change.path("values"), "tid");
    var t = op.equals("ticket") && id.isEmpty() ? (ObjectNode) p.withArray("tickets").get(p.withArray("tickets").size() - 1) : Board.ticket(p, id);
    if (op.equals("comment")) {
      check(t.path("issueNumber").asInt() > 0, "Refresh GitHub Issues before commenting.");
      var comment = request(repo, "/issues/" + t.path("issueNumber").asInt() + "/comments", "POST",
          obj("body", s(change.path("values"), "text")));
      var latest = (ObjectNode) t.withArray("comments").get(t.withArray("comments").size() - 1);
      latest.put("url", s(comment, "html_url"));
      latest.put("at", s(comment, "created_at"));
      return;
    }
    var payload = obj("title", "[" + s(t, "id") + "] " + s(t, "title"), "body", body(t));
    JsonNode issue;
    if (t.path("issueNumber").asInt() > 0) {
      payload.put("state", Board.done(t) ? "closed" : "open");
      issue = request(repo, "/issues/" + t.path("issueNumber").asInt(), "PATCH", payload);
    } else issue = request(repo, "/issues", "POST", payload);
    t.put("issueNumber", issue.path("number").asInt());
    t.put("issueUrl", s(issue, "html_url"));
  }
}
