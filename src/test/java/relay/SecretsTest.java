package relay;

import static org.junit.jupiter.api.Assertions.*;
import static relay.Json.*;

import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

class SecretsTest {
  @TempDir Path temp;
  Store store;
  Secrets secrets;

  @BeforeEach
  void setup() throws Exception {
    store = new Store(temp.resolve("data"));
    secrets = new Secrets(store);
  }

  @Test
  void vaultRoundTripHidesPlaintextAndLast4Only() throws Exception {
    secrets.save("CURSOR_API_KEY", "cursor-secret-9876");
    assertEquals("cursor-secret-9876", secrets.get("CURSOR_API_KEY"));
    var status = secrets.status().toString();
    assertFalse(status.contains("cursor-secret-9876"));
    assertTrue(status.contains("9876"));
    assertTrue(secrets.status().at("/slots/0/present").asBoolean());
    String sqlite =
        new String(Files.readAllBytes(store.data.resolve("relay.sqlite")), java.nio.charset.StandardCharsets.ISO_8859_1);
    assertFalse(sqlite.contains("cursor-secret-9876"));
    assertFalse(store.read("secrets").toString().contains("cursor-secret-9876"));
    secrets.save("CURSOR_API_KEY", "");
    assertEquals("", secrets.get("CURSOR_API_KEY"));
    assertFalse(secrets.status().at("/slots/0/present").asBoolean());
  }

  @Test
  void wrongKeyFileFailsClosed() throws Exception {
    secrets.save("CODEX_API_KEY", "codex-secret-value");
    Files.write(store.data.resolve("secrets.key"), new byte[32]);
    var broken = new Secrets(store);
    assertThrows(IllegalArgumentException.class, broken::status);
    assertThrows(IllegalArgumentException.class, () -> broken.get("CODEX_API_KEY"));
  }

  @Test
  void adapterInjectionOmitsUnrelatedSlots() throws Exception {
    secrets.save("CURSOR_API_KEY", "cursor-key");
    secrets.save("CODEX_API_KEY", "codex-key");
    secrets.save("ANTHROPIC_API_KEY", "anthropic-key");
    var cursor = secrets.forAdapter("Cursor");
    assertEquals("cursor-key", cursor.get("CURSOR_API_KEY"));
    assertFalse(cursor.containsKey("CODEX_API_KEY"));
    assertFalse(cursor.containsKey("ANTHROPIC_API_KEY"));
    var env = new HashMap<String, String>();
    env.put("ANTHROPIC_API_KEY", "leftover");
    env.put("CODEX_API_KEY", "leftover-codex");
    env.put("RELAY_GITHUB_TOKEN", "gh");
    env.put("PATH", "keep");
    Runner.sanitize(env, cursor);
    assertEquals("cursor-key", env.get("CURSOR_API_KEY"));
    assertFalse(env.containsKey("ANTHROPIC_API_KEY"));
    assertFalse(env.containsKey("CODEX_API_KEY"));
    assertFalse(env.containsKey("RELAY_GITHUB_TOKEN"));
    assertEquals("keep", env.get("PATH"));
  }

  @Test
  void secretsHttpNeverReturnsPlaintextAndBoardStaysClean() throws Exception {
    store.modify(null, b -> Board.action(b, obj("op", "new", "values", obj("key", "PR", "name", "Test"))));
    try (var web = new Web(store, "", 0);
        var client = HttpClient.newHttpClient()) {
      web.auth.password("secrets password");
      web.start();
      URI base = URI.create("http://127.0.0.1:" + web.server.getAddress().getPort());
      var handler = HttpResponse.BodyHandlers.ofString();
      assertEquals(
          401,
          client.send(HttpRequest.newBuilder(base.resolve("/secrets")).build(), handler).statusCode());
      var login =
          client.send(
              HttpRequest.newBuilder(base.resolve("/login"))
                  .header("X-Relay", "1")
                  .POST(HttpRequest.BodyPublishers.ofString(obj("password", "secrets password").toString()))
                  .build(),
              handler);
      String cookie = login.headers().firstValue("Set-Cookie").orElseThrow().split(";")[0];
      var saved =
          client.send(
              HttpRequest.newBuilder(base.resolve("/secrets"))
                  .header("Cookie", cookie)
                  .header("X-Relay", "1")
                  .POST(
                      HttpRequest.BodyPublishers.ofString(
                          obj("id", "GEMINI_API_KEY", "value", "gemini-secret-4321").toString()))
                  .build(),
              handler);
      assertEquals(200, saved.statusCode());
      assertFalse(saved.body().contains("gemini-secret-4321"));
      assertTrue(saved.body().contains("4321"));
      var board =
          client.send(
              HttpRequest.newBuilder(base.resolve("/board")).header("Cookie", cookie).build(), handler);
      assertEquals(200, board.statusCode());
      assertFalse(board.body().contains("gemini-secret-4321"));
      assertFalse(board.body().contains("GEMINI_API_KEY"));
      var mcp = new Bridge(store).call("read_board", obj("key", "PR")).toString();
      assertFalse(mcp.contains("gemini-secret-4321"));
      assertFalse(mcp.contains("GEMINI_API_KEY"));
    }
  }

  @Test
  void credentialsModeIsNotAnMcpTool() throws Exception {
    String tools = Files.readString(Path.of("src/main/resources/tools.json"));
    assertFalse(tools.contains("\"name\": \"credentials\"") || tools.contains("\"name\":\"credentials\""));
    assertFalse(tools.toLowerCase(Locale.ROOT).contains("api_key"));
    assertTrue(tools.contains("\"model\""));
    var listed = new Bridge(store).respond(obj("id", 1, "method", "tools/list")).toString();
    assertFalse(listed.contains("\"credentials\""));
  }

  @Test
  void runnerTreatsVaultOrInjectedKeysAsSignedIn() throws Exception {
    var runner = new Runner();
    runner.keys = Map.of("CODEX_API_KEY", "codex-from-vault");
    assertTrue(runner.hasSecret("CODEX_API_KEY"));
    runner.keys = Map.of("CURSOR_API_KEY", "cursor-from-vault");
    assertTrue(runner.hasSecret("CURSOR_API_KEY"));
    runner.keys = Map.of();
    secrets.save("CODEX_API_KEY", "stored");
    // Default data dir is not this temp vault; injected keys are the worker contract.
    assertFalse(new Runner().keys.containsKey("CODEX_API_KEY"));
  }
}
