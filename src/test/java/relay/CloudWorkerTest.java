package relay;

import static org.junit.jupiter.api.Assertions.*;
import static relay.Json.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

class CloudWorkerTest {
  @TempDir Path temp;
  Store store;
  CloudWorker worker;

  @BeforeEach void setup() throws Exception {
    store = new Store(temp.resolve("board"));
    worker = new CloudWorker(store, temp.resolve("worker")) {
      @Override void stopStages(String run) {}
    };
    Files.createDirectories(worker.root.resolve("runs"));
    store.modify(null, b -> Board.action(b, obj("op", "new", "values", obj("key", "PR", "name", "Test"))));
    store.modify(null, b -> Board.action(b, obj("op", "project", "key", "PR", "values", obj("repo", "owner/repo", "execution", "Cloud"))));
    store.modify(null, b -> Board.action(b, obj("op", "ticket", "key", "PR", "values", obj("title", "Test job", "mode", "Agent", "criteria", "Verified"))));
    store.modify(null, b -> Board.action(b, obj("op", "queue", "key", "PR", "ids", List.of("PR-1"))));
  }
  ObjectNode ticket() throws Exception { return Board.ticket(Board.project(store.read("board"), "PR"), "PR-1"); }
  void claim(String run) throws Exception {
    worker.mutate("PR", "claim", obj("execution", "Cloud", "run", run, "worker", worker.identity, "leaseSeconds", 180));
  }

  @Test void locationRoutingAndOwnershipAreEnforced() throws Exception {
    assertThrows(IllegalArgumentException.class, () -> worker.mutate("PR", "claim", obj("run", "local-run", "worker", "local", "leaseSeconds", 180)));
    claim("cloud-0123456789abcdef");
    assertEquals("running", s(ticket(), "job"));
    assertThrows(IllegalArgumentException.class, () -> claim("cloud-1111111111111111"));
    assertThrows(IllegalArgumentException.class, () -> worker.mutate("PR", "heartbeat", obj("tid", "PR-1", "run", "wrong-run", "leaseSeconds", 180)));
    worker.mutate("PR", "heartbeat", obj("tid", "PR-1", "run", "cloud-0123456789abcdef", "leaseSeconds", 180, "stage", "Reviewing"));
    assertEquals("Reviewing", s(ticket(), "stage"));
    assertTrue(Instant.parse(s(ticket(), "leaseUntil")).isAfter(Instant.now()));
  }

  @Test void workerLivenessDoesNotInvalidateAnOpenRunConfirmation() throws Exception {
    store.modify(null, b -> Board.action(b, obj("key", "PR", "op", "cancel", "tid", "PR-1")));
    long confirmedVersion = version(store.read("board"));
    worker.status("PR", "Online · waiting");
    store.modify(confirmedVersion, b -> Board.action(b, obj("key", "PR", "op", "queue", "ids", List.of("PR-1"))));
    claim("cloud-0123456789abcdef");
    long claimedVersion = version(store.read("board"));
    worker.mutate("PR", "heartbeat", obj("tid", "PR-1", "run", "cloud-0123456789abcdef", "leaseSeconds", 180, "stage", "Implementing"));
    assertEquals(claimedVersion, version(store.read("board")));
    assertEquals("Implementing", s(ticket(), "stage"));
    assertThrows(Store.Conflict.class, () -> store.modify(confirmedVersion, b -> {}));
  }

  @Test void pendingResultSurvivesRestartAndIsDeliveredOnlyOnce() throws Exception {
    String run = "cloud-0123456789abcdef";
    claim(run);
    Path folder = Files.createDirectory(worker.root.resolve("runs").resolve(run));
    Files.writeString(folder.resolve("result.json"), obj("tid", "PR-1", "run", run, "state", "passed", "note", "Tests verified", "url", "https://github.com/owner/repo/pull/1", "base", "a".repeat(40)).toString());
    worker.recover("PR");
    assertEquals("Review", s(ticket(), "status"));
    assertEquals("passed", s(ticket().path("result"), "state"));
    assertEquals("https://github.com/owner/repo/pull/1", s(ticket().path("result"), "url"));
    long version = version(store.read("board"));
    worker.recover("PR");
    assertEquals(version, version(store.read("board")));
  }

  @Test void restartNeverSilentlyRepeatsAnExpiredJob() throws Exception {
    claim("cloud-0123456789abcdef");
    worker.recover("PR");
    assertEquals("running", s(ticket(), "job"));
    store.modify(null, b -> Board.ticket(Board.project(b, "PR"), "PR-1").put("leaseUntil", Instant.now().minusSeconds(1).toString()));
    worker.recover("PR");
    assertEquals("Review", s(ticket(), "status"));
    assertEquals("interrupted", s(ticket().path("result"), "state"));
    assertTrue(s(ticket(), "job").isBlank());
  }

  @Test void staleOwnerCannotOverwriteNewRun() throws Exception {
    claim("cloud-0123456789abcdef");
    worker.finish("PR", obj("tid", "PR-1", "run", "cloud-1111111111111111", "state", "passed", "note", "Wrong owner"));
    assertEquals("running", s(ticket(), "job"));
    assertFalse(ticket().has("result"));
  }

  @Test void outputPublicationExcludesUntrustedGitMetadata() throws Exception {
    Path code = Files.createDirectory(temp.resolve("code")), destination = Files.createDirectory(temp.resolve("publish"));
    Files.createDirectories(code.resolve(".git/hooks"));
    Files.writeString(code.resolve(".git/hooks/pre-commit"), "untrusted");
    Files.writeString(code.resolve("a.txt"), "implementation");
    Files.createDirectory(destination.resolve(".git"));
    Files.writeString(destination.resolve(".git/config"), "trusted");
    CloudWorker.copyOutput(code, destination);
    assertEquals("trusted", Files.readString(destination.resolve(".git/config")));
    assertFalse(Files.exists(destination.resolve(".git/hooks")));
    assertEquals("implementation", Files.readString(destination.resolve("a.txt")));
  }

  @Test void diskAndTimeLimitsStopOversizedJobs() throws Exception {
    Path run = Files.createDirectory(temp.resolve("limits"));
    assertFalse(CloudWorker.budgetExceeded(run, Instant.now()));
    assertTrue(CloudWorker.budgetExceeded(run, Instant.now().minusSeconds(3901)));
    try (var log = java.nio.channels.FileChannel.open(run.resolve("implementation.log"), StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
      log.position(33L * 1024 * 1024);
      log.write(java.nio.ByteBuffer.wrap(new byte[]{1}));
    }
    assertTrue(CloudWorker.budgetExceeded(run, Instant.now()));
  }

  @Test void liveActivityShowsOnlyKnownEventsAndToleratesPartialLines() throws Exception {
    Path log = temp.resolve("implementation.log");
    assertEquals("", Presentation.latestActivity(log));
    Files.writeString(log, "{\"type\":\"item.completed\",\"item\":{\"type\":\"command_execution\",\"exit_code\":0,\"command\":\"private\"}}\n{\"item\":");
    assertEquals("Command succeeded", Presentation.latestActivity(log));
    Files.writeString(log, "\n{\"type\":\"item.started\",\"item\":{\"type\":\"command_execution\"}}\n", StandardOpenOption.APPEND);
    assertEquals("Running a command", Presentation.latestActivity(log));
    Files.writeString(
        log,
        "\n{\"type\":\"tool_call\",\"subtype\":\"started\",\"tool_call\":{\"editToolCall\":{\"args\":{\"path\":\"secret.env\"}}}}\n",
        StandardOpenOption.APPEND);
    assertEquals("Editing files", Presentation.latestActivity(log));
    var stream = Presentation.liveEvents(log, 80);
    assertEquals("Command succeeded", s(stream.get(0), "message"));
    assertEquals("Running a command", s(stream.get(1), "message"));
    assertEquals("Editing files", s(stream.get(2), "message"));
    assertEquals(
        "Reading files",
        Presentation.activityFromEvent(
            obj("type", "tool_call", "subtype", "started", "tool_call", obj("readToolCall", obj()))));
    assertEquals(
        "I'll update the docs.",
        Presentation.clipActivity("I'll update the docs.\nMore detail with /tmp/path"));
    assertEquals(
        "Done.",
        Runner.cursorResultText(
            obj("type", "assistant", "message", obj("content", List.of(obj("type", "text", "text", "mid"))))
                + "\n"
                + obj("type", "result", "result", "Done.")));
  }

  @Test void outputPublicationRejectsLinksOutsideWorkspace() throws Exception {
    Assumptions.assumeFalse(System.getProperty("os.name").startsWith("Windows"));
    Path code = Files.createDirectory(temp.resolve("code")), destination = Files.createDirectory(temp.resolve("publish"));
    Path secret = Files.writeString(temp.resolve("private.txt"), "not job output");
    Files.createSymbolicLink(code.resolve("leak"), secret);
    assertThrows(IllegalArgumentException.class, () -> CloudWorker.copyOutput(code, destination));
    assertFalse(Files.exists(destination.resolve("leak")));
  }

  @Test void cloudAuthAndAgentSupportAreGatedPerPreferredAgent() throws Exception {
    assertTrue(Agents.adapter("Cursor").cloudSupported());
    assertFalse(worker.cloudCredentialsReady("Codex"));
    assertFalse(worker.cloudCredentialsReady("Cursor"));
    assertFalse(worker.cursorCloudCredentialsReady(""));
    assertFalse(worker.cursorCloudCredentialsReady(null));

    Files.createDirectories(worker.root.resolve("auth"));
    Files.writeString(worker.root.resolve("auth/auth.json"), "{\"token\":\"codex\"}");
    assertTrue(worker.cloudCredentialsReady("Codex"));
    // Codex login alone does not satisfy a Cursor-preferred project.
    assertFalse(worker.cloudCredentialsReady("Cursor"));

    assertTrue(worker.cursorCloudCredentialsReady("cursor-test-key"));
    Files.createDirectories(worker.root.resolve("auth/cursor"));
    Files.writeString(worker.root.resolve("auth/cursor/auth.json"), "{\"accessToken\":\"cursor\"}");
    assertTrue(worker.cloudCredentialsReady("Cursor"));
    // Cursor login file does not replace Codex auth.json requirements.
    Files.delete(worker.root.resolve("auth/auth.json"));
    assertFalse(worker.cloudCredentialsReady("Codex"));
    assertTrue(worker.cloudCredentialsReady("Cursor"));

    new Secrets(store).save("CODEX_API_KEY", "codex-cloud-key");
    assertTrue(worker.cloudCredentialsReady("Codex"));
    new Secrets(store).save("CODEX_API_KEY", "");
    new Secrets(store).save("CURSOR_API_KEY", "cursor-cloud-key");
    assertTrue(worker.cloudCredentialsReady("Cursor"));
    assertFalse(worker.cloudCredentialsReady("Codex"));
  }

  @Test
  void cloudStageScriptKeepsCodexAndCursorCredentialsIndependent() throws Exception {
    String script = Files.readString(Path.of("deploy/cloud-worker/run-stage.sh"));
    assertTrue(script.contains("CODEX_API_KEY"));
    assertTrue(script.contains("codex.env"));
    assertTrue(script.contains("auth/auth.json:/auth/auth.json"));
    assertFalse(script.contains("Codex jobs mount Cursor"));
    assertTrue(script.contains("--mode ask"));
    assertTrue(script.contains("rm -f \"$job/../cursor.env\" \"$job/../codex.env\""));
  }

  @Test void mirrorCloneWorksColdThenWarmWithoutTheOrigin() throws Exception {
    Path origin = Files.createDirectory(temp.resolve("origin"));
    Runner.git(origin, "init");
    Files.writeString(origin.resolve("readme.txt"), "one");
    Runner.git(origin, "add", "readme.txt");
    Runner.git(origin, "-c", "user.name=test", "-c", "user.email=test@example.invalid", "commit", "-m", "first");
    Path first = temp.resolve("clone-one");
    CloudWorker.cloneWithMirror(worker.root, origin.toAbsolutePath().toString(), "owner/repo", first, false);
    assertEquals("one", Files.readString(first.resolve("readme.txt")));
    Path mirror = worker.root.resolve("mirrors").resolve("owner_repo.git");
    assertTrue(Files.isDirectory(mirror));

    Files.writeString(origin.resolve("readme.txt"), "two");
    Runner.git(origin, "add", "readme.txt");
    Runner.git(origin, "-c", "user.name=test", "-c", "user.email=test@example.invalid", "commit", "-m", "second");
    Path second = temp.resolve("clone-two");
    CloudWorker.cloneWithMirror(worker.root, origin.toAbsolutePath().toString(), "owner/repo", second, false);
    assertEquals("two", Files.readString(second.resolve("readme.txt")));
    String remote = Runner.git(second, "remote", "get-url", "origin");
    assertTrue(remote.replace('\\', '/').contains("mirrors/owner_repo.git"));
  }

  @Test void cursorPreferredCloudProjectDoesNotReportUnsupportedAgent() throws Exception {
    store.modify(null, b -> Board.action(b, obj("op", "project", "key", "PR", "values", obj("agent", "Cursor"))));
    Files.createDirectories(worker.root.resolve("auth/cursor"));
    Files.writeString(worker.root.resolve("auth/cursor/auth.json"), "{\"accessToken\":\"cursor\"}");
    assertEquals("Cursor", Board.agent(Board.project(store.read("board"), "PR")));
    assertTrue(Agents.adapter("Cursor").cloudSupported());
    assertTrue(worker.cloudCredentialsReady("Cursor"));
    worker.status("PR", "Online · waiting");
    String state = s(Board.project(store.read("board"), "PR").path("cloudWorker"), "state");
    assertEquals("Online · waiting", state);
    assertFalse(state.contains("does not support"));
  }
}
