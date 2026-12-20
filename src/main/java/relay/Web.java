package relay;

import static java.nio.charset.StandardCharsets.UTF_8;
import static relay.Json.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.*;
import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;

class Web implements AutoCloseable {
  final Store store;
  final Auth auth;
  final String host, cookie;
  final HttpServer server;
  final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
  final ExecutorService requests = Executors.newFixedThreadPool(8);
  final Github github;
  final Secrets secrets;

  Web(Store store, String host, int port) throws IOException {
    this.store = store;
    this.auth = new Auth(store);
    this.github = new Github(store);
    this.secrets = new Secrets(store);
    this.host = host;
    check(host.isEmpty() || host.matches("[a-zA-Z0-9.-]+"), "RELAY_HOST must be a hostname.");
    cookie = host.isEmpty() ? "relay_session" : "__Host-relay";
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
    server.setExecutor(requests);
    server.createContext("/", this::handle);
  }

  void start() {
    server.start();
    scheduler.scheduleWithFixedDelay(github::pollAll, 0, 60, TimeUnit.SECONDS);
  }

  public void close() {
    server.stop(0);
    scheduler.shutdownNow();
    requests.shutdownNow();
  }

  static class ErrorResponse extends RuntimeException {
    final int status;

    ErrorResponse(int status, String msg) {
      super(msg);
      this.status = status;
    }
  }

  static String header(HttpExchange x, String name) {
    var values = x.getRequestHeaders().get(name);
    if (values == null) return "";
    check(values.size() == 1, "Duplicate header");
    return values.getFirst();
  }

  static void send(HttpExchange x, int status, String type, byte[] body) throws IOException {
    x.getResponseHeaders().set("Content-Type", type);
    if (x.getRequestMethod().equals("HEAD")) {
      x.sendResponseHeaders(status, -1);
      return;
    }
    x.sendResponseHeaders(status, body.length);
    x.getResponseBody().write(body);
  }

  void handle(HttpExchange x) throws IOException {
    try (x) {
      var h = x.getResponseHeaders();
      h.set(
          "Content-Security-Policy",
          "default-src 'self'; style-src 'self' 'unsafe-inline'; frame-ancestors 'none'; base-uri"
              + " 'none'; form-action 'self'; object-src 'none'");
      h.set("Cache-Control", "no-store");
      h.set("X-Content-Type-Options", "nosniff");
      h.set("Referrer-Policy", "no-referrer");
      int status = 200;
      JsonNode result;
      try {
        result = route(x);
        if (result == null) return;
      } catch (ErrorResponse e) {
        status = e.status;
        result = obj("detail", e.getMessage());
      } catch (IllegalArgumentException e) {
        status = e instanceof Store.Conflict ? 409 : 400;
        result = obj("detail", e.getMessage());
      } catch (Exception e) {
        status = 500;
        result = obj("detail", "Relay could not complete the request.");
        System.err.println(e.getClass().getSimpleName());
      }
      send(x, status, "application/json", result.toString().getBytes(UTF_8));
    }
  }

  static JsonNode body(HttpExchange x) throws IOException {
    byte[] bytes = x.getRequestBody().readNBytes(1048577);
    check(bytes.length <= 1048576, "Request too large");
    var value = parse(new String(bytes, UTF_8));
    check(value.isObject(), "Expected JSON object");
    return value;
  }

  static Map<String, String> query(String raw) {
    var out = new LinkedHashMap<String, String>();
    if (raw == null || raw.isBlank()) return out;
    for (String part : raw.split("&")) {
      int split = part.indexOf('=');
      if (split <= 0) continue;
      out.put(
          URLDecoder.decode(part.substring(0, split), UTF_8),
          URLDecoder.decode(part.substring(split + 1), UTF_8));
    }
    return out;
  }

  JsonNode route(HttpExchange x) throws Exception {
    String authority = header(x, "Host"), hostname = authority.replaceFirst(":[0-9]+$", "");
    check(
        !hostname.isEmpty()
            && (hostname.equalsIgnoreCase(host)
                || hostname.equalsIgnoreCase("localhost")
                || hostname.equals("127.0.0.1")),
        "Invalid host");
    String method = x.getRequestMethod(), path = x.getRequestURI().getPath();
    boolean read = Set.of("GET", "HEAD").contains(method);
    if (!read) {
      String origin = header(x, "Origin"),
          expected = host.isEmpty() ? "http://" + authority : "https://" + host;
      if (!header(x, "X-Relay").equals("1") || (!origin.isEmpty() && !origin.equals(expected)))
        throw new ErrorResponse(403, "Invalid origin");
      if (!method.equals("POST")) throw new ErrorResponse(405, "Unsupported method");
    }
    String token = "";
    for (String entry : header(x, "Cookie").split(";"))
      if (entry.strip().startsWith(cookie + "="))
        token = entry.strip().substring(cookie.length() + 1);
    if (read && !path.equals("/board") && !path.equals("/live") && !path.equals("/secrets")) {
      if (path.equals("/")) path = "/ui/index.html";
      String type =
          Map.of(
                  "/ui/index.html",
                  "text/html; charset=utf-8",
                  "/ui/app.js",
                  "text/javascript; charset=utf-8",
                  "/ui/style.css",
                  "text/css",
                  "/ui/mark.svg",
                  "image/svg+xml")
              .get(path);
      if (type == null) throw new ErrorResponse(404, "Unknown path");
      try (var in = Web.class.getResourceAsStream(path)) {
        send(x, 200, type, in.readAllBytes());
      }
      return null;
    }
    if (!read && Set.of("/login", "/logout").contains(path)) {
      if (path.equals("/login")) token = auth.login(body(x).path("password").textValue());
      else {
        auth.logout(token);
        token = "";
      }
      x.getResponseHeaders()
          .set(
              "Set-Cookie",
              cookie
                  + "="
                  + token
                  + "; Path=/; HttpOnly; SameSite=Strict; Max-Age="
                  + (token.isEmpty() ? 0 : 604800)
                  + (host.isEmpty() ? "" : "; Secure"));
      return obj("ok", true);
    }
    if (!auth.valid(token)) throw new ErrorResponse(401, "Sign in to your workspace.");
    if (read && path.equals("/live")) {
      var q = query(x.getRequestURI().getRawQuery());
      String key = q.getOrDefault("key", ""), tid = q.getOrDefault("tid", "");
      check(!key.isBlank() && !tid.isBlank(), "Missing key or tid");
      return Presentation.liveView(store.read("board"), key, tid);
    }
    if (read && path.equals("/secrets")) return secrets.status();
    if (read) return Presentation.present(store.read("board"));
    if (path.equals("/secrets")) {
      var body = body(x);
      String id = s(body, "id"), value = body.path("value").isTextual() ? s(body, "value") : "";
      secrets.save(id, value);
      return secrets.status();
    }
    if (!path.equals("/change")) throw new ErrorResponse(404, "Unknown path");
    var change = body(x);
    var result = store.modifyExternal(version(change), b -> Board.action(b, change),
        (before, after) -> github.issues.apply(before, after, change));
    if (Set.of("project", "new").contains(s(change, "op"))) scheduler.execute(github::pollAll);
    return Presentation.present(result);
  }
}
