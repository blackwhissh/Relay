package relay;

import static relay.Json.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.*;
import java.net.http.*;
import java.time.*;
import java.util.*;

class Github {
  final Store store;
  final GitIssues issues;
  final HttpClient client =
      HttpClient.newBuilder()
          .connectTimeout(Duration.ofSeconds(12))
          .followRedirects(HttpClient.Redirect.NEVER)
          .build();

  Github(Store store) {
    this(store, new GitIssues());
  }

  Github(Store store, GitIssues issues) {
    this.store = store;
    this.issues = issues;
  }

  static class ApiError extends Exception {
    ApiError(int status) {
      super("GitHub returned " + status + ". Check permissions and rate limits.");
    }
  }

  JsonNode fetch(String path) throws Exception {
    var request =
        HttpRequest.newBuilder(URI.create("https://api.github.com/repos/" + path))
            .timeout(Duration.ofSeconds(12))
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "relay-personal-board");
    String token = System.getenv("RELAY_GITHUB_TOKEN");
    if (token != null && !token.isBlank()) request.header("Authorization", "Bearer " + token);
    var response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    if (response.statusCode() != 200) throw new ApiError(response.statusCode());
    return parse(response.body());
  }

  static String checks(JsonNode data) {
    var runs = data.has("workflow_runs") ? data.path("workflow_runs") : data.path("check_runs");
    var count = data.path("total_count");
    if (!runs.isArray()
        || !count.isIntegralNumber()
        || !count.canConvertToInt()
        || count.intValue() != runs.size()) return "Incomplete";
    if (runs.isEmpty()) return "No checks";
    boolean pending = false, success = true;
    for (var run : runs) {
      String outcome = s(run, "conclusion");
      if (Set.of("failure", "timed_out", "cancelled", "action_required", "startup_failure", "stale")
          .contains(outcome)) return "Failed";
      pending |= !s(run, "status").equals("completed");
      success &= outcome.equals("success");
    }
    return pending ? "Pending" : success ? "Passed" : "Inconclusive";
  }

  ObjectNode inspect(JsonNode p) throws Exception {
    String repo = s(p, "repo");
    var commits = fetch(repo + "/commits?per_page=5");
    check(commits.isArray(), "Invalid response");
    var report = obj();
    var list = report.putArray("commits");
    var results = report.putObject("checks");
    Set<String> refs = new LinkedHashSet<>();
    for (var c : commits) {
      String sha = s(c, "sha"),
          title = s(c.path("commit"), "message").lines().findFirst().orElse("");
      check(sha.matches("[a-f0-9]{40}"), "Invalid commit");
      if (list.isEmpty()) refs.add(sha);
      list.add(obj("sha", sha, "title", title.substring(0, Math.min(title.length(), 160))));
    }
    for (var t : p.get("tickets"))
      if (!Board.done(t) && !s(t, "sha").isEmpty()) refs.add(s(t, "sha"));
    for (String sha : refs) {
      try {
        results.put(sha, checks(fetch(repo + "/actions/runs?head_sha=" + sha + "&per_page=100")));
      } catch (InterruptedException e) {
        throw e;
      } catch (Exception e) {
        results.put(sha, "Unavailable");
      }
    }
    return report;
  }

  void poll(JsonNode p) throws Exception {
    String at = s(p.path("report"), "at");
    if (!flag(p, "sync")) return;
    var report = obj();
    try {
      issues.refresh(store, p);
      // A failed refresh isn't a completed hourly review. Clear it on the next successful poll.
      if (!p.path("report").has("error") && !at.isEmpty()
          && OffsetDateTime.parse(at).toInstant().plusSeconds(3600).isAfter(Instant.now()))
        return;
      report.setAll(inspect(Board.project(store.read("board"), s(p, "key"))));
    } catch (InterruptedException e) {
      throw e;
    } catch (Exception e) {
      report.put(
          "error",
          e instanceof ApiError ? e.getMessage() : "Could not read GitHub. Retrying on the next poll.");
    }
    report.put("at", now());
    try {
      store.modify(
          null,
          b -> {
            var live = Board.project(b, s(p, "key"));
            if (!flag(live, "sync")
                || live.get("epoch").asLong() != p.get("epoch").asLong()
                || !s(live.get("report"), "at").equals(at)) throw new Store.Conflict();
            report.set("feedback", Presentation.advice(live));
            live.set("report", report);
            Board.event(
                live,
                report.has("error")
                    ? "GitHub review unavailable"
                    : "Reviewed GitHub checks and deadlines");
          });
    } catch (Store.Conflict ignored) {
    }
  }

  void pollAll() {
    try {
      for (var p : store.read("board").get("projects"))
        if (flag(p, "sync")) poll(Board.project(store.read("board"), s(p, "key")));
    } catch (InterruptedException ex) {
      Thread.currentThread().interrupt();
    } catch (Exception ex) {
      System.err.println("Could not update GitHub reviews.");
    }
  }
}
