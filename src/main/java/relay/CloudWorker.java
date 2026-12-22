package relay;

import static relay.Json.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.channels.FileChannel;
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
   * Codex jobs accept vault/env {@code CODEX_API_KEY} or {@code auth/auth.json}. Cursor prefers
   * vault then {@code CURSOR_API_KEY}/{@code GROK_BUILD_API_KEY}, or {@code auth/cursor/auth.json}.
   */
  boolean cloudCredentialsReady(String agent) {
    var adapter = Agents.adapter(agent);
    if (adapter.id().equals("Cursor")) return cursorCloudCredentialsReady();
    return Secrets.present(adapterKey("CODEX_API_KEY"))
        || Files.isRegularFile(root.resolve("auth/auth.json"));
  }

  boolean cursorCloudCredentialsReady() {
    return cursorApiKeyPresent(adapterKey("CURSOR_API_KEY"))
        || cursorApiKeyPresent(Secrets.env("GROK_BUILD_API_KEY"))
        || Files.isRegularFile(root.resolve("auth/cursor/auth.json"));
  }

  String adapterKey(String name) {
    try {
      String vault = new Secrets(store).get(name);
      if (Secrets.present(vault)) return vault;
    } catch (Exception ignored) {
    }
    return Secrets.env(name);
  }

  Map<String, String> adapterSecrets(String agent) {
    try {
      return new Secrets(store).forAdapter(agent);
    } catch (Exception ex) {
      return Map.of();
    }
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
    var activity = new java.util.concurrent.atomic.AtomicReference<>("Preparing the workspace");
    Instant started = Instant.now();
    var stoppedForLimit = new java.util.concurrent.atomic.AtomicBoolean();
    Runnable beat = () -> {
      try {
        mutate(key, "heartbeat", obj("tid", tid, "run", run, "leaseSeconds", 180, "stage", stage.get(), "activity", activity.get()));
      } catch (Exception ex) {
        System.err.println(tid + " heartbeat: " + ex.getClass().getSimpleName());
      }
    };
    scheduler.scheduleAtFixedRate(beat, 0, 30, TimeUnit.SECONDS);
    scheduler.scheduleAtFixedRate(() -> {
      String current = stage.get();
      Path log = folder.resolve(current.equals("Reviewing") ? "review.log" : "implementation.log");
      String seen = Presentation.latestActivity(log);
      if (seen.isBlank()) return;
      String previous = activity.getAndSet(seen);
      if (!seen.equals(previous)) scheduler.execute(beat);
    }, 2, 2, TimeUnit.SECONDS);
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
      cloneCheckout(repoName, source);
      String base = Runner.git(source, "rev-parse", "HEAD");
      saved.put("base", base);
      Path job = folder.resolve("job");
      String normalized = Agents.adapter(agent).id();
      String model = s(p, "model");
      if (!model.isBlank()) Files.writeString(folder.resolve("model.txt"), model);
      final var secrets = adapterSecrets(normalized);
      var runner = new Runner() {
        @Override void invoke(String stageAgent, String exe, Path code, String prompt, Path out, Path schema)
            throws Exception {
          var adapter = Agents.adapter(stageAgent);
          Path log = folder.resolve(schema == null ? "implementation.log" : "review.log");
          launchStage(adapter.id(), code, prompt, schema);
          if (adapter.id().equals("Cursor")) {
            String raw = Files.readString(log).strip();
            if (schema != null) Files.writeString(out, parseReview(raw).toString());
            else Files.writeString(out, cursorResultText(raw));
          }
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
              1830,
              secrets);
        }
      };
      runner.model = model;
      runner.keys = secrets;
      var result = runner.execute(
          normalized,
          normalized.equals("Cursor") ? "agent" : "codex",
          source,
          ticket,
          job,
          next -> {
            stage.set(next);
            activity.set(next.equals("Reviewing") ? "Checking the change" : next.equals("Implementing") ? "Editing the checkout" : "Preparing the workspace");
            scheduler.execute(beat);
          });
      check(!stoppedForLimit.get(), "Cloud job exceeded its time or disk limit.");
      saved.put("state", result.state().equals("error") ? "failed" : result.state())
          .put("note", Secrets.redact(result.note(), secrets.values()));
      if (result.state().equals("passed")) {
        try {
          saved.setAll(publish(repoName, tid, run, source, job.resolve("code"), result.note()));
        } catch (Exception ex) {
          System.err.println(tid + " publication: " + ex.getMessage());
          saved.put("state", "interrupted").put("note", Secrets.redact("Review passed. Publication failed. Check the server token's Contents and Pull requests write permissions. Changes are retained in run " + run + ".\n" + result.note(), secrets.values()));
        }
      }
    } catch (Exception ex) {
      // Raw command output and credentials remain outside tickets. Authentication errors are explicit in server logs.
      System.err.println(
          tid
              + " cloud run: "
              + ex.getClass().getSimpleName()
              + " · "
              + Secrets.redact(ex.getMessage(), adapterSecrets(agent).values()));
      saved.put("state", "interrupted").put("note", "Cloud execution or publication failed. No automatic retry; inspect server run " + run + ".");
    } finally {
      scheduler.shutdown(); scheduler.awaitTermination(65, TimeUnit.SECONDS);
      stopStages(run);
      deleteRunSecrets(folder);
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

  static void deleteRunSecrets(Path folder) {
    if (folder == null) return;
    for (String name : List.of("cursor.env", "codex.env")) {
      try {
        Files.deleteIfExists(folder.resolve(name));
      } catch (Exception ignored) {
      }
    }
  }

  void stopStages(String run) {
    if (!run.matches("cloud-[a-f0-9]{16}")) return;
    for (String stage : List.of("implement", "review")) {
      try { Runner.capture(root, List.of("sudo", "-n", "systemctl", "stop", "relay-" + run + "-" + stage + ".service"), 20); }
      catch (Exception ignored) { /* Finished transient units have already been collected. */ }
    }
  }
  static String mirrorKey(String repo) {
    check(repo != null && repo.matches("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+"), "Invalid repository");
    return repo.replace('/', '_') + ".git";
  }

  void cloneCheckout(String repo, Path dest) throws Exception {
    cloneWithMirror(root, "https://github.com/" + repo + ".git", repo, dest, true);
  }

  /** Keep a per-repo bare mirror, then clone a fresh depth-1 checkout from that local mirror. */
  static void cloneWithMirror(Path root, String remote, String repo, Path dest, boolean trusted)
      throws Exception {
    Path mirrors = root.resolve("mirrors");
    Files.createDirectories(mirrors);
    String key = mirrorKey(repo);
    Path mirror = mirrors.resolve(key);
    Path lock = mirrors.resolve(key + ".lock");
    try (var channel = FileChannel.open(lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        var held = channel.lock()) {
      if (!Files.isDirectory(mirror)) {
        mirrorGit(mirrors, trusted, "clone", "--mirror", remote, key);
      } else {
        try {
          mirrorGit(mirror, trusted, "fetch", "--prune", "origin");
        } catch (Exception ex) {
          // A missing or corrupt mirror should not block the first recovery clone.
          deleteTree(mirror);
          mirrorGit(mirrors, trusted, "clone", "--mirror", remote, key);
        }
      }
      if (Files.exists(dest)) deleteTree(dest);
      Runner.git(mirrors, "clone", "--depth", "1", mirror.toString(), dest.toAbsolutePath().toString());
    }
  }

  static void mirrorGit(Path cwd, boolean trusted, String... args) throws Exception {
    if (trusted) trustedGit(cwd, args);
    else Runner.git(cwd, args);
  }

  static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) return;
    try (var walk = Files.walk(root)) {
      var files = walk.sorted(Comparator.reverseOrder()).toList();
      for (Path file : files) Files.deleteIfExists(file);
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
    String sha = Runner.git(publisher, "rev-parse", "HEAD"), branch = "relay/" + tid.toLowerCase(Locale.ROOT) + "-" + run;
    Runner.git(publisher, "remote", "set-url", "origin", "https://github.com/" + repo + ".git");
    trustedGit(publisher, "push", "origin", "HEAD:refs/heads/" + branch);
    var github = new GitIssues();
    String base = s(github.request(repo, "", "GET", null), "default_branch");
    var pr = github.request(repo, "/pulls", "POST", obj("title", tid + " implementation", "head", branch, "base", base, "draft", true,
        "body", "Implements " + tid + ".\n\nVerification:\n" + evidence + "\n\nOwner review required before merging."));
    return obj("url", s(pr, "html_url"), "sha", sha);
  }
}
