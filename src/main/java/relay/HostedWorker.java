package relay;

import static relay.Json.*;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

/** Executes one hosted-board ticket at a time in an isolated local checkout. */
record HostedWorker(String key, Path repo, String host, int limit, boolean watch) {
  void run() throws Exception {
    check(Files.isDirectory(repo), "Choose an existing local checkout.");
    var bridge = new GitLink(key, repo, host);
    System.out.println("Connecting to hosted Relay " + key + " on " + host + "...");
    JsonNode initial = connect(bridge);
    Runner.validate(initial.get("project"), repo);
    String initialAgent = Agents.adapter(s(initial.get("project"), "agent")).id();
    var boot = new Runner();
    boot.model = s(initial.get("project"), "model");
    boot.keys = bridge.credentials(initialAgent);
    System.out.println("Using " + initialAgent + ": " + boot.executable(repo, initialAgent));
    System.out.println("Connected. Watching for queued tickets. Press Ctrl+C to stop.");
    int remaining = limit;
    while (remaining > 0) {
      JsonNode board = readBoard(bridge);
      var project = board.get("project");
      Runner.validate(project, repo);
      String run = key + "-" + Auth.random(8), worker = System.getProperty("user.name", "desktop");
      try {
        bridge.call("claim_ticket", obj("version", version(board), "key", key, "run", run,
            "worker", worker, "leaseSeconds", 120, "execution", "Local"));
      } catch (Exception ex) {
        if (ex.getMessage() != null && ex.getMessage().contains("No eligible queued ticket")) {
          if (!watch) throw ex;
          System.out.println("Connected · no eligible queued tickets · checking again in 8 seconds.");
          Thread.sleep(8000);
          continue;
        }
        if (!watch || !retryable(ex)) {
          if (!watch) throw ex;
          System.err.println("Queue request rejected: " + ex.getMessage() + ". Checking again in 8 seconds.");
          Thread.sleep(8000);
          continue;
        }
        System.err.println("Queue request failed: " + ex.getMessage() + ". Retrying in 8 seconds.");
        Thread.sleep(8000);
        continue;
      }
      JsonNode ticket = claimedTicket(bridge, run);
      if (ticket == null) {
        System.err.println(run + " · claim was not visible. Waiting for its lease to expire before claiming again.");
        if (!watch) throw new IOException("Hosted claim did not return its ticket.");
        Thread.sleep(130_000);
        continue;
      }
      String id = s(ticket, "id");
      Path folder = Path.of("data", "runs", run).toAbsolutePath().normalize();
      System.out.println(id + " · Starting · " + phrase("Starting"));
      var heartbeat = Executors.newSingleThreadScheduledExecutor();
      var stage = new AtomicReference<>("Starting");
      var activity = new AtomicReference<>(phrase("Starting"));
      var pendingLive = new java.util.concurrent.ConcurrentLinkedQueue<String>();
      var lastLive = new AtomicReference<>("");
      Runnable beat = () -> {
        try {
          attempt(id + " · heartbeat", 2, 0,
              () -> sendHeartbeat(bridge, id, run, stage.get(), activity.get(), drainLive(pendingLive)));
        } catch (Exception ex) {
          if (!heartbeat.isShutdown())
            System.err.println(id + " · heartbeat " + (retryable(ex) ? "will retry" : "stopped")
                + ": " + ex.getMessage());
        }
      };
      heartbeat.scheduleAtFixedRate(beat, 0, 15, TimeUnit.SECONDS);
      heartbeat.scheduleAtFixedRate(() -> {
        String current = stage.get();
        Path log = folder.resolve(current.equals("Reviewing") ? "review.log" : "implementation.log");
        var events = Presentation.liveEvents(log, 80);
        int start = 0;
        String last = lastLive.get();
        if (!last.isEmpty()) {
          for (int i = events.size() - 1; i >= 0; i--) {
            if (s(events.get(i), "message").equals(last)) {
              start = i + 1;
              break;
            }
          }
        }
        for (int i = start; i < events.size(); i++) {
          String message = s(events.get(i), "message");
          pendingLive.add(message);
          lastLive.set(message);
        }
        String seen = Presentation.latestActivity(log);
        if (seen.isBlank()) seen = phrase(current);
        String previous = activity.getAndSet(seen);
        if (!seen.equals(previous) || !pendingLive.isEmpty()) {
          System.out.println(id + " · " + current + " · " + seen);
          heartbeat.execute(beat);
        }
      }, 2, 2, TimeUnit.SECONDS);
      Runner.Result result;
      Map<String, String> keys = Map.of();
      try {
        String agent = Agents.adapter(s(project, "agent")).id();
        var runner = new Runner();
        runner.model = s(project, "model");
        keys = bridge.credentials(agent);
        runner.keys = keys;
        String exe = runner.executable(repo, agent);
        result = runner.execute(agent, exe, repo, ticket, folder, next -> {
          stage.set(next);
          activity.set(phrase(next));
          System.out.println(id + " · " + next + " · " + phrase(next));
          heartbeat.execute(beat);
        });
      } catch (Exception ex) {
        result = new Runner.Result("interrupted", ex.getMessage() == null ? "Worker interrupted." : ex.getMessage());
      } finally { heartbeat.shutdownNow(); }
      String state = result.state().equals("passed") || result.state().equals("interrupted") ? result.state() : "failed";
      report(bridge, id, run, state, clip(Secrets.redact(result.note(), keys.values())));
      remaining--;
    }
  }

  private JsonNode connect(GitLink bridge) throws Exception {
    while (true) {
      try {
        return bridge.board();
      } catch (Exception ex) {
        if (!watch || !retryable(ex)) throw ex;
        System.err.println("Relay connection unavailable: " + ex.getMessage() + ". Retrying in 8 seconds.");
        Thread.sleep(8000);
      }
    }
  }

  private JsonNode readBoard(GitLink bridge) throws Exception {
    while (true) {
      try {
        return bridge.board();
      } catch (Exception ex) {
        if (!watch || !retryable(ex)) throw ex;
        System.err.println("Hosted board connection failed: " + ex.getMessage() + ". Retrying in 8 seconds.");
        Thread.sleep(8000);
      }
    }
  }

  private JsonNode claimedTicket(GitLink bridge, String run) throws Exception {
    var found = new AtomicReference<JsonNode>();
    try {
      attempt(run + " · claim", 4, watch ? 8_000 : 0, () -> {
        for (var candidate : bridge.board().get("project").path("tickets"))
          if (s(candidate, "run").equals(run)) found.set(candidate);
        if (found.get() == null) throw new IOException("Hosted claim did not return its ticket.");
      });
    } catch (Exception ex) {
      System.err.println(run + " · claim could not be read: " + ex.getMessage());
      return null;
    }
    return found.get();
  }

  private void sendHeartbeat(
      GitLink bridge, String id, String run, String stage, String activity, List<String> live)
      throws Exception {
    String summary = activity == null || activity.isBlank() ? phrase(stage) : activity;
    var latest = bridge.board();
    var args = obj("version", version(latest), "key", key, "tid", id,
        "run", run, "leaseSeconds", 120, "stage", stage, "activity", summary);
    if (live != null && !live.isEmpty()) args.set("live", JSON.valueToTree(live));
    try {
      bridge.call("heartbeat_ticket", args);
    } catch (IllegalArgumentException ex) {
      String message = ex.getMessage() == null ? "" : ex.getMessage();
      if (!message.contains("Unexpected fields") && !message.contains("Invalid activity")) throw ex;
      args.remove("activity");
      args.remove("live");
      bridge.call("heartbeat_ticket", args);
    }
  }

  static List<String> drainLive(java.util.concurrent.ConcurrentLinkedQueue<String> pending) {
    var out = new ArrayList<String>();
    String next;
    while ((next = pending.poll()) != null && out.size() < 80) out.add(next);
    return out;
  }

  static String phrase(String stage) {
    return switch (stage == null ? "" : stage) {
      case "Implementing" -> "Editing the checkout";
      case "Reviewing" -> "Checking the change";
      default -> "Preparing the workspace";
    };
  }

  private void report(GitLink bridge, String id, String run, String state, String note) {
    try {
      sendResult(bridge, id, run, state, note);
      System.out.println(id + " · " + state);
    } catch (Exception ex) {
      System.err.println(id + " · report failed: " + ex.getMessage());
      if (state.equals("interrupted") || retryable(ex)) {
        System.err.println(id + " · lease left to expire");
        return;
      }
      try {
        sendResult(bridge, id, run, "interrupted", clip(ex.getMessage()));
        System.out.println(id + " · interrupted");
      } catch (Exception again) {
        System.err.println(id + " · lease left to expire: " + again.getMessage());
      }
    }
  }

  private void sendResult(GitLink bridge, String id, String run, String state, String note) throws Exception {
    attempt(id + " · report", 4, 8_000, () -> {
      var latest = bridge.board();
      bridge.call("report_ticket_result", obj("version", version(latest), "key", key, "tid", id,
          "run", run, "state", state, "note", clip(note)));
    });
  }

  /** Connection drops and version conflicts are worth another attempt. Validation errors are not. */
  static boolean retryable(Throwable ex) {
    for (Throwable current = ex; current != null; current = current.getCause()) {
      if (current instanceof IOException) return true;
      String message = current.getMessage() == null ? "" : current.getMessage();
      if (message.contains("changed on another device")
          || message.contains("SSH bridge failed")
          || message.contains("Hosted board did not respond")) return true;
    }
    return false;
  }

  static String clip(String note) {
    String clean = note == null ? "" : note.strip();
    if (clean.isEmpty()) clean = "Worker finished without a note.";
    if (clean.codePointCount(0, clean.length()) <= 4000) return clean;
    return clean.substring(0, clean.offsetByCodePoints(0, 3997)) + "...";
  }

  static void attempt(String label, int attempts, long delayMillis, Attempt action) throws Exception {
    Exception last = null;
    for (int n = 1; n <= attempts; n++) {
      try {
        action.run();
        return;
      } catch (Exception ex) {
        last = ex;
        if (!retryable(ex) || n == attempts) break;
        System.err.println(label + " failed (" + ex.getMessage() + "). Retry " + n + " of " + (attempts - 1) + ".");
        if (delayMillis > 0) Thread.sleep(delayMillis);
      }
    }
    if (last != null) throw last;
  }

  interface Attempt {
    void run() throws Exception;
  }
}
