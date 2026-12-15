package relay;

import static relay.Json.*;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Path;
import java.util.List;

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
    for (Adapter adapter : ALL)
      if (adapter.id().equalsIgnoreCase(value == null ? "" : value.strip())) return adapter.id();
    return ALL.get(0).id();
  }

  static boolean known(String value) {
    for (Adapter adapter : ALL)
      if (adapter.id().equalsIgnoreCase(value == null ? "" : value.strip())) return true;
    return false;
  }

  static Adapter adapter(String name) {
    String id = normalize(name);
    for (Adapter adapter : ALL) if (adapter.id().equals(id)) return adapter;
    return ALL.get(0);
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
