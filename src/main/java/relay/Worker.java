package relay;

import static relay.Board.*;
import static relay.Json.*;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.*;
import java.util.*;

record Worker(Store store, Runner runner) {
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
                  obj("state", result.state(), "at", now(), "note", run + "\n" + result.note()));
          event(p, run + " · " + result.state() + " · Awaiting owner review");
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
              target.put("job", "running").put("status", "In progress").put("run", run);
              event(live, run + " · " + agent(live) + " worker started");
            });
      } catch (Store.Conflict ex) {
        continue;
      }
      Path folder = store.data.resolve("runs").resolve(run);
      System.out.println("Working in " + folder + " with " + chosen);
      Runner.Result result;
      try {
        result = runner.execute(chosen, exe, repo, t, folder);
      } catch (Exception e) {
        finish(key, id, run, new Runner.Result("error", "Check local logs in data/runs/" + run));
        throw e;
      }
      finish(key, id, run, result);
      System.out.println(run + " " + result.state());
      if (result.state().equals("error")) return;
      limit--;
    }
  }
}
