package relay;

import static relay.Json.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.*;
import java.sql.*;
import java.util.List;
import java.util.function.Consumer;

class Store {
  final Path data;

  Store(Path data) throws Exception {
    this.data = data.toAbsolutePath();
    if (data.getFileSystem().supportedFileAttributeViews().contains("posix"))
      Files.createDirectories(
          data,
          java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
              java.nio.file.attribute.PosixFilePermissions.fromString("rwx------")));
    else Files.createDirectories(data);
    try (var db = open();
        var st = db.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS kv (k TEXT PRIMARY KEY, v TEXT NOT NULL)");
    }
  }

  Connection open() throws SQLException {
    var cfg = new org.sqlite.SQLiteConfig();
    cfg.setBusyTimeout(10000);
    cfg.setTransactionMode(org.sqlite.SQLiteConfig.TransactionMode.IMMEDIATE);
    return cfg.createConnection("jdbc:sqlite:" + data.resolve("relay.sqlite"));
  }

  static ObjectNode get(Connection db, String key) throws SQLException {
    try (var st = db.prepareStatement("SELECT v FROM kv WHERE k=?")) {
      st.setString(1, key);
      try (var rs = st.executeQuery()) {
        if (rs.next()) return (ObjectNode) parse(rs.getString(1));
        return key.equals("board") ? obj("version", 0, "projects", List.of()) : obj();
      }
    }
  }

  static void put(Connection db, String key, ObjectNode value) throws SQLException {
    try (var st = db.prepareStatement("INSERT OR REPLACE INTO kv VALUES (?,?)")) {
      st.setString(1, key);
      st.setString(2, value.toString());
      st.executeUpdate();
    }
  }

  ObjectNode read(String key) throws SQLException {
    try (var db = open()) {
      return get(db, key);
    }
  }

  interface Write<T> {
    T run(Connection db) throws SQLException;
  }

  <T> T write(Write<T> fn) throws SQLException {
    try (var db = open()) {
      db.setAutoCommit(false);
      try {
        T result = fn.run(db);
        db.commit();
        return result;
      } catch (Exception e) {
        db.rollback();
        throw e;
      }
    }
  }

  static class Conflict extends IllegalArgumentException {
    Conflict() {
      super("The board changed on another device. Reload before saving.");
    }
  }

  ObjectNode modify(Long expected, Consumer<ObjectNode> change) throws SQLException {
    return modify(expected, change, true);
  }

  // Liveness updates use the same transaction lock as edits. They do not invalidate
  // an open ticket form or its Run Agent confirmation on another device.
  ObjectNode modify(Long expected, Consumer<ObjectNode> change, boolean bumpVersion) throws SQLException {
    return write(
        db -> {
          var b = get(db, "board");
          long v = version(b);
          if (expected != null && expected != v) throw new Conflict();
          change.accept(b);
          if (bumpVersion) b.put("version", Math.incrementExact(v));
          put(db, "board", b);
          return b;
        });
  }

  interface ExternalChange {
    void run(ObjectNode before, ObjectNode after) throws Exception;
  }

  ObjectNode modifyExternal(Long expected, Consumer<ObjectNode> change, ExternalChange external)
      throws Exception {
    try (var db = open()) {
      db.setAutoCommit(false);
      try {
        var before = get(db, "board");
        long v = version(before);
        if (expected != null && expected != v) throw new Conflict();
        var after = before.deepCopy();
        change.accept(after);
        external.run(before, after);
        after.put("version", Math.incrementExact(v));
        put(db, "board", after);
        db.commit();
        return after;
      } catch (Exception e) {
        db.rollback();
        throw e;
      }
    }
  }
}
