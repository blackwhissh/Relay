package relay;

import static relay.Json.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.util.*;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** Encrypted workspace API-key vault. Ciphertext lives in SQLite; the AES key stays in RELAY_DATA. */
final class Secrets {
  static final List<String> SLOTS =
      List.of("CURSOR_API_KEY", "CODEX_API_KEY", "ANTHROPIC_API_KEY", "GEMINI_API_KEY");
  private static final Map<String, String> LABELS =
      Map.of(
          "CURSOR_API_KEY", "Cursor / Grok Build CLI",
          "CODEX_API_KEY", "Codex exec (CODEX_API_KEY; OPENAI_API_KEY is not used)",
          "ANTHROPIC_API_KEY", "Anthropic (stored for the next Claude adapter)",
          "GEMINI_API_KEY", "Gemini (stored for the next Gemini adapter)");
  private static final int GCM_TAG_BITS = 128;
  private static final int NONCE_BYTES = 12;
  private static final SecureRandom RNG = new SecureRandom();

  final Store store;

  Secrets(Store store) {
    this.store = store;
  }

  static Path dataDir() {
    Path root = Path.of(System.getProperty("relay.root", ".")).toAbsolutePath().normalize();
    return root.resolve(System.getenv().getOrDefault("RELAY_DATA", "data")).toAbsolutePath().normalize();
  }

  static boolean known(String id) {
    return SLOTS.contains(id);
  }

  ObjectNode status() throws Exception {
    var slots = obj().putArray("slots");
    var data = load();
    for (String id : SLOTS) {
      var row = data.path(id);
      String value = s(row, "value");
      boolean present = !value.isBlank();
      slots.add(
          obj(
              "id",
              id,
              "label",
              LABELS.get(id),
              "present",
              present,
              "last4",
              present && value.length() >= 4 ? value.substring(value.length() - 4) : "",
              "updatedAt",
              present ? s(row, "updatedAt") : ""));
    }
    return obj().set("slots", slots);
  }

  void save(String id, String value) throws Exception {
    check(known(id), "Unknown secret slot");
    String next = value == null ? "" : value.strip();
    check(next.codePointCount(0, next.length()) <= 512, "Secret is too long");
    var data = load();
    if (next.isEmpty()) data.remove(id);
    else data.set(id, obj("value", next, "updatedAt", now()));
    persist(data);
  }

  String get(String id) throws Exception {
    check(known(id), "Unknown secret slot");
    return s(load().path(id), "value");
  }

  /** Vault first, then process environment. Cursor also accepts GROK_BUILD_API_KEY. */
  Map<String, String> resolve(List<String> names) throws Exception {
    var out = new LinkedHashMap<String, String>();
    for (String name : names) {
      String value = known(name) ? get(name) : "";
      if (value.isBlank()) value = env(name);
      if (name.equals("CURSOR_API_KEY") && value.isBlank()) {
        value = env("GROK_BUILD_API_KEY");
        if (!value.isBlank()) out.put("GROK_BUILD_API_KEY", value);
      }
      if (!value.isBlank()) out.put(name, value);
    }
    return out;
  }

  Map<String, String> forAdapter(String agent) throws Exception {
    return resolve(Agents.adapter(agent).secretNames());
  }

  ObjectNode credentials(String agent) throws Exception {
    var adapter = Agents.adapter(agent);
    var body = obj();
    for (var entry : forAdapter(adapter.id()).entrySet()) body.put(entry.getKey(), entry.getValue());
    return body;
  }

  static String redact(String text, Collection<String> secrets) {
    if (text == null || text.isEmpty() || secrets == null) return text == null ? "" : text;
    String out = text;
    for (String secret : secrets) {
      if (secret == null || secret.length() < 4) continue;
      out = out.replace(secret, "[redacted]");
    }
    return out;
  }

  static String env(String name) {
    String value = System.getenv(name);
    return value == null ? "" : value.strip();
  }

  static boolean present(String value) {
    return value != null && !value.isBlank();
  }

  private ObjectNode load() throws Exception {
    var stored = store.read("secrets");
    String blob = s(stored, "blob");
    if (blob.isBlank()) return obj();
    byte[] plain = decrypt(blob);
    var node = parse(new String(plain, StandardCharsets.UTF_8));
    check(node.isObject(), "Secrets vault is unreadable");
    return (ObjectNode) node;
  }

  private void persist(ObjectNode data) throws Exception {
    String blob = encrypt(data.toString().getBytes(StandardCharsets.UTF_8));
    store.write(
        db -> {
          Store.put(db, "secrets", obj("blob", blob));
          return null;
        });
  }

  private byte[] key() throws Exception {
    Path file = store.data.resolve("secrets.key");
    if (!Files.isRegularFile(file)) {
      byte[] created = new byte[32];
      RNG.nextBytes(created);
      Path tmp = store.data.resolve("secrets.key.tmp");
      Files.write(tmp, created);
      restrict(tmp);
      Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      restrict(file);
    }
    byte[] key = Files.readAllBytes(file);
    check(key.length == 32, "Secrets key file is invalid");
    restrict(file);
    return key;
  }

  private static void restrict(Path file) throws Exception {
    if (file.getFileSystem().supportedFileAttributeViews().contains("posix"))
      Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
  }

  private String encrypt(byte[] plain) throws Exception {
    byte[] nonce = new byte[NONCE_BYTES];
    RNG.nextBytes(nonce);
    var cipher = Cipher.getInstance("AES/GCM/NoPadding");
    cipher.init(
        Cipher.ENCRYPT_MODE, new SecretKeySpec(key(), "AES"), new GCMParameterSpec(GCM_TAG_BITS, nonce));
    byte[] packed = cipher.doFinal(plain);
    byte[] all = new byte[nonce.length + packed.length];
    System.arraycopy(nonce, 0, all, 0, nonce.length);
    System.arraycopy(packed, 0, all, nonce.length, packed.length);
    return Base64.getEncoder().encodeToString(all);
  }

  private byte[] decrypt(String blob) throws Exception {
    byte[] all;
    try {
      all = Base64.getDecoder().decode(blob);
    } catch (IllegalArgumentException ex) {
      throw new IllegalArgumentException("Secrets vault is unreadable");
    }
    check(all.length > NONCE_BYTES, "Secrets vault is unreadable");
    byte[] nonce = Arrays.copyOfRange(all, 0, NONCE_BYTES);
    byte[] packed = Arrays.copyOfRange(all, NONCE_BYTES, all.length);
    try {
      var cipher = Cipher.getInstance("AES/GCM/NoPadding");
      cipher.init(
          Cipher.DECRYPT_MODE,
          new SecretKeySpec(key(), "AES"),
          new GCMParameterSpec(GCM_TAG_BITS, nonce));
      return cipher.doFinal(packed);
    } catch (Exception ex) {
      throw new IllegalArgumentException("Secrets vault is unreadable");
    }
  }
}
