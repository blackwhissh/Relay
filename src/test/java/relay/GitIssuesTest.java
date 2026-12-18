package relay;

import static org.junit.jupiter.api.Assertions.*;
import static relay.Json.*;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class GitIssuesTest {
  private static final String ISSUES = "/issues?state=all&sort=created&direction=asc&per_page=100&page=";

  @Test
  void readsPastFullPagesAndSkipsPullRequestsAndEmptyCommentLists() throws Exception {
    var first = JSON.createArrayNode();
    for (int i = 1; i <= 100; i++) {
      var issue = obj("number", i, "body", "<!-- relay-id: QR-" + i + " -->", "comments", 0);
      if (i <= 14) issue.set("pull_request", obj());
      first.add(issue);
    }
    var comments = JSON.createArrayNode();
    for (int i = 1; i <= 100; i++) comments.add(obj("body", "comment " + i));
    var github = new GitIssues() {
      @Override JsonNode request(String repo, String suffix, String method, JsonNode body) {
        assertEquals("GET", method);
        return switch (suffix) {
          case ISSUES + "1" -> first;
          case ISSUES + "2" -> JSON.createArrayNode().add(obj("number", 101,
              "body", "<!-- relay-id: QR-101 -->", "comments", 101));
          case "/issues/101/comments?per_page=100&page=1" -> comments;
          case "/issues/101/comments?per_page=100&page=2" -> JSON.createArrayNode().add(obj("body", "last"));
          default -> throw new AssertionError(suffix);
        };
      }
    };
    var tickets = github.read("owner/repo");
    assertEquals(87, tickets.size());
    assertEquals("QR-15", s(tickets.get(0), "id"));
    assertEquals("last", tickets.get(86).at("/comments/100/text").asText());
  }

  @Test
  void successfulRefreshClearsRecentFailure(@TempDir Path temp) throws Exception {
    var store = new Store(temp);
    new Bridge(store).call("create_project", obj("key", "QR", "name", "Karte", "version", 0));
    store.modify(null, b -> Board.project(b, "QR").put("repo", "owner/repo").put("sync", true));
    var github = new Github(store, new GitIssues() {
      boolean first = true;
      @Override void refresh(Store ignored, JsonNode project) throws IOException {
        if (first) {
          first = false;
          throw new IOException("page unavailable");
        }
      }
    }) {
      @Override com.fasterxml.jackson.databind.node.ObjectNode inspect(JsonNode p) {
        return obj("checks", obj());
      }
    };
    github.pollAll();
    assertTrue(Board.project(store.read("board"), "QR").path("report").has("error"));
    github.pollAll();
    var report = Board.project(store.read("board"), "QR").path("report");
    assertFalse(report.has("error"));
    assertTrue(report.has("checks"));
  }

  @Test
  void failedSecondPageLeavesBoardUntouched(@TempDir Path temp) throws Exception {
    var store = new Store(temp);
    new Bridge(store).call("create_project", obj("key", "QR", "name", "Karte", "version", 0));
    store.modify(null, b -> Board.project(b, "QR").put("repo", "owner/repo").put("sync", true));
    var before = store.read("board");
    var github = new GitIssues() {
      @Override JsonNode request(String repo, String suffix, String method, JsonNode body) throws IOException {
        if (suffix.equals(ISSUES + "2")) throw new IOException("second page unavailable");
        assertEquals(ISSUES + "1", suffix);
        var page = JSON.createArrayNode();
        for (int i = 1; i <= 100; i++)
          page.add(obj("number", i, "body", "<!-- relay-id: QR-" + i + " -->", "comments", 0));
        return page;
      }
    };
    assertThrows(IOException.class, () -> github.refresh(store, Board.project(before, "QR")));
    assertEquals(before, store.read("board"));
  }
}
