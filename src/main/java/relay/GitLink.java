package relay;

import static relay.Json.*;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Polls a hosted board for explicit Git requests and runs them in one fixed local checkout. */
record GitLink(String key, Path repo, String host) {
  JsonNode call(String name, JsonNode args) throws Exception {
    var command =
        List.of(
            "ssh", "-T", "-o", "BatchMode=yes", "-o", "ConnectTimeout=10", host,
            "RELAY_DATA=/opt/relay/data", "/opt/jdk/bin/java", "-jar", "/opt/relay/relay.jar", "bridge");
    var process = new ProcessBuilder(command).redirectErrorStream(true).start();
    var request =
        obj("jsonrpc", "2.0", "id", 1, "method", "tools/call",
            "params", obj("name", name, "arguments", args));
    try (var out = process.getOutputStream()) {
      out.write((request + "\n").getBytes(StandardCharsets.UTF_8));
    }
    var outputFuture = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
      try { return new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip(); }
      catch (IOException ex) { throw new RuntimeException(ex); }
    });
    if (!process.waitFor(60, TimeUnit.SECONDS)) {
      process.destroyForcibly();
      throw new IOException("Hosted board did not respond.");
    }
    var output = outputFuture.join();
    check(process.exitValue() == 0, "SSH bridge failed: " + output.substring(0, Math.min(800, output.length())));
    var response = parse(output);
    var result = response.path("result");
    check(!result.path("isError").asBoolean(), result.path("content").path(0).path("text").asText());
    check(result.has("content"), "Invalid bridge response.");
    return parse(result.path("content").path(0).path("text").asText());
  }

  JsonNode board() throws Exception {
    return call("read_board", obj("key", key));
  }

  /** Non-MCP SSH fetch of adapter keys. Callers must not print the returned values. */
  Map<String, String> credentials(String agent) throws Exception {
    check(Agents.known(agent), "Unknown agent: " + agent);
    var command =
        List.of(
            "ssh", "-T", "-o", "BatchMode=yes", "-o", "ConnectTimeout=10", host,
            "RELAY_DATA=/opt/relay/data", "/opt/jdk/bin/java", "-jar", "/opt/relay/relay.jar",
            "credentials", Agents.adapter(agent).id());
    var process = new ProcessBuilder(command).redirectErrorStream(true).start();
    var outputFuture = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
      try { return new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip(); }
      catch (IOException ex) { throw new RuntimeException(ex); }
    });
    if (!process.waitFor(60, TimeUnit.SECONDS)) {
      process.destroyForcibly();
      throw new IOException("Hosted credentials did not respond.");
    }
    var output = outputFuture.join();
    check(process.exitValue() == 0, "Hosted credentials fetch failed.");
    var body = parse(output);
    check(body.isObject(), "Invalid credentials response.");
    var out = new LinkedHashMap<String, String>();
    body.properties().forEach(entry -> {
      if (entry.getValue().isTextual() && !entry.getValue().asText("").isBlank())
        out.put(entry.getKey(), entry.getValue().asText());
    });
    return out;
  }

  void update(String id, String status, String message) throws Exception {
    for (int attempt = 0; attempt < 4; attempt++) {
      var state = board();
      try {
        call("report_git_result",
            obj("version", version(state), "key", key, "id", id, "status", status,
                "message", message));
        return;
      } catch (IllegalArgumentException ex) {
        if (!ex.getMessage().contains("changed on another device")) throw ex;
      }
    }
    throw new IOException("Board kept changing while reporting a Git result.");
  }

  void run() throws Exception {
    check(Files.isDirectory(repo), "Choose an existing local checkout.");
    check(host.matches("[a-zA-Z0-9][a-zA-Z0-9.-]*"), "Invalid SSH host alias.");
    System.out.println("Watching " + key + " on " + host + " for requests. Press Ctrl+C to stop.");
    while (true) {
      try {
        var state = board();
        var project = state.get("project");
        Runner.validate(project, repo);
        for (var request : project.path("gitRequests")) {
          if (!s(request, "status").equals("queued")) continue;
          String id = s(request, "id"), kind = s(request, "kind");
          update(id, "running", "");
          try {
            String before = Runner.git(repo, "rev-parse", "--short", "HEAD");
            String output = Runner.git(repo, kind.equals("pull") ? "pull" : "push",
                kind.equals("pull") ? "--ff-only" : "--porcelain");
            String after = Runner.git(repo, "rev-parse", "--short", "HEAD");
            String[] commit = Runner.git(repo, "log", "-1", "--format=%cI%n%s").split("\\R", 2);
            String message = ("Commit: " + after + " · " + (commit.length > 1 ? commit[1] : "(no message)") + "\nDate: " + commit[0]
                + "\nChange: " + before + " → " + after + "\n" + output).strip();
            update(id, "passed", message.substring(0, Math.min(1000, message.length())));
          } catch (Exception ex) {
            update(id, "failed", ex.getMessage() == null ? "Git command failed." :
                ex.getMessage().substring(0, Math.min(1000, ex.getMessage().length())));
          }
        }
      } catch (Exception ex) {
        System.err.println("Git helper: " + ex.getMessage());
      }
      Thread.sleep(8000);
    }
  }
}
