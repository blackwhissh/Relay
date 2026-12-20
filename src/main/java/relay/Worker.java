package relay;

import static relay.Board.*;
import static relay.Json.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

record Worker(Store store, Runner runner) {
  Secrets secrets() {
    return new Secrets(store);
  }

  List<String> knownSecrets() {
    var values = new ArrayList<String>();
    try {
      for (String slot : Secrets.SLOTS) {
        String value = secrets().get(slot);
        if (!value.isBlank()) values.add(value);
      }
    } catch (Exception ignored) {
    }
    if (runner.keys != null) values.addAll(runner.keys.values());
    return values;
  }

  static List<JsonNode> queued(JsonNode p) {
    var rows = new ArrayList<JsonNode>();
    for (var t : p.get("tickets")) if (s(t, "job").equals("queued")) rows.add(t);
    return rows;
  }

  void queue() throws Exception {
    List<JsonNode> choices = new ArrayList<>();
    for (var p : store.read("board").get("projects")) {
      var jobs = queued(p);
      if (flag(p, "sample") || s(p, "execution").equals("Cloud") || jobs.isEmpty()) continue;
      choices.add(p);
      System.out.println(
          choices.size() + ". " + s(p, "name") + " " + s(p, "repo") + " [" + agent(p) + "]");
      for (var t : jobs) System.out.println(s(t, "id") + " " + s(t, "title"));
    }
    if (choices.isEmpty()) {
      System.out.println("No real tickets queued.");
      return;
    }
    Scanner input = new Scanner(System.in);
    System.out.print("Project number: ");
    int number = Integer.parseInt(input.nextLine());
    check(number >= 1 && number <= choices.size(), "Choose a listed project.");
    var p = choices.get(number - 1);
    System.out.print("Trusted local checkout path: ");
    Path repo = Path.of(input.nextLine().strip().replaceAll("^\"|\"$", "")).toRealPath();
    Runner.validate(p, repo);
    System.out.print("Maximum jobs (1–" + queued(p).size() + "): ");
    int amount = Integer.parseInt(input.nextLine());
    check(amount >= 1 && amount <= queued(p).size(), "Choose a count within the current queue.");
    String chosen = agent(p);
    System.out.print(
        "Each job may use two "
            + chosen
            + " sessions, run repository code and consume your allowance. Type RUN to start: ");
    if (input.nextLine().equals("RUN")) run(s(p, "key"), repo, amount, false, "");
  }

  void finish(String key, String id, String run, Runner.Result result) throws Exception {
    store.modify(
        null,
        b -> {
          var p = project(b, key);
          var t = ticket(p, id);
          check(s(t, "job").equals("running") && s(t, "run").equals(run), "Job ownership changed.");
          t.put("job", "")
              .put("status", "Review")
              .set(
                  "result",
                  obj(
                      "state",
                      result.state(),
                      "at",
                      now(),
                      "note",
                      run + "\n" + Secrets.redact(result.note(), knownSecrets())));
          t.remove("stage");
          t.remove("activity");
          t.remove("heartbeatAt");
          t.remove("leaseUntil");
          t.remove("live");
          event(p, run + " · " + result.state() + " · Awaiting owner review");
        });
  }

  void pulse(String key, String id, String run, String stage, String activity, List<String> live)
      throws Exception {
    store.modify(
        null,
        b -> {
          var t = (ObjectNode) ticket(project(b, key), id);
          check(s(t, "job").equals("running") && s(t, "run").equals(run), "Job ownership changed.");
          t.put("stage", stage)
              .put("activity", activity)
              .put("heartbeatAt", now())
              .put("leaseUntil", Instant.now().plusSeconds(180).toString());
          if (live != null && !live.isEmpty()) appendLive(t, JSON.valueToTree(live));
        });
  }

  void run(String key, Path repo, int limit, boolean watch, String recover) throws Exception {
    var initial = project(store.read("board"), key);
    check(!s(initial, "execution").equals("Cloud"), "This project uses the cloud worker.");
    if (!recover.isEmpty()) {
      var t = ticket(initial, recover);
      finish(
          key,
          recover,
          s(t, "run"),
          new Runner.Result("error", "Worker interrupted. Check the run folder before retrying."));
      return;
    }
    check(limit > 0, "Set a positive job limit.");
    Runner.validate(initial, repo);
    String chosen = agent(initial);
    runner.model = s(initial, "model");
    runner.keys = secrets().forAdapter(chosen);
    String exe = runner.executable(repo, chosen);
    while (limit > 0) {
      var before = store.read("board");
      var p = project(before, key);
      var jobs = queued(p);
      if (jobs.isEmpty()) {
        if (!watch) return;
        Thread.sleep(8000);
        continue;
      }
      Runner.validate(p, repo);
      chosen = agent(p);
      runner.model = s(p, "model");
      runner.keys = secrets().forAdapter(chosen);
      exe = runner.executable(repo, chosen);
      var t = jobs.getFirst();
      String id = s(t, "id"), run = id + "-" + Auth.random(6);
      try {
        store.modify(
            version(before),
            b -> {
              var live = project(b, key);
              check(!s(live, "execution").equals("Cloud"), "This project uses the cloud worker.");
              var target = ticket(live, id);
              target.put("job", "");
              check(reason(live, target).isEmpty(), "Job no longer eligible.");
              target
                  .put("job", "running")
                  .put("status", "In progress")
                  .put("run", run)
                  .put("stage", "Starting")
                  .put("activity", "Preparing the workspace")
                  .put("heartbeatAt", now())
                  .put("leaseUntil", Instant.now().plusSeconds(180).toString())
                  .putArray("live");
              event(live, run + " · " + agent(live) + " worker started");
            });
      } catch (Store.Conflict ex) {
        continue;
      }
      Path folder = store.data.resolve("runs").resolve(run);
      System.out.println("Working in " + folder + " with " + chosen);
      var stage = new AtomicReference<>("Starting");
      var activity = new AtomicReference<>("Preparing the workspace");
      var pendingLive = new ConcurrentLinkedQueue<String>();
      var lastLive = new AtomicReference<>("");
      var heartbeat = Executors.newSingleThreadScheduledExecutor();
      Runnable beat =
          () -> {
            try {
              pulse(key, id, run, stage.get(), activity.get(), HostedWorker.drainLive(pendingLive));
            } catch (Exception ex) {
              if (!heartbeat.isShutdown())
                System.err.println(id + " · heartbeat: " + ex.getMessage());
            }
          };
      heartbeat.scheduleAtFixedRate(beat, 0, 15, TimeUnit.SECONDS);
      heartbeat.scheduleAtFixedRate(
          () -> {
            String current = stage.get();
            Path log =
                folder.resolve(current.equals("Reviewing") ? "review.log" : "implementation.log");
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
            if (seen.isBlank()) seen = HostedWorker.phrase(current);
            String previous = activity.getAndSet(seen);
            if (!seen.equals(previous) || !pendingLive.isEmpty()) heartbeat.execute(beat);
          },
          2,
          2,
          TimeUnit.SECONDS);
      Runner.Result result;
      try {
        result =
            runner.execute(
                chosen,
                exe,
                repo,
                t,
                folder,
                next -> {
                  stage.set(next);
                  activity.set(HostedWorker.phrase(next));
                  heartbeat.execute(beat);
                });
      } catch (Exception e) {
        heartbeat.shutdownNow();
        finish(key, id, run, new Runner.Result("error", "Check local logs in data/runs/" + run));
        throw e;
      }
      heartbeat.shutdownNow();
      finish(
          key,
          id,
          run,
          new Runner.Result(result.state(), Secrets.redact(result.note(), runner.keys.values())));
      System.out.println(run + " " + result.state());
      if (result.state().equals("error")) return;
      limit--;
    }
  }
}
