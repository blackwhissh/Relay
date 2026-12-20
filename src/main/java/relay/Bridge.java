package relay;

import static java.nio.charset.StandardCharsets.UTF_8;
import static relay.Json.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.*;
import java.util.*;

record Bridge(Store store) {
  static final JsonNode tools = resource("tools");

  ObjectNode call(String name, JsonNode args) throws Exception {
    var spec = find(tools, "name", name).get("inputSchema");
    check(args.isObject(), "Expected tool arguments");
    for (var key : strings(spec.get("required"))) check(args.has(key), "Missing " + key);
    args.properties()
        .forEach(
            entry -> {
              var type = spec.get("properties").path(entry.getKey());
              check(
                  !type.isMissingNode()
                      && (!s(type, "type").equals("string") || entry.getValue().isTextual()),
                  "Invalid " + entry.getKey());
            });
    String key = s(args, "key").strip();
    if (name.equals("read_board")) {
      var b = Presentation.present(store.read("board"));
      var result = pick(b, "version today");
      if (!key.isEmpty()) return result.set("project", Board.project(b, key));
      var summaries = result.putArray("projects");
      for (var p : b.get("projects")) {
        var summary = pick(p, "key name repo sample sync autoQueue agent advice gitRequests");
        var queue = summary.putArray("queue");
        int open = 0;
        for (var t : p.get("tickets")) {
          if (!Board.done(t)) open++;
          if (s(t, "job").equals("queued")) queue.add(t.get("id"));
        }
        summaries.add(summary.put("open", open));
      }
      return result;
    }
    var request = pick(args, "tid ids values").put("key", key);
    switch (name) {
      case "create_project" ->
          request.put("op", "new").set("values", pick(args, "key name description plan agent model"));
      case "update_project" ->
          request.put("op", "project").set("values", pick(args, "name description plan agent repo sync execution autoQueue model"));
      case "add_cycle" -> request.put("op", "cycle").set("values", pick(args, "name start end"));
      case "add_comment" -> request.put("op", "comment").set("values", pick(args, "text"));
      case "save_ticket" -> request.put("op", "ticket");
      case "queue_tickets" -> request.put("op", "queue");
      case "cancel_queued" -> request.put("op", "cancel");
      case "request_git" -> request.put("op", "git_request").set("values", pick(args, "kind"));
      case "claim_ticket" -> request.put("op", "claim").set("values", pick(args, "run worker leaseSeconds execution"));
      case "heartbeat_ticket" -> request.put("op", "heartbeat").set("values", pick(args, "tid run leaseSeconds stage activity live"));
      case "report_ticket_result" -> request.put("op", "worker_result").set("values", pick(args, "tid run state note"));
      case "recover_ticket" -> request.put("op", "recover_ticket").set("values", pick(args, "tid"));
      case "report_git_result" ->
          request.put("op", "git_result").set("values", pick(args, "id status message"));
      default -> throw new IllegalArgumentException("Unknown tool");
    }
    var b = store.modifyExternal(version(args), board -> Board.action(board, request),
        (before, after) -> new GitIssues().apply(before, after, request));
    return obj("version", version(b), "event", Board.project(b, key).get("events").get(0));
  }

  ObjectNode respond(JsonNode req) throws Exception {
    if (!req.has("id")) return null;
    var reply = obj("jsonrpc", "2.0", "id", req.get("id"));
    var params = req.path("params");
    ObjectNode result = obj();
    switch (s(req, "method")) {
      case "initialize" -> {
        var versions = List.of("2024-11-05", "2025-03-26", "2025-06-18", "2025-11-25");
        String v = s(params, "protocolVersion");
        result =
            obj(
                "protocolVersion",
                versions.contains(v) ? v : versions.getLast(),
                "capabilities",
                obj("tools", obj()),
                "serverInfo",
                obj("name", "relay", "version", "0.2.0"));
      }
      case "ping" -> {}
      case "tools/list" -> result.set("tools", tools);
      case "tools/call" -> {
        String message;
        try {
          message =
              call(s(params, "name"), params.has("arguments") ? params.get("arguments") : obj())
                  .toString();
        } catch (IllegalArgumentException ex) {
          result.put("isError", true);
          message = ex.getMessage();
        }
        result.putArray("content").add(obj("type", "text", "text", message));
      }
      default -> {
        return reply.set("error", obj("code", -32601, "message", "Unknown method"));
      }
    }
    return reply.set("result", result);
  }

  void run() throws IOException {
    var in = new BufferedReader(new InputStreamReader(System.in, UTF_8));
    var out = new PrintWriter(System.out, true, UTF_8);
    for (String line; (line = in.readLine()) != null; ) {
      JsonNode req = obj();
      try {
        req = parse(line);
        var reply = respond(req);
        if (reply != null) out.println(reply);
      } catch (Exception e) {
        out.println(
            obj(
                "jsonrpc",
                "2.0",
                "id",
                req.get("id"),
                "error",
                obj("code", -32603, "message", "Invalid request or storage error")));
      }
    }
  }
}
