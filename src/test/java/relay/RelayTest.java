package relay;

import static org.junit.jupiter.api.Assertions.*;
import static relay.Board.*;
import static relay.Json.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

class RelayTest {
  @TempDir Path temp;
  Store store;
  Bridge bridge;

  @BeforeEach
  void setup() throws Exception {
    store = new Store(temp.resolve("data"));
    bridge = new Bridge(store);
    bridge.call("create_project", obj("key", "PR", "name", "Test", "version", 0));
    change("project", "", obj("repo", "owner/repo"));
  }

  ObjectNode p() throws Exception {
    return project(store.read("board"), "PR");
  }

  void change(String op, String tid, ObjectNode values) throws Exception {
    store.modify(null, b -> action(b, obj("op", op, "key", "PR", "tid", tid, "values", values)));
  }

  void task(ObjectNode extra) throws Exception {
    ObjectNode values = obj("title", "Task", "criteria", "Tests pass", "mode", "Agent");
    values.setAll(extra);
    change("ticket", "", values);
  }

  @Test
  void githubIssueTicketRoundTripAndLegacyImport() throws Exception {
    task(obj("description", "Scope", "priority", "High", "due", "2026-12-18"));
    var local = ticket(p(), "PR-1");
    var issue = obj("number", 7, "html_url", "https://github.com/owner/repo/issues/7",
        "title", "[PR-1] Task", "body", GitIssues.body(local), "state", "open");
    var imported = GitIssues.ticket(issue);
    assertEquals("PR-1", s(imported, "id"));
    assertEquals("Scope", s(imported, "description"));
    assertEquals("High", s(imported, "priority"));
    assertEquals("2026-12-18", s(imported, "due"));
    assertEquals(7, imported.path("issueNumber").asInt());
    issue.put("body", GitIssues.body(local).replace("Relay status: To do", "Relay status: Review"));
    assertEquals("Review", s(GitIssues.ticket(issue), "status"));
    issue.put("state", "closed").put("title", "[PR-1] Renamed");
    assertEquals("Done", s(GitIssues.ticket(issue), "status"));
    assertEquals("Renamed", s(GitIssues.ticket(issue), "title"));

    issue.put("body", "<!-- relay-id: PR-1 -->\n\nLegacy scope\n\nAcceptance criteria\n\n- Pass\n\nRelay status: Review\nRelay priority: High\nRelay work type: Agent\nRelay due: 2026-12-18\n");
    issue.put("state", "open");
    var legacy = GitIssues.ticket(issue);
    assertEquals("Legacy scope", s(legacy, "description"));
    assertEquals("Review", s(legacy, "status"));
    assertEquals("Agent", s(legacy, "mode"));
  }

  @Test
  void githubTokenCanBeReadByHostedBridge() throws Exception {
    var file = temp.resolve("relay.env");
    Files.writeString(file, "RELAY_HOST=relay.example\nRELAY_GITHUB_TOKEN=github_pat_example\n");
    assertEquals("github_pat_example", GitIssues.token(file));
    assertEquals("", GitIssues.token(temp.resolve("absent.env")));
  }

  @Test
  void hostedWorkerClaimHeartbeatAndResultAreOwned() throws Exception {
    task(obj("mode", "Agent"));
    bridge.call("queue_tickets", obj("key", "PR", "version", version(store.read("board")), "ids", List.of("PR-1")));
    var claimed = bridge.call("claim_ticket", obj("key", "PR", "version", version(store.read("board")), "run", "run-1", "worker", "desktop", "leaseSeconds", 60));
    assertEquals("PR-1", s(ticket(p(), "PR-1"), "id"));
    assertEquals("running", s(ticket(p(), "PR-1"), "job"));
    assertThrows(IllegalArgumentException.class, () -> bridge.call("heartbeat_ticket", obj("key", "PR", "version", version(store.read("board")), "tid", "PR-1", "run", "other", "leaseSeconds", 60)));
    bridge.call("heartbeat_ticket", obj("key", "PR", "version", version(store.read("board")), "tid", "PR-1", "run", "run-1", "leaseSeconds", 60));
    bridge.call("report_ticket_result", obj("key", "PR", "version", version(store.read("board")), "tid", "PR-1", "run", "run-1", "state", "passed", "note", "Tests passed"));
    assertEquals("Review", s(ticket(p(), "PR-1"), "status"));
    assertEquals("passed", s(ticket(p(), "PR-1").path("result"), "state"));
    task(obj("title", "Second task", "mode", "Agent"));
    bridge.call("queue_tickets", obj("key", "PR", "version", version(store.read("board")), "ids", List.of("PR-2")));
    bridge.call("claim_ticket", obj("key", "PR", "version", version(store.read("board")), "run", "run-2", "worker", "desktop", "leaseSeconds", 30));
    store.modify(null, b -> ticket(project(b, "PR"), "PR-2").put("leaseUntil", "2000-01-01T00:00:00Z"));
    bridge.call("recover_ticket", obj("key", "PR", "version", version(store.read("board")), "tid", "PR-2"));
    assertEquals("queued", s(ticket(p(), "PR-2"), "job"));
  }

  @Test
  void hostedWorkerRetriesTransientReportsAndStopsOnPermanentErrors() throws Exception {
    var transientCalls = new int[] {0};
    HostedWorker.attempt("RL-13 · report", 4, 0, () -> {
      if (++transientCalls[0] < 3) throw new java.io.IOException("Hosted board did not respond.");
    });
    assertEquals(3, transientCalls[0]);

    var conflictCalls = new int[] {0};
    HostedWorker.attempt("RL-13 · report", 4, 0, () -> {
      if (++conflictCalls[0] == 1)
        throw new IllegalArgumentException("The board changed on another device. Reload before saving.");
    });
    assertEquals(2, conflictCalls[0]);

    var permanentCalls = new int[] {0};
    var rejected = assertThrows(IllegalArgumentException.class, () -> HostedWorker.attempt("RL-13 · report", 4, 0, () -> {
      permanentCalls[0]++;
      throw new IllegalArgumentException("Job ownership changed.");
    }));
    assertEquals(1, permanentCalls[0]);
    assertEquals("Job ownership changed.", rejected.getMessage());
    assertTrue(HostedWorker.retryable(new IllegalArgumentException("SSH bridge failed: reset")));
    assertFalse(HostedWorker.retryable(new IllegalArgumentException("Invalid note")));

    String note = HostedWorker.clip("x".repeat(4500));
    assertEquals(4000, note.codePointCount(0, note.length()));
    assertTrue(note.endsWith("..."));
    task(obj("mode", "Agent"));
    queue("PR-1");
    bridge.call("claim_ticket", obj("key", "PR", "version", version(store.read("board")), "run", "run-note", "worker", "desktop", "leaseSeconds", 60));
    var tooLong = assertThrows(IllegalArgumentException.class, () -> bridge.call("report_ticket_result",
        obj("key", "PR", "version", version(store.read("board")), "tid", "PR-1", "run", "run-note", "state", "failed", "note", "x".repeat(4001))));
    assertEquals("Invalid note", tooLong.getMessage());
    assertEquals("running", s(ticket(p(), "PR-1"), "job"));
    bridge.call("report_ticket_result", obj("key", "PR", "version", version(store.read("board")), "tid", "PR-1", "run", "run-note", "state", "failed", "note", note));
    assertEquals("Review", s(ticket(p(), "PR-1"), "status"));
    assertEquals(note, s(ticket(p(), "PR-1").path("result"), "note"));
  }

  @Test
  void ownerNoteKeepsShortReadableEvidence() {
    assertEquals("No test evidence was returned.", Runner.ownerNote(""));
    assertEquals("Tests passed for login cache.", Runner.ownerNote("Tests passed for login cache."));
    String noisy =
        "Reviewed changes.\nCommands on temp copy C:\\Users\\User\\AppData\\Local\\Temp\\x: mvn test\n"
            + "Suite passed.";
    String cleaned = Runner.ownerNote(noisy);
    assertTrue(cleaned.contains("Reviewed changes."));
    assertTrue(cleaned.contains("Suite passed."));
    assertFalse(cleaned.contains("C:\\Users\\"));
    assertTrue(Runner.ownerNote("x".repeat(900)).endsWith("..."));
    assertEquals(700, Runner.ownerNote("x".repeat(900)).codePointCount(0, Runner.ownerNote("x".repeat(900)).length()));
  }

  @Test
  void workerPromptsStayAgentAgnosticAndPointAtAgentsMd() {
    assertTrue(Runner.workerRules().contains("AGENTS.md"));
    assertFalse(Runner.workerRules().toLowerCase(Locale.ROOT).contains("codex only"));
    assertTrue(Runner.implementInstructions().contains("docs-only"));
    assertTrue(Runner.reviewInstructions().contains("supervisor"));
  }

  @Test
  void noChangesHintDetectsUsageLimit() throws Exception {
    Path log = temp.resolve("implementation.log");
    Files.writeString(
        log, "ActionRequiredError: Increase limits\nYou're out of usage. Switch to Auto\n");
    assertTrue(Runner.noChangesHint(log).contains("usage limit"));
    Path auth = temp.resolve("auth.log");
    Files.writeString(auth, "Error: authentication required\nnot logged in\n");
    assertTrue(Runner.noChangesHint(auth).contains("authentication failed"));
    assertTrue(Runner.noChangesHint(temp.resolve("missing.txt")).contains("No working-tree changes"));
    assertEquals("Stages: implement 52s, review 81s", Runner.stageTimings(52, 81L));
    assertEquals("Stages: implement 4s", Runner.stageTimings(4, null));
    assertFalse(Runner.stageTimings(4, 5L).contains("/") || Runner.stageTimings(4, 5L).contains("\\"));
  }

  @Test
  void implementUsageFailureSkipsReviewAndRecordsStageTime() throws Exception {
    Path repo = Files.createDirectory(temp.resolve("usage-source"));
    Runner.git(repo, "init");
    Files.writeString(repo.resolve("a.txt"), "initial");
    Runner.git(repo, "add", "a.txt");
    Runner.git(repo, "-c", "user.name=test", "-c", "user.email=test@example.invalid", "commit", "-m", "fixture");
    var stages = new java.util.ArrayList<String>();
    var runner =
        new Runner() {
          @Override
          void invoke(String exe, Path code, String prompt, Path out, Path schema) throws Exception {
            if (schema != null) throw new AssertionError("Review must not start after a usage failure");
            Files.writeString(out, "ActionRequiredError: Increase limits\nYou're out of usage.\n");
          }
        };
    Path folder = temp.resolve("usage-run");
    var result = runner.execute("Codex", "stub", repo, obj("id", "PR-1"), folder, stages::add);
    assertEquals("error", result.state());
    assertTrue(result.note().contains("usage limit"));
    assertTrue(result.note().contains("Stages: implement "));
    assertFalse(result.note().contains("review "));
    assertEquals(List.of("Implementing"), stages);
  }

  @Test
  void parseReviewAcceptsPlainAndCursorEnvelopeJson() throws Exception {
    var plain = Runner.parseReview(obj("verdict", "pass", "evidence", "ok", "tests_run", true).toString());
    assertEquals("pass", s(plain, "verdict"));
    assertTrue(flag(plain, "tests_run"));

    String envelope =
        obj(
                "type",
                "result",
                "subtype",
                "success",
                "result",
                "Notes before the object. "
                    + obj("verdict", "pass", "evidence", "Doc changed; git diff --check passed", "tests_run", true)
                    + " trailing text")
            .toString();
    var nested = Runner.parseReview(envelope);
    assertEquals("pass", s(nested, "verdict"));
    assertTrue(flag(nested, "tests_run"));
    assertTrue(s(nested, "evidence").contains("Doc changed"));

    String stream =
        obj("type", "system", "subtype", "init").toString()
            + "\n"
            + obj(
                    "type",
                    "assistant",
                    "message",
                    obj(
                        "role",
                        "assistant",
                        "content",
                        List.of(
                            obj(
                                "type",
                                "text",
                                "text",
                                obj(
                                        "verdict",
                                        "pass",
                                        "evidence",
                                        "Stream review ok",
                                        "tests_run",
                                        true)
                                    .toString()))))
                .toString()
            + "\n"
            + obj(
                    "type",
                    "result",
                    "subtype",
                    "success",
                    "result",
                    "Preamble "
                        + obj("verdict", "pass", "evidence", "Stream review ok", "tests_run", true))
                .toString();
    var fromStream = Runner.parseReview(stream);
    assertEquals("pass", s(fromStream, "verdict"));
    assertTrue(s(fromStream, "evidence").contains("Stream review ok"));

    assertEquals("Cursor", Agents.normalize("cursor"));
    assertEquals(List.of("Codex", "Cursor"), Agents.NAMES);
    assertEquals("Cursor", Agents.adapter("Cursor").id());
    assertThrows(IllegalArgumentException.class, () -> Agents.adapter("unknown"));
    assertThrows(IllegalArgumentException.class, () -> Agents.normalize("Claude"));
    assertTrue(Agents.adapter("Codex").cloudSupported());
    assertTrue(Agents.adapter("Cursor").cloudSupported());
  }

  @Test
  void cursorProcessUsesVersionedNodeEntrypointOnWindows() throws Exception {
    assertTrue(Runner.cursorVersionRank("2026.12.10-abc") > Runner.cursorVersionRank("2026.12.9-def"));
    Path root = temp.resolve("cursor-agent");
    Path old = Files.createDirectories(root.resolve("versions").resolve("2026.12.9-aaaaaaa"));
    Path newest = Files.createDirectories(root.resolve("versions").resolve("2026.12.10-bbbbbbb"));
    Files.writeString(old.resolve("node.exe"), "old");
    Files.writeString(old.resolve("index.js"), "old");
    Files.writeString(newest.resolve("node.exe"), "new");
    Files.writeString(newest.resolve("index.js"), "new");
    Path shim = Files.writeString(root.resolve("agent.cmd"), "@echo off\r\n");
    var launch = Runner.cursorProcess(shim.toString());
    assertEquals(2, launch.size());
    assertEquals(newest.resolve("node.exe").toAbsolutePath().normalize(), Path.of(launch.get(0)));
    assertEquals(newest.resolve("index.js").toAbsolutePath().normalize(), Path.of(launch.get(1)));
    Path plain = Files.writeString(temp.resolve("plain-agent"), "x");
    assertEquals(List.of(plain.toAbsolutePath().normalize().toString()),
        Runner.cursorProcess(plain.toString()));
  }

  @Test
  void liveActivityIsStoredOnHeartbeatAndClearedWithResult() throws Exception {
    task(obj("mode", "Agent"));
    queue("PR-1");
    bridge.call("claim_ticket", obj("key", "PR", "version", version(store.read("board")), "run", "run-live",
        "worker", "desktop", "leaseSeconds", 60, "execution", "Local"));
    assertEquals("Preparing the workspace", s(ticket(p(), "PR-1"), "activity"));
    assertTrue(ticket(p(), "PR-1").path("live").isArray());
    bridge.call("heartbeat_ticket", obj("key", "PR", "version", version(store.read("board")), "tid", "PR-1",
        "run", "run-live", "leaseSeconds", 60, "stage", "Implementing", "activity", "Editing the checkout",
        "live", List.of("Editing files", "Running a command")));
    assertEquals("Implementing", s(ticket(p(), "PR-1"), "stage"));
    assertEquals("Editing the checkout", s(ticket(p(), "PR-1"), "activity"));
    assertEquals(2, ticket(p(), "PR-1").get("live").size());
    assertEquals("Editing files", s(ticket(p(), "PR-1").get("live").get(0), "message"));
    assertThrows(IllegalArgumentException.class, () -> bridge.call("heartbeat_ticket",
        obj("key", "PR", "version", version(store.read("board")), "tid", "PR-1", "run", "run-live",
            "leaseSeconds", 60, "activity", "Opened D:/Java/Relay/secret.env")));
    assertThrows(IllegalArgumentException.class, () -> bridge.call("heartbeat_ticket",
        obj("key", "PR", "version", version(store.read("board")), "tid", "PR-1", "run", "run-live",
            "leaseSeconds", 60, "live", List.of("Opened D:/secret.env"))));
    assertEquals("Editing the checkout", s(ticket(p(), "PR-1"), "activity"));
    assertEquals("Editing the checkout", HostedWorker.phrase("Implementing"));
    assertEquals("Checking the change", HostedWorker.phrase("Reviewing"));
    bridge.call("report_ticket_result", obj("key", "PR", "version", version(store.read("board")), "tid", "PR-1",
        "run", "run-live", "state", "passed", "note", "Tests passed"));
    assertEquals("", s(ticket(p(), "PR-1"), "activity"));
    assertTrue(ticket(p(), "PR-1").path("live").isMissingNode());
    assertEquals("passed", s(ticket(p(), "PR-1").path("result"), "state"));
    assertFalse(s(ticket(p(), "PR-1").path("result"), "at").isBlank());
  }

  @Test
  void liveEventsReturnsChronologicalSanitizedLines() throws Exception {
    Path log = temp.resolve("stream.log");
    Files.writeString(
        log,
        "{\"type\":\"system\",\"subtype\":\"init\"}\n"
            + "{\"type\":\"tool_call\",\"subtype\":\"started\",\"tool_call\":{\"editToolCall\":{}}}\n"
            + "{\"type\":\"tool_call\",\"subtype\":\"started\",\"tool_call\":{\"editToolCall\":{}}}\n"
            + "{\"type\":\"item.started\",\"item\":{\"type\":\"command_execution\",\"command\":\"secret\"}}\n");
    var lines = Presentation.liveEvents(log, 80);
    assertEquals(
        List.of("Agent session started", "Editing files", "Running a command"),
        lines.stream().map(n -> s(n, "message")).toList());
    assertEquals("Running a command", Presentation.latestActivity(log));
    assertTrue(lines.stream().noneMatch(n -> s(n, "message").contains("secret")));
  }

  @Test
  void liveEndpointServesSanitizedLines() throws Exception {
    task(obj("mode", "Agent"));
    queue("PR-1");
    bridge.call(
        "claim_ticket",
        obj(
            "key",
            "PR",
            "version",
            version(store.read("board")),
            "run",
            "cloud-0123456789abcdef",
            "worker",
            "cloud",
            "leaseSeconds",
            60,
            "execution",
            "Local"));
    Path root = temp.resolve("cloud-root");
    Path runDir = Files.createDirectories(root.resolve("runs").resolve("cloud-0123456789abcdef"));
    Files.writeString(
        runDir.resolve("implementation.log"),
        "{\"type\":\"tool_call\",\"subtype\":\"started\",\"tool_call\":{\"shellToolCall\":{}}}\n"
            + "{\"type\":\"tool_call\",\"subtype\":\"completed\",\"tool_call\":{\"shellToolCall\":{}}}\n");
    System.setProperty("relay.cloud.root", root.toString());
    try (var web = new Web(store, "", 0);
        var client = HttpClient.newHttpClient()) {
      web.auth.password("live password");
      web.start();
      URI base = URI.create("http://127.0.0.1:" + web.server.getAddress().getPort());
      var handler = HttpResponse.BodyHandlers.ofString();
      assertEquals(401, client.send(HttpRequest.newBuilder(base.resolve("/live?key=PR&tid=PR-1")).build(), handler).statusCode());
      var login =
          client.send(
              HttpRequest.newBuilder(base.resolve("/login"))
                  .header("X-Relay", "1")
                  .POST(HttpRequest.BodyPublishers.ofString(obj("password", "live password").toString()))
                  .build(),
              handler);
      String cookie = login.headers().firstValue("Set-Cookie").orElseThrow().split(";")[0];
      var live =
          client.send(
              HttpRequest.newBuilder(base.resolve("/live?key=PR&tid=PR-1")).header("Cookie", cookie).build(),
              handler);
      assertEquals(200, live.statusCode());
      var body = parse(live.body());
      assertEquals("PR-1", s(body, "tid"));
      assertEquals(2, body.get("lines").size());
      assertEquals("Running a command", s(body.get("lines").get(0), "message"));
      assertEquals("Command finished", s(body.get("lines").get(1), "message"));
    } finally {
      System.clearProperty("relay.cloud.root");
    }
  }

  @Test
  void githubIssueWritesAreAtomicWithBoard() throws Exception {
    change("project", "", obj("sync", true));
    var issues = new GitIssues() {
      boolean fail;
      @Override JsonNode request(String repo, String suffix, String method, JsonNode body) {
        assertEquals("owner/repo", repo);
        if (fail) throw new IllegalArgumentException("GitHub unavailable");
        if (method.equals("POST") && suffix.equals("/issues"))
          return obj("number", 9, "html_url", "https://github.com/owner/repo/issues/9");
        if (method.equals("POST") && suffix.endsWith("/comments"))
          return obj("created_at", "2026-12-14T10:00:00Z", "html_url", "https://github.com/owner/repo/issues/9#issuecomment-1");
        if (method.equals("PATCH")) return obj("number", 9, "html_url", "https://github.com/owner/repo/issues/9");
        throw new AssertionError(method + " " + suffix);
      }
    };
    var create = obj("op", "ticket", "key", "PR", "tid", "", "values",
        obj("title", "Issue backed task", "criteria", "Checks pass"));
    store.modifyExternal(version(store.read("board")), b -> action(b, create),
        (before, after) -> issues.apply(before, after, create));
    assertEquals(9, ticket(p(), "PR-1").path("issueNumber").asInt());
    var comment = obj("op", "comment", "key", "PR", "tid", "PR-1", "values", obj("text", "Progress"));
    store.modifyExternal(version(store.read("board")), b -> action(b, comment),
        (before, after) -> issues.apply(before, after, comment));
    assertEquals(1, ticket(p(), "PR-1").path("comments").size());
    long before = version(store.read("board"));
    issues.fail = true;
    var edit = obj("op", "ticket", "key", "PR", "tid", "PR-1", "values", obj("title", "Changed"));
    assertThrows(IllegalArgumentException.class,
        () -> store.modifyExternal(before, b -> action(b, edit),
            (old, after) -> issues.apply(old, after, edit)));
    assertEquals(before, version(store.read("board")));
    assertEquals("Issue backed task", s(ticket(p(), "PR-1"), "title"));
  }

  @Test
  void githubRefreshKeepsReviewAfterWorkerResult() throws Exception {
    change("project", "", obj("sync", true));
    task(obj("mode", "Agent", "title", "Canary", "criteria", "Doc updated"));
    store.modify(
        null,
        b -> {
          var t = (ObjectNode) ticket(project(b, "PR"), "PR-1");
          t.put("issueNumber", 11).put("issueUrl", "https://github.com/owner/repo/issues/11");
        });
    queue("PR-1");
    bridge.call(
        "claim_ticket",
        obj(
            "key",
            "PR",
            "version",
            version(store.read("board")),
            "run",
            "run-sync",
            "worker",
            "desktop",
            "leaseSeconds",
            60));
    var patched = new java.util.concurrent.atomic.AtomicReference<String>();
    var issues =
        new GitIssues() {
          @Override
          JsonNode request(String repo, String suffix, String method, JsonNode body) {
            if (method.equals("PATCH")) {
              patched.set(s(body, "body"));
              return obj("number", 11, "html_url", "https://github.com/owner/repo/issues/11");
            }
            throw new AssertionError(method + " " + suffix);
          }

          @Override
          List<ObjectNode> read(String repo) throws Exception {
            var stale = ((ObjectNode) Board.ticket(p(), "PR-1")).deepCopy();
            stale.put("status", "To do").put("job", "");
            stale.remove("result");
            stale.remove("run");
            stale.remove("worker");
            stale.remove("stage");
            return List.of(stale);
          }
        };
    var report =
        obj(
            "op",
            "worker_result",
            "key",
            "PR",
            "tid",
            "PR-1",
            "values",
            obj("tid", "PR-1", "run", "run-sync", "state", "passed", "note", "ok"));
    store.modifyExternal(
        version(store.read("board")),
        b -> action(b, report),
        (before, after) -> issues.apply(before, after, report));
    assertEquals("Review", s(ticket(p(), "PR-1"), "status"));
    assertTrue(patched.get().contains("Relay status: Review"));

    issues.refresh(store, p());
    assertEquals("Review", s(ticket(p(), "PR-1"), "status"));
    assertEquals("passed", s(ticket(p(), "PR-1").path("result"), "state"));
  }

  void queue(String... ids) throws Exception {
    bridge.call(
        "queue_tickets", obj("key", "PR", "version", version(store.read("board")), "ids", ids));
  }

  @Test
  void dependenciesAndAtomicBatch() throws Exception {
    task(obj());
    task(obj("depends", List.of("PR-1")));
    assertThrows(IllegalArgumentException.class, () -> queue("PR-1", "PR-2"));
    assertFalse(busy(ticket(p(), "PR-1")));
    assertThrows(
        IllegalArgumentException.class,
        () -> change("ticket", "PR-1", obj("depends", List.of("PR-2"))));
    change("ticket", "PR-1", obj("status", "Done"));
    queue("PR-2");
    assertThrows(
        IllegalArgumentException.class, () -> change("ticket", "PR-1", obj("status", "Review")));
    assertThrows(
        IllegalArgumentException.class, () -> change("ticket", "PR-2", obj("title", "Replace")));
    change("cancel", "PR-2", obj());
    change("ticket", "PR-1", obj("status", "Review"));
  }

  @Test
  void eligibility() throws Exception {
    int i = 0;
    for (var values :
        List.of(obj("criteria", " "), obj("mode", "Manual"), obj("blocker", "wait"))) {
      task(values);
      String id = "PR-" + ++i;
      assertThrows(IllegalArgumentException.class, () -> queue(id));
    }
    assertThrows(IllegalArgumentException.class, () -> task(obj("job", "running")));
    assertThrows(
        IllegalArgumentException.class, () -> change("project", "", obj("repo", "owner/..")));
  }

  @Test
  void preferredAgentAndGeneratedWorkType() throws Exception {
    assertEquals("Codex", agent(p()));
    change("project", "", obj("agent", "Cursor"));
    assertEquals("Cursor", agent(p()));
    assertThrows(
        IllegalArgumentException.class, () -> change("project", "", obj("agent", "Claude")));

    change("ticket", "", obj("title", "Implement login cache", "criteria", "Tests pass"));
    assertEquals("Agent", s(ticket(p(), "PR-1"), "mode"));
    change(
        "ticket",
        "",
        obj("title", "Approve customer invoice", "criteria", "Owner confirms", "mode", "Manual"));
    assertEquals("Manual", s(ticket(p(), "PR-2"), "mode"));
    change("ticket", "", obj("title", "Legacy", "criteria", "ok", "mode", "Codex"));
    assertEquals("Agent", s(ticket(p(), "PR-3"), "mode"));
    queue("PR-1");
    assertTrue(s(p().get("events").get(0), "message").contains("Queued for Cursor"));
  }

  @Test
  void autoQueueReadyTicketsAndClaimPriorityCap() throws Exception {
    assertFalse(flag(p(), "autoQueue"));
    change(
        "ticket",
        "",
        obj("title", "Implement alpha", "criteria", "Tests pass", "mode", "Agent", "priority", "Low"));
    change(
        "ticket",
        "",
        obj("title", "Implement beta", "criteria", "Tests pass", "mode", "Agent", "priority", "High"));
    change(
        "ticket",
        "",
        obj("title", "Approve invoice", "criteria", "Owner confirms", "mode", "Manual"));
    change("ticket", "", obj("title", "Blocked agent", "criteria", "ok", "mode", "Agent", "blocker", "Waiting"));
    assertEquals("", s(ticket(p(), "PR-1"), "job"));
    change("project", "", obj("autoQueue", true));
    assertTrue(flag(p(), "autoQueue"));
    assertEquals("queued", s(ticket(p(), "PR-1"), "job"));
    assertEquals("queued", s(ticket(p(), "PR-2"), "job"));
    assertEquals("", s(ticket(p(), "PR-3"), "job"));
    assertEquals("", s(ticket(p(), "PR-4"), "job"));
    assertTrue(s(p().get("events").get(0), "message").contains("Auto-queued"));

    change("ticket", "PR-4", obj("blocker", ""));
    assertEquals("queued", s(ticket(p(), "PR-4"), "job"));

    change("project", "", obj("execution", "Cloud", "autoQueue", true));
    change(
        "ticket",
        "",
        obj("title", "Cloud only agent", "criteria", "ok", "mode", "Agent", "priority", "Medium"));
    assertEquals("queued", s(ticket(p(), "PR-5"), "job"));
    change(
        "ticket",
        "",
        obj("title", "Cloud manual", "criteria", "Owner confirms", "mode", "Manual"));
    assertEquals("", s(ticket(p(), "PR-6"), "job"));
    change("project", "", obj("execution", "Local", "autoQueue", true));
    assertEquals("queued", s(ticket(p(), "PR-5"), "job"));

    bridge.call(
        "claim_ticket",
        obj(
            "key",
            "PR",
            "version",
            version(store.read("board")),
            "run",
            "run-hi",
            "worker",
            "desktop",
            "leaseSeconds",
            60));
    assertEquals("running", s(ticket(p(), "PR-2"), "job"));
    bridge.call(
        "claim_ticket",
        obj(
            "key",
            "PR",
            "version",
            version(store.read("board")),
            "run",
            "run-mid",
            "worker",
            "desktop",
            "leaseSeconds",
            60));
    assertEquals("running", s(ticket(p(), "PR-4"), "job"));
    assertEquals("queued", s(ticket(p(), "PR-1"), "job"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            bridge.call(
                "claim_ticket",
                obj(
                    "key",
                    "PR",
                    "version",
                    version(store.read("board")),
                    "run",
                    "run-3",
                    "worker",
                    "desktop",
                    "leaseSeconds",
                    60)));
  }

  @Test
  void cyclesAndAtlas() throws Exception {
    String day = today().toString();
    change("cycle", "", obj("name", "One", "start", day, "end", day));
    task(obj("due", day, "cycle", "One"));
    assertEquals(2, Presentation.advice(p()).size());
    assertThrows(IllegalArgumentException.class, () -> task(obj("cycle", "Missing")));
    change("sample", "", obj());
    var atlas = project(store.read("board"), "AT");
    assertEquals(day, s(ticket(atlas, "AT-4"), "due"));
    assertThrows(IllegalArgumentException.class, () -> Runner.validate(atlas, temp));
  }

  @Test
  void boardUiPrefersLatestOverlappingCycle() throws Exception {
    String js = Files.readString(Path.of("ui/app.js"));
    assertTrue(js.contains("const activeCycle="));
    assertTrue(js.contains("c.start>=best.start?c:best"));
    assertTrue(js.contains("date(c.start)} – ${date(c.end)}"));
    assertTrue(js.contains("cycle=e.target.value;render()"));
    assertTrue(js.contains("!cycle||t.cycle===cycle"));
    assertTrue(js.contains("live?key="));
    assertTrue(js.contains("live-feed"));
    assertTrue(js.contains("API keys"));
    assertTrue(js.contains("name=\"model\"") || js.contains("'model'"));
    assertTrue(js.contains("activeRun||queuePanel?2000"));
  }

  @Test
  void boardUiCanRunAgentWithoutEmbeddedChat() throws Exception {
    String js = Files.readString(Path.of("ui/app.js"));
    assertTrue(js.contains("Copy brief for Cloud Agent"));
    assertTrue(js.contains("Optional unattended workers (advanced)"));
    assertTrue(js.contains("This site has no AI chat"));
    assertTrue(js.contains("Run Agent"));
    assertTrue(js.contains("data-act=\"run:"));
    assertTrue(js.contains("data-act=\"enqueue\""));
    assertTrue(js.contains("Select tickets"));
    assertTrue(js.contains("Agent ticket checklist"));
    assertTrue(js.contains("id=\"mode-hint\""));
    assertTrue(js.contains("box.hidden=form.elements.mode.value!=='Agent'"));
    assertTrue(js.contains("Local or Cloud worker"));
    assertFalse(js.contains("Local only"));
    assertTrue(js.contains("Issue: ${t.issueUrl}"));
    assertTrue(Files.isRegularFile(Path.of("docs/cloud-agents.md")));
    String docs = Files.readString(Path.of("docs/cloud-agents.md"));
    assertTrue(docs.contains("No AI chat in the Relay website"));
    assertTrue(docs.contains("Run Agent"));
  }

  @Test
  void mcpEditsAndConflicts() throws Exception {
    assertEquals(
        14, bridge.respond(obj("id", 1, "method", "tools/list")).at("/result/tools").size());
    assertNull(bridge.respond(obj("method", "notifications/initialized")));
    var args = obj("key", "PR", "version", 2, "values", obj("title", "Hello"));
    bridge.call("save_ticket", args);
    assertThrows(
        Store.Conflict.class, () -> new Bridge(new Store(store.data)).call("save_ticket", args));
    bridge.call("add_comment", obj("key", "PR", "version", 3, "tid", "PR-1", "text", "✓"));
    assertEquals(
        "✓",
        bridge
            .call("read_board", obj("key", "PR"))
            .at("/project/tickets/0/comments/0/text")
            .asText());
  }

  @Test
  void localGitRequestsHaveOneClaimAndVisibleResult() throws Exception {
    change("git_request", "", obj("kind", "pull"));
    var jobs = p().get("gitRequests");
    String id = s(jobs.get(0), "id");
    assertEquals("queued", s(jobs.get(0), "status"));
    assertThrows(IllegalArgumentException.class,
        () -> change("git_request", "", obj("kind", "push")));
    bridge.call("report_git_result",
        obj("key", "PR", "version", version(store.read("board")),
            "id", id, "status", "running", "message", ""));
    bridge.call("report_git_result",
        obj("key", "PR", "version", version(store.read("board")),
            "id", id, "status", "passed", "message", "Already up to date"));
    assertEquals("passed", s(p().get("gitRequests").get(0), "status"));
    assertEquals("Already up to date", s(p().get("gitRequests").get(0), "message"));
    change("git_request", "", obj("kind", "push"));
    assertEquals(2, p().get("gitRequests").size());
  }

  @Test
  void legacyAccountAndSessions() throws Exception {
    // Fixture produced by the previous server for a synthetic password.
    String key = Auth.hash("old-token");
    store.write(
        db -> {
          Store.put(
              db,
              "account",
              obj(
                  "salt",
                  "00".repeat(16),
                  "hash",
                  "8e841264189e210e10a034e9a4516cb115a7c408b8f86639c96b64f9eca2c6d083f567d24e4f050e1ced834c9d38f8e562b18b83dfd9b98d27c809f90a3321bf"));
          Store.put(db, "sessions", obj(key, Auth.seconds() + 3600.5));
          return null;
        });
    var auth = new Auth(store);
    assertTrue(auth.valid("old-token"));
    String token = auth.login("legacy password");
    assertTrue(auth.valid(token));
    auth.password("new password");
    assertFalse(auth.valid(token));
    assertFalse(auth.valid("old-token"));
  }

  @Test
  void webAndBridgeShareState() throws Exception {
    try (var web = new Web(store, "", 0);
        var client = HttpClient.newHttpClient()) {
      web.auth.password("test password");
      web.start();
      URI root = URI.create("http://127.0.0.1:" + web.server.getAddress().getPort());
      var handler = HttpResponse.BodyHandlers.ofString();
      var get = HttpRequest.newBuilder(root.resolve("/board"));
      assertEquals(401, client.send(get.build(), handler).statusCode());
      var login =
          HttpRequest.newBuilder(root.resolve("/login"))
              .POST(
                  HttpRequest.BodyPublishers.ofString(obj("password", "test password").toString()));
      assertEquals(403, client.send(login.build(), handler).statusCode());
      var reply = client.send(login.header("X-Relay", "1").build(), handler);
      String cookie = reply.headers().firstValue("Set-Cookie").orElseThrow().split(";")[0];
      get.header("Cookie", cookie);
      var edit =
          HttpRequest.newBuilder(root.resolve("/change"))
              .header("Cookie", cookie)
              .header("X-Relay", "1")
              .POST(
                  HttpRequest.BodyPublishers.ofString(
                      obj("version", 2, "op", "sample").toString()));
      assertEquals(
          403,
          client
              .send(edit.copy().header("Origin", "http://example.org").build(), handler)
              .statusCode());
      assertEquals(200, client.send(edit.build(), handler).statusCode());
      assertEquals(409, client.send(edit.build(), handler).statusCode());
      assertEquals(2, bridge.call("read_board", obj()).get("projects").size());
      assertEquals(200, client.send(get.build(), handler).statusCode());
      client.send(edit.uri(root.resolve("/logout")).build(), handler);
      assertEquals(401, client.send(get.build(), handler).statusCode());
    }
  }

  @Test
  void pollIgnoresDisabledFreshAndStaleResults() throws Exception {
    var fake =
        new Github(store, new GitIssues() {
          @Override void refresh(Store ignored, JsonNode project) {}
        }) {
          int calls = 0;

          ObjectNode inspect(JsonNode p) throws Exception {
            if (++calls == 2) change("project", "", obj("sync", false));
            return obj("checks", obj());
          }
        };
    fake.poll(p());
    assertEquals(0, fake.calls);
    change("project", "", obj("sync", true));
    fake.poll(p());
    fake.poll(p());
    assertEquals(1, fake.calls);
    change("project", "", obj("repo", "owner/new"));
    fake.poll(p());
    assertEquals(2, fake.calls);
    assertTrue(p().get("report").isEmpty());
  }

  @Test
  void onlyCompleteSuccessfulChecksPass() {
    var data =
        obj(
            "total_count",
            1,
            "check_runs",
            List.of(obj("conclusion", "success", "status", "completed")));
    assertEquals("Passed", Github.checks(data));
    assertEquals("Passed", Github.checks(obj("total_count", 1, "workflow_runs",
        List.of(obj("conclusion", "success", "status", "completed")))));
    assertEquals("Incomplete", Github.checks(data.put("total_count", 2)));
    data.put("total_count", 1);
    var run = (ObjectNode) data.at("/check_runs/0");
    run.put("conclusion", "skipped");
    assertEquals("Inconclusive", Github.checks(data));
    run.put("status", "running");
    assertEquals("Pending", Github.checks(data));
    run.put("conclusion", "failure");
    assertEquals("Failed", Github.checks(data));
  }

  @Test
  void workerIsolatesChangesAndAcceptsPassingReview() throws Exception {
    Path repo = Files.createDirectory(temp.resolve("source"));
    Runner.git(repo, "init");
    Files.writeString(repo.resolve("a.txt"), "initial");
    Runner.git(repo, "add", "a.txt");
    Runner.git(
        repo,
        "-c",
        "user.name=test",
        "-c",
        "user.email=test@example.invalid",
        "commit",
        "-m",
        "fixture");
    Runner.git(repo, "remote", "add", "origin", "https://github.com/owner/other");
    task(obj());
    queue("PR-1");
    var worker =
        new Worker(
            store,
            new Runner() {
              @Override
              String executable(Path path, String agent) {
                return "stub";
              }

              @Override
              void invoke(String agent, String exe, Path code, String prompt, Path out, Path schema)
                  throws Exception {
                invoke(exe, code, prompt, out, schema);
              }

              @Override
              void invoke(String exe, Path code, String prompt, Path out, Path schema)
                  throws Exception {
                assertEquals("", git(code, "remote"));
                assertEquals("running", s(ticket(p(), "PR-1"), "job"));
                if (schema == null) Files.writeString(code.resolve("a.txt"), "changed");
                else
                  Files.writeString(
                      out,
                      obj("tests_run", false, "verdict", "pass", "evidence", "Docs check only")
                          .toString());
              }
            });
    assertThrows(IllegalArgumentException.class, () -> worker.run("PR", repo, 1, false, ""));
    Runner.git(repo, "remote", "set-url", "origin", "https://github.com/owner/repo.git");
    worker.run("PR", repo, 1, false, "");
    assertEquals("initial", Files.readString(repo.resolve("a.txt")));
    var t = ticket(p(), "PR-1");
    assertEquals("Review", s(t, "status"));
    assertEquals("passed", s(t.get("result"), "state"));
  }

  @Test
  void reviewFailsWhenWorkingTreeChanges() throws Exception {
    Path repo = Files.createDirectory(temp.resolve("review-guard"));
    Runner.git(repo, "init");
    Files.writeString(repo.resolve("a.txt"), "initial");
    Runner.git(repo, "add", "a.txt");
    Runner.git(repo, "-c", "user.name=test", "-c", "user.email=test@example.invalid", "commit", "-m", "fixture");
    var runner =
        new Runner() {
          @Override
          void invoke(String exe, Path code, String prompt, Path out, Path schema) throws Exception {
            if (schema == null) Files.writeString(code.resolve("a.txt"), "changed");
            else {
              Files.writeString(code.resolve("a.txt"), "reviewed");
              Files.writeString(
                  out, obj("tests_run", true, "verdict", "pass", "evidence", "Looks fine").toString());
            }
          }
        };
    Path folder = temp.resolve("review-guard-run");
    var result = runner.execute("Codex", "stub", repo, obj("id", "PR-1"), folder);
    assertEquals("failed", result.state());
    assertTrue(result.note().contains("Review modified the working tree"));
  }

  @Test
  void projectModelIsAcceptedAndUnknownAgentRejected() throws Exception {
    change("project", "", obj("model", "gpt-5"));
    assertEquals("gpt-5", s(p(), "model"));
    bridge.call(
        "update_project",
        obj("key", "PR", "version", version(store.read("board")), "model", "sonnet"));
    assertEquals("sonnet", s(p(), "model"));
    assertThrows(
        IllegalArgumentException.class, () -> change("project", "", obj("agent", "Claude")));
  }

  @Test
  void relativeRunFolderResolvesBeforeChangingAgentWorkingDirectory() throws Exception {
    Path repo = Files.createDirectory(temp.resolve("relative-run-source"));
    Runner.git(repo, "init");
    Files.writeString(repo.resolve("a.txt"), "initial");
    Runner.git(repo, "add", "a.txt");
    Runner.git(repo, "-c", "user.name=test", "-c", "user.email=test@example.invalid",
        "commit", "-m", "fixture");
    Path folder = Path.of("target", "relative run " + java.util.UUID.randomUUID());
    var stages = new java.util.ArrayList<String>();
    var runner = new Runner() {
      void invoke(String exe, Path code, String prompt, Path out, Path schema) throws Exception {
        assertTrue(code.isAbsolute());
        assertTrue(out.isAbsolute());
        assertTrue(Files.isDirectory(out.getParent()));
        if (schema == null) {
          Files.writeString(code.resolve("a.txt"), "changed");
          Files.writeString(out, "Implemented");
        } else {
          assertTrue(schema.isAbsolute());
          assertTrue(Files.isRegularFile(schema));
          Files.writeString(out, obj("tests_run", true, "verdict", "pass", "evidence", "Verified fixture").toString());
        }
      }
    };
    var result = runner.execute("Codex", "stub", repo, obj("id", "PR-1"), folder, stages::add);
    assertEquals("passed", result.state());
    assertTrue(result.note().contains("Stages: implement "));
    assertTrue(result.note().contains("review "));
    assertEquals(List.of("Implementing", "Reviewing"), stages);
    assertTrue(Files.isRegularFile(folder.resolve("implementation.txt")));
    assertTrue(Files.isRegularFile(folder.resolve("review.json")));
    assertEquals("initial", Files.readString(repo.resolve("a.txt")));
  }

  @Test
  void windowsLaunchers() throws Exception {
    for (String name :
        List.of(
            "StartRelay.cmd",
            "ConnectCodex.cmd",
            "ConnectCursor.cmd",
            "ConnectRemote.cmd",
            "RunQueue.cmd",
            "scripts/register-cursor-mcp.ps1",
            "scripts/register-cursor-remote-mcp.ps1",
            "deploy/relay.service",
            "deploy/setup-oracle.sh",
            "deploy/Caddyfile.snippet"))
      assertTrue(Files.isRegularFile(Path.of(name)));
    Assumptions.assumeTrue(System.getProperty("os.name").startsWith("Windows"));
    Path root = Files.createDirectory(temp.resolve("relay checkout"));
    Files.copy(Path.of("ConnectCodex.cmd"), root.resolve("ConnectCodex.cmd"));
    Files.copy(Path.of("ConnectCursor.cmd"), root.resolve("ConnectCursor.cmd"));
    Files.createDirectories(root.resolve("scripts"));
    Files.copy(
        Path.of("scripts/register-cursor-mcp.ps1"), root.resolve("scripts/register-cursor-mcp.ps1"));
    Files.createFile(Files.createDirectory(root.resolve("target")).resolve("relay.jar"));
    Path stub = temp.resolve("custom codex.cmd");
    Files.writeString(stub, "@echo %* > invocation.txt\r\n");
    var pb =
        new ProcessBuilder("cmd.exe", "/d", "/c", "ConnectCodex.cmd", "--replace")
            .directory(root.toFile());
    pb.environment().put("CODEX_EXE", stub.toString());
    pb.environment().put("PATH", Path.of(System.getProperty("java.home"), "bin").toString());
    pb.environment().put("ProgramFiles", temp.toString());
    var process = pb.start();
    process.getOutputStream().close();
    assertEquals(0, process.waitFor());
    String args = Files.readString(root.resolve("invocation.txt"));
    assertTrue(args.startsWith("mcp add relay --"));
    assertTrue(args.contains("relay.jar\" bridge"));

    Path mcpHome = temp.resolve("cursor-home");
    Files.createDirectories(mcpHome.resolve(".cursor"));
    Path mcp = mcpHome.resolve(".cursor").resolve("mcp.json");
    var cursor =
        new ProcessBuilder("cmd.exe", "/d", "/c", "ConnectCursor.cmd", "--replace")
            .directory(root.toFile());
    cursor.environment().put("USERPROFILE", mcpHome.toString());
    cursor.environment().put("PATH", Path.of(System.getProperty("java.home"), "bin").toString());
    var cursorProcess = cursor.start();
    cursorProcess.getOutputStream().close();
    assertEquals(0, cursorProcess.waitFor());
    var registered = parse(Files.readString(mcp));
    assertEquals(
        "bridge", registered.at("/mcpServers/relay/args").get(3).asText());
  }
}
