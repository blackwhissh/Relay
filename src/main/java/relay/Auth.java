package relay;

import static java.nio.charset.StandardCharsets.UTF_8;
import static relay.Json.*;

import java.security.*;
import java.time.Instant;
import java.util.*;
import org.bouncycastle.crypto.generators.SCrypt;

class Auth {
  final Store store;
  final Deque<Long> failed = new ArrayDeque<>();
  static final HexFormat hex = HexFormat.of();
  static final SecureRandom rng = new SecureRandom();

  Auth(Store store) {
    this.store = store;
  }

  static String random(int n) {
    byte[] bytes = new byte[n];
    rng.nextBytes(bytes);
    return hex.formatHex(bytes);
  }

  static byte[] digest(String password, String salt) {
    return SCrypt.generate(password.getBytes(UTF_8), hex.parseHex(salt), 32768, 8, 3, 64);
  }

  static String hash(String token) throws Exception {
    return hex.formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(UTF_8)));
  }

  static long seconds() {
    return Instant.now().getEpochSecond();
  }

  void password(String value) throws Exception {
    int n = value.codePointCount(0, value.length());
    check(n >= 12 && n <= 256, "Choose 12–256 characters.");
    String salt = random(16);
    var account = obj("salt", salt, "hash", hex.formatHex(digest(value, salt)));
    store.write(
        db -> {
          Store.put(db, "account", account);
          Store.put(db, "sessions", obj());
          return null;
        });
  }

  boolean valid(String token) throws Exception {
    return !token.isEmpty() && store.read("sessions").path(hash(token)).asLong() > seconds();
  }

  synchronized String login(String pwd) throws Exception {
    long at = seconds();
    while (!failed.isEmpty() && failed.peekFirst() < at - 120) failed.removeFirst();
    if (failed.size() >= 8)
      throw new Web.ErrorResponse(429, "Too many attempts. Try again in two minutes.");
    var acct = store.read("account");
    if (acct.isEmpty()
        || pwd == null
        || pwd.codePointCount(0, pwd.length()) > 256
        || !MessageDigest.isEqual(hex.parseHex(s(acct, "hash")), digest(pwd, s(acct, "salt")))) {
      failed.add(at);
      throw new Web.ErrorResponse(401, "Incorrect passphrase.");
    }
    failed.clear();
    String token = random(32), key = hash(token);
    store.write(
        db -> {
          check(acct.equals(Store.get(db, "account")), "Passphrase changed. Sign in again.");
          var sessions = Store.get(db, "sessions");
          var it = sessions.elements();
          while (it.hasNext()) if (it.next().asLong() <= at) it.remove();
          sessions.put(key, at + 604800);
          Store.put(db, "sessions", sessions);
          return null;
        });
    return token;
  }

  void logout(String token) throws Exception {
    String key = hash(token);
    store.write(
        db -> {
          var sessions = Store.get(db, "sessions");
          sessions.remove(key);
          Store.put(db, "sessions", sessions);
          return null;
        });
  }
}
