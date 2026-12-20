package relay;

import static relay.Json.*;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * Registry of worker backends. To add another CLI agent: implement {@link Adapter}, append it to
 * {@link #ALL}, and ship any Connect/launcher scripts the UI or docs need. Board validation, the
 * settings picker, HostedWorker, Runner, and CloudWorker all read from this list. Shared prompts
 * and root {@code AGENTS.md} stay agent-agnostic so new adapters inherit the same cheap contract.
 */
final class Agents {
  private Agents() {}

  private static final List<Adapter> ALL = List.of(CodexAdapter.INSTANCE, CursorAdapter.INSTANCE);

  static final List<String> NAMES = ALL.stream().map(Adapter::id).toList();

  static String normalize(String value) {
    String raw = value == null ? "" : value.strip();
    if (raw.isEmpty()) return ALL.get(0).id();
    for (Adapter adapter : ALL)
      if (adapter.id().equalsIgnoreCase(raw)) return adapter.id();
    throw new IllegalArgumentException("Unknown agent: " + raw);
  }

  static boolean known(String value) {
    for (Adapter adapter : ALL)
      if (adapter.id().equalsIgnoreCase(value == null ? "" : value.strip())) return true;
    return false;
  }

  static Adapter adapter(String name) {
    String id = normalize(name);
    for (Adapter adapter : ALL) if (adapter.id().equals(id)) return adapter;
    throw new IllegalArgumentException("Unknown agent: " + name);
  }

  interface Adapter {
    String id();

    String resolve(Runner runner, Path repo) throws Exception;

    void invoke(Runner runner, String exe, Path checkout, String prompt, Path output, Path schema)
        throws Exception;

    /** Whether the Relay cloud supervisor can run this agent in its isolated job image. */
    default boolean cloudSupported() {
      return false;
    }

    /** Secret names this adapter may receive. Other workspace keys stay out of the child. */
    default List<String> secretNames() {
      return List.of();
    }

    /** True when a saved API key is enough to start without an interactive CLI login. */
    default boolean savedKeyEnough() {
      return false;
    }

    default void inject(Map<String, String> env, Map<String, String> keys) {
      if (keys == null) return;
      for (String name : secretNames()) {
        String value = keys.get(name);
        if (value != null && !value.isBlank()) env.put(name, value);
      }
    }

    default String reviewHint(JsonNode schema) {
      return "";
    }
  }

  private enum CodexAdapter implements Adapter {
    INSTANCE;

    @Override
    public String id() {
      return "Codex";
    }

    @Override
    public boolean cloudSupported() {
      return true;
    }

    @Override
    public List<String> secretNames() {
      return List.of("CODEX_API_KEY");
    }

    @Override
    public boolean savedKeyEnough() {
      return true;
    }

    @Override
    public String resolve(Runner runner, Path repo) throws Exception {
      return runner.resolveCodex(repo);
    }

    @Override
    public void invoke(
        Runner runner, String exe, Path checkout, String prompt, Path output, Path schema)
        throws Exception {
      // Prefer the overridable 5-arg hook so CloudWorker can wrap stages in systemd.
      runner.invoke(exe, checkout, prompt, output, schema);
    }
  }

  private enum CursorAdapter implements Adapter {
    INSTANCE;

    @Override
    public String id() {
      return "Cursor";
    }

    @Override
    public boolean cloudSupported() {
      return true;
    }

    @Override
    public List<String> secretNames() {
      return List.of("CURSOR_API_KEY");
    }

    @Override
    public boolean savedKeyEnough() {
      return true;
    }

    @Override
    public void inject(Map<String, String> env, Map<String, String> keys) {
      Adapter.super.inject(env, keys);
      if (keys == null) return;
      String grok = keys.get("GROK_BUILD_API_KEY");
      if (grok != null && !grok.isBlank() && !env.containsKey("CURSOR_API_KEY"))
        env.put("GROK_BUILD_API_KEY", grok);
    }

    @Override
    public String resolve(Runner runner, Path repo) throws Exception {
      return runner.resolveCursor(repo);
    }

    @Override
    public void invoke(
        Runner runner, String exe, Path checkout, String prompt, Path output, Path schema)
        throws Exception {
      runner.invokeCursor(exe, checkout, prompt, output, schema);
    }

    @Override
    public String reviewHint(JsonNode schema) {
      return "\nRespond with a single JSON object only, matching this schema: "
          + schema
          + " Keep evidence short and owner-facing (what changed, tests run, gaps)."
          + " Do not wrap it in markdown or add commentary outside the JSON object.";
    }
  }
}
