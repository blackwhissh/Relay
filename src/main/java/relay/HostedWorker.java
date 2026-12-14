package relay;

import static relay.Json.*;

import com.fasterxml.jackson.databind.JsonNode;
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
    JsonNode initial = null;
    while (initial == null) {
      try {
        initial = bridge.board();
      } catch (Exception ex) {
        if (!watch) throw ex;
        System.err.println("Relay connection unavailable: " + ex.getMessage() + ". Retrying in 8 seconds.");
        Thread.sleep(8000);
      }
    }
    Runner.validate(initial.get("project"), repo);
    String initialAgent = s(initial.get("project"), "agent").equals("Cursor") ? "Cursor" : "Codex";
    System.out.println("Using " + initialAgent + ": " + new Runner().executable(repo, initialAgent));
    System.out.println("Connected. Watching for queued tickets. Press Ctrl+C to stop.");
    int remaining = limit;
    while (remaining > 0) {
      JsonNode board;
      try {
        board = bridge.board();
      } catch (Exception ex) {
        if (!watch) throw ex;
        System.err.println("Hosted board connection failed: " + ex.getMessage() + " Retrying in 8 seconds.");
        Thread.sleep(8000);
        continue;
      }
      var project = board.get("project");
      Runner.validate(project, repo);
      String run = key + "-" + Auth.random(8), worker = System.getProperty("user.name", "desktop");
      try {
        bridge.call("claim_ticket", obj("version", version(board), "key", key, "run", run,
            "worker", worker, "leaseSeconds", 120));
      } catch (Exception ex) {
        if (ex.getMessage() != null && ex.getMessage().contains("No eligible queued ticket")) {
          if (!watch) throw ex;
          System.out.println("Connected · no eligible queued tickets · checking again in 8 seconds.");
          Thread.sleep(8000);
          continue;
        }
        if (!watch) throw ex;
        System.err.println("Queue request failed: " + ex.getMessage() + ". Retrying in 8 seconds.");
        Thread.sleep(8000);
        continue;
      }
      var claimed = bridge.board().get("project").path("tickets");
      JsonNode ticket = null;
      for (var candidate : claimed) if (s(candidate, "run").equals(run)) { ticket = candidate; break; }
      check(ticket != null, "Hosted claim did not return its ticket.");
      String id = s(ticket, "id");
      var heartbeat = Executors.newSingleThreadScheduledExecutor();
      var stage = new AtomicReference<>("Starting");
      Runnable beat = () -> {
        try {
          var latest = bridge.board();
          bridge.call("heartbeat_ticket", obj("version", version(latest), "key", key, "tid", id,
              "run", run, "leaseSeconds", 120, "stage", stage.get()));
        } catch (Exception ex) {
          if (!heartbeat.isShutdown())
            System.err.println("Hosted worker heartbeat failed for " + id + ": " + ex.getMessage());
        }
      };
      heartbeat.scheduleAtFixedRate(beat, 0, 30, TimeUnit.SECONDS);
      Runner.Result result;
      try {
        String agent = s(project, "agent").equals("Cursor") ? "Cursor" : "Codex";
        String exe = new Runner().executable(repo, agent);
        result = new Runner().execute(agent, exe, repo, ticket, Path.of("data", "runs", run), next -> {
          stage.set(next);
          heartbeat.execute(beat);
        });
      } catch (Exception ex) {
        result = new Runner.Result("interrupted", ex.getMessage() == null ? "Worker interrupted." : ex.getMessage());
      } finally { heartbeat.shutdownNow(); }
      var latest = bridge.board();
      bridge.call("report_ticket_result", obj("version", version(latest), "key", key, "tid", id,
          "run", run, "state", result.state().equals("error") ? "failed" : result.state(),
          "note", result.note()));
      System.out.println(id + " · " + result.state() + " · " + result.note());
      remaining--;
    }
  }
}
