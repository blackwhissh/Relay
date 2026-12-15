package relay;

import static relay.Json.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;

/** Supervises isolated systemd job services backed by a read-only runtime image. */
class CloudWorker {
  final Store store;
  final Path root;
  final String identity = "cloud-" + System.getenv().getOrDefault("HOSTNAME", "relay");

  CloudWorker(Store store, Path root) { this.store = store; this.root = root.toAbsolutePath().normalize(); }

  void mutate(String key, String op, ObjectNode values) throws Exception {
    store.modify(null, b -> {
      Board.action(b, obj("key", key, "op", op, "values", values));
      if (op.equals("heartbeat")) Board.project(b, key).set("cloudWorker", obj("name", identity, "state", s(values, "tid") + " · " + s(values, "stage"), "at", now()));
    }, !op.equals("heartbeat"));
  }

  void status(String key, String state) throws Exception {
    var previous = Board.project(store.read("board"), key).path("cloudWorker");
    if (s(previous, "state").equals(state) && !s(previous, "at").isBlank()
        && Instant.parse(s(previous, "at")).isAfter(Instant.now().minusSeconds(30))) return;
    store.modify(null, b -> Board.project(b, key).set("cloudWorker", obj("name", identity, "state", state, "at", now())), false);
  }

  /**
   * Codex jobs need {@code auth/auth.json} (CODEX_HOME). Cursor prefers {@code CURSOR_API_KEY} from
   * the supervisor environment, or a documented login file at {@code auth/cursor/auth.json}.
   */
  boolean cloudCredentialsReady(String agent) {
    if (Agents.normalize(agent).equals("Cursor")) return cursorCloudCredentialsReady();
    return Files.isRegularFile(root.resolve("auth/auth.json"));
  }

  boolean cursorCloudCredentialsReady() {
    return cursorApiKeyPresent(System.getenv("CURSOR_API_KEY"))
        || cursorApiKeyPresent(System.getenv("GROK_BUILD_API_KEY"))
        || Files.isRegularFile(root.resolve("auth/cursor/auth.json"));
  }

  static boolean cursorApiKeyPresent(String apiKey) {
    return apiKey != null && !apiKey.isBlank();
  }

  boolean cursorCloudCredentialsReady(String apiKey) {
    return cursorApiKeyPresent(apiKey) || Files.isRegularFile(root.resolve("auth/cursor/auth.json"));
  }

  void run() throws Exception {
    Files.createDirectories(root.resolve("runs"));
    // A second supervisor must never resume or publish the first supervisor's run.
    try (var channel = java.nio.channels.FileChannel.open(root.resolve("worker.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
         var lock = channel.tryLock()) {
      check(lock != null, "Another cloud supervisor is already active.");
      cleanupHistory();
      while (!Thread.currentThread().isInterrupted()) {
        for (var p : store.read("board").withArray("projects")) {
          if (!s(p, "execution").equals("Cloud") || flag(p, "sample")) continue;
          String key = s(p, "key");
          try {
            // Deliver saved results after a restart before claiming more work.
            recover(key);
            if (p.path("tickets").findValuesAsText("job").contains("running")) continue;
            String preferred = Board.agent(p);
            if (!Agents.adapter(preferred).cloudSupported()) {
              status(key, "Cloud execution does not support " + preferred + " yet");
              continue;
            }
            if (!cloudCredentialsReady(preferred)) { status(key, "Sign-in required"); continue; }
            status(key, "Online · waiting");
            if (Worker.queued(p).isEmpty()) continue;
            execute(key, preferred);
          } catch (Exception ex) {
            System.err.println(key + " cloud worker: " + ex.getClass().getSimpleName());
            status(key, "Worker error · inspect server logs");
          }
        }
        Thread.sleep(4000);
      }
    }
  }

  void cleanupHistory() throws Exception {
    Set<String> active = new HashSet<>();
    for (var p : store.read("board").withArray("projects"))
      for (var t : p.path("tickets")) if (s(t, "job").equals("running")) active.add(s(t, "run"));
    try (var entries = Files.list(root.resolve("runs"))) {
      var completed = entries.filter(p -> p.getFileName().toString().matches("cloud-[a-f0-9]{16}")
          && !active.contains(p.getFileName().toString()) && Files.isRegularFile(p.resolve("result.json")))
          .sorted(Comparator.comparingLong((Path p) -> p.toFile().lastModified()).reversed()).toList();
      for (int i = 0; i < completed.size(); i++) {
        Path p = completed.get(i);
        if (i < 10 && Files.getLastModifiedTime(p).toInstant().isAfter(Instant.now().minus(Duration.ofDays(7)))) continue;
        try (var paths = Files.walk(p)) {
          for (Path file : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(file);
        }
      }
    }
  }

  void recover(String key) throws Exception {
    for (var t : Board.project(store.read("board"), key).withArray("tickets")) {
      if (!s(t, "worker").equals(identity) || !s(t, "job").equals("running")) continue;
      String run = s(t, "run");
      check(run.matches("cloud-[a-f0-9]{16}"), "Invalid saved cloud run.");
      Path pending = root.resolve("runs").resolve(run).resolve("result.json");
      if (Files.isRegularFile(pending)) finish(key, (ObjectNode) parse(Files.readString(pending)));
      else if (Instant.parse(s(t, "leaseUntil")).isBefore(Instant.now())) {
        // Never repeat partially executed or published work automatically after a crash.
        stopStages(run);
        finish(key, obj("tid", s(t, "id"), "run", run, "state", "interrupted", "note", "Cloud worker restarted. Inspect this run before retrying."));
      }
    }
  }

  void finish(String key, ObjectNode result) throws Exception {
    var before = Board.project(store.read("board"), key);
    var ticket = Board.ticket(before, s(result, "tid"));
    if (!s(ticket, "job").equals("running") || !s(ticket, "run").equals(s(result, "run"))) return;
    var request = obj("key", key, "op", "move", "tid", s(result, "tid"), "values", obj("status", "Review"));
    store.modifyExternal(null, b -> {
      Board.action(b, obj("key", key, "op", "worker_result", "values", pick(result, "tid run state note")));
      var t = Board.ticket(Board.project(b, key), s(result, "tid"));
      ((ObjectNode) t.get("result")).setAll(pick(result, "url sha base"));
    }, (a, b) -> new GitIssues().apply(a, b, request));
  }

  void execute(String key, String agent) throws Exception {
    cleanupHistory();
    String run = "cloud-" + Auth.random(8);
    mutate(key, "claim", obj("execution", "Cloud", "run", run, "worker", identity, "leaseSeconds", 180));
    var p = Board.project(store.read("board"), key);
    JsonNode ticket = null;
    for (var t : p.withArray("tickets")) if (s(t, "run").equals(run)) ticket = t;
    check(ticket != null, "Claimed ticket missing.");
    String tid = s(ticket, "id"), repoName = s(p, "repo");
    Path folder = Files.createDirectory(root.resolve("runs").resolve(run));
    var saved = obj("tid", tid, "run", run, "state", "interrupted", "note", "Cloud job did not return a result.");
    var scheduler = Executors.newSingleThreadScheduledExecutor();
    var stage = new java.util.concurrent.atomic.AtomicReference<>("Starting");
    Instant started = Instant.now();
    var stoppedForLimit = new java.util.concurrent.atomic.AtomicBoolean();
    Runnable beat = () -> {
      try { mutate(key, "heartbeat", obj("tid", tid, "run", run, "leaseSeconds", 180, "stage", stage.get())); }
      catch (Exception ex) { System.err.println(tid + " heartbeat: " + ex.getClass().getSimpleName()); }
    };
    scheduler.scheduleAtFixedRate(beat, 0, 30, TimeUnit.SECONDS);
    scheduler.scheduleAtFixedRate(() -> {
      try {
        if (budgetExceeded(folder, started)) { stoppedForLimit.set(true); stopStages(run); }
      } catch (NoSuchFileException ignored) {
        // Build tools remove temporary files while the monitor walks the checkout.
      } catch (java.io.UncheckedIOException ex) {
        if (!(ex.getCause() instanceof NoSuchFileException)) { stoppedForLimit.set(true); stopStages(run); }
      } catch (Exception ex) { stoppedForLimit.set(true); stopStages(run); }
    }, 10, 10, TimeUnit.SECONDS);
    try {
      Path source = folder.resolve("source");
      trustedGit(folder, "clone", "--depth", "1", "https://github.com/" + repoName + ".git", source.toString());
      String base = Runner.git(source, "rev-parse", "HEAD");
      saved.put("base", base);
      Path job = folder.resolve("job");
      String normalized = Agents.normalize(agent);
      var runner = new Runner() {
        @Override void invoke(String exe, Path code, String prompt, Path out, Path schema) throws Exception {
          launchStage("Codex", code, prompt, schema);
        }
        @Override void invokeCursor(String exe, Path code, String prompt, Path out, Path schema) throws Exception {
          Path log = folder.resolve(schema == null ? "implementation.log" : "review.log");
          launchStage("Cursor", code, prompt, schema);
          String raw = Files.readString(log).strip();
          if (schema != null) Files.writeString(out, parseReview(raw).toString());
          else Files.writeString(out, cursorResultText(raw));
        }
        void launchStage(String stageAgent, Path code, String prompt, Path schema) throws Exception {
          var args = List.of(
              "bash",
              root.resolve("run-stage.sh").toString(),
              run,
              schema == null ? "implement" : "review",
              stageAgent);
          Runner.run(
              code,
              args,
              folder.resolve(schema == null ? "implementation.log" : "review.log"),
              prompt,
              1830);
        }
      };
      var result = runner.execute(
          normalized,
          normalized.equals("Cursor") ? "agent" : "codex",
          source,
          ticket,
          job,
          next -> { stage.set(next); scheduler.execute(beat); });
      check(!stoppedForLimit.get(), "Cloud job exceeded its time or disk limit.");
      saved.put("state", result.state().equals("error") ? "failed" : result.state()).put("note", result.note());
      if (result.state().equals("passed")) {
        try {
          saved.setAll(publish(repoName, tid, run, source, job.resolve("code"), result.note()));
        } catch (Exception ex) {
          System.err.println(tid + " publication: " + ex.getMessage());
          saved.put("state", "interrupted").put("note", "Review passed. Publication failed. Check the server token's Contents and Pull requests write permissions. Changes are retained in run " + run + ".\n" + result.note());
        }
      }
    } catch (Exception ex) {
      // Raw command output and credentials remain outside tickets. Authentication errors are explicit in server logs.
      System.err.println(tid + " cloud run: " + ex.getClass().getSimpleName() + " · " + ex.getMessage());
      saved.put("state", "interrupted").put("note", "Cloud execution or publication failed. No automatic retry; inspect server run " + run + ".");
    } finally {
      scheduler.shutdown(); scheduler.awaitTermination(65, TimeUnit.SECONDS);
      stopStages(run);
      Path temporary = folder.resolve("result.json.tmp");
      Files.writeString(temporary, saved.toString(), StandardOpenOption.CREATE_NEW);
      Files.move(temporary, folder.resolve("result.json"), StandardCopyOption.ATOMIC_MOVE);
    }
    finish(key, saved);
  }

  static boolean budgetExceeded(Path folder, Instant started) throws Exception {
    if (Duration.between(started, Instant.now()).toMinutes() >= 65) return true;
    long bytes = 0; int count = 0;
    try (var walk = Files.walk(folder)) {
      var files = walk.iterator();
      while (files.hasNext()) {
        Path file = files.next();
        if (++count > 30000) return true;
        if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
          long size = Files.size(file);
          bytes += size;
          if (bytes > 512L * 1024 * 1024 || (file.toString().endsWith(".log") && size > 32L * 1024 * 1024)) return true;
        }
      }
    }
    return false;
  }

  void stopStages(String run) {
    if (!run.matches("cloud-[a-f0-9]{16}")) return;
    for (String stage : List.of("implement", "review")) {
      try { Runner.capture(root, List.of("sudo", "-n", "systemctl", "stop", "relay-" + run + "-" + stage + ".service"), 20); }
      catch (Exception ignored) { /* Finished transient units have already been collected. */ }
    }
  }
  // The trusted supervisor owns GitHub credentials. They are never mounted in a job container.
  static void trustedGit(Path cwd, String... args) throws Exception {
    var command = new ArrayList<>(List.of("git", "-c", "credential.helper=", "-c",
        "credential.helper=!f() { echo username=x-access-token; echo password=$RELAY_FETCH_TOKEN; }; f",
        "-c", "core.hooksPath=/dev/null"));
    command.addAll(List.of(args));
    var process = new ProcessBuilder(command).directory(cwd.toFile()).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD);
    process.environment().put("RELAY_FETCH_TOKEN", GitIssues.token());
    process.environment().put("GIT_TERMINAL_PROMPT", "0");
    var child = process.start();
    if (!child.waitFor(120, TimeUnit.SECONDS)) { child.destroyForcibly(); throw new java.io.IOException("GitHub transfer timed out."); }
    check(child.exitValue() == 0, "GitHub transfer failed. Check repository Contents write permission.");
  }

  static void copyOutput(Path code, Path destination) throws Exception {
    long bytes = 0; int count = 0;
    try (var walk = Files.walk(code)) {
      for (var files = walk.iterator(); files.hasNext();) {
        Path file = files.next();
        Path relative = code.relativize(file);
        if (relative.toString().isEmpty() || relative.getName(0).toString().equals(".git")) continue;
        check(!Files.isSymbolicLink(file), "Cloud publication does not accept symlinks.");
        check(++count <= 20000, "Too many output files.");
        Path target = destination.resolve(relative);
        if (Files.isDirectory(file)) Files.createDirectories(target);
        else {
          check(Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS), "Unexpected output file type.");
          bytes += Files.size(file);
          check(bytes <= 100_000_000, "Cloud output exceeds 100 MB.");
          Files.copy(file, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
        }
      }
    }
  }

  ObjectNode publish(String repo, String tid, String run, Path source, Path code, String evidence) throws Exception {
    Path publisher = source.resolveSibling("publisher");
    Runner.git(source, "clone", "--local", "--no-hardlinks", source.toString(), publisher.toString());
    // Remove tracked files using trusted Git metadata, then copy worktree output without its .git.
    Runner.git(publisher, "rm", "-rf", "--ignore-unmatch", ".");
    copyOutput(code, publisher);
    Runner.git(publisher, "add", "--all");
    check(!Runner.git(publisher, "diff", "--cached", "--stat").isBlank(), "No implementation changes to publish.");
    String author = System.getenv().getOrDefault("RELAY_COMMIT_NAME", "Relay");
    String email = System.getenv().getOrDefault("RELAY_COMMIT_EMAIL", "relay@localhost");
    Runner.git(publisher, "-c", "user.name=" + author, "-c", "user.email=" + email, "-c", "core.hooksPath=/dev/null", "commit", "-m", tid + " implementation");
    String sha = Runner.git(publisher, "rev-parse", "HEAD"), branch = "codex/" + tid.toLowerCase(Locale.ROOT) + "-" + run;
    Runner.git(publisher, "remote", "set-url", "origin", "https://github.com/" + repo + ".git");
    trustedGit(publisher, "push", "origin", "HEAD:refs/heads/" + branch);
    var github = new GitIssues();
    String base = s(github.request(repo, "", "GET", null), "default_branch");
    var pr = github.request(repo, "/pulls", "POST", obj("title", tid + " implementation", "head", branch, "base", base, "draft", true,
        "body", "Implements " + tid + ".\n\nVerification:\n" + evidence + "\n\nOwner review required before merging."));
    return obj("url", s(pr, "html_url"), "sha", sha);
  }
}
