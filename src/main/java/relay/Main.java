package relay;

import static relay.Json.*;

import java.awt.Desktop;
import java.net.URI;
import java.nio.file.*;
import java.util.*;

public class Main {
  public static void main(String[] args) throws Exception {
    var options = new ArrayDeque<>(List.of(args));
    String mode = options.isEmpty() ? "server" : options.removeFirst();
    Path root = Path.of(System.getProperty("relay.root", ".")).toAbsolutePath().normalize();
    Store store = new Store(root.resolve(System.getenv().getOrDefault("RELAY_DATA", "data")));
    switch (mode) {
      case "bridge" -> new Bridge(store).run();
      case "credentials" -> {
        check(options.size() == 1, "Use credentials Codex|Cursor");
        String agent = options.removeFirst();
        check(Agents.known(agent), "Unknown agent: " + agent);
        System.out.println(new Secrets(store).credentials(agent));
      }
      case "cloud-worker" -> new CloudWorker(store, Path.of(System.getenv().getOrDefault("RELAY_CLOUD_ROOT", "/opt/relay-cloud"))).run();
      case "gitlink" -> {
        check(options.size() >= 2 && options.size() <= 3,
            "Use gitlink PROJECT LOCAL_CHECKOUT [SSH_HOST]");
        String key = options.removeFirst().toUpperCase(Locale.ROOT);
        Path repo = Path.of(options.removeFirst()).toRealPath();
        String sshHost = options.isEmpty() ? "relay-gcp" : options.removeFirst();
        new GitLink(key, repo, sshHost).run();
      }
      case "hosted-worker" -> {
        check(options.size() >= 2 && options.size() <= 4,
            "Use hosted-worker PROJECT LOCAL_CHECKOUT [SSH_HOST] [--watch]");
        String key = options.removeFirst().toUpperCase(Locale.ROOT);
        Path repo = Path.of(options.removeFirst()).toRealPath();
        String sshHost = options.isEmpty() || options.peekFirst().equals("--watch") ? "relay-gcp" : options.removeFirst();
        boolean watch = !options.isEmpty() && options.removeFirst().equals("--watch");
        new HostedWorker(key, repo, sshHost, watch ? Integer.MAX_VALUE : 1, watch).run();
      }
      case "queue" -> new Worker(store, new Runner()).queue();
      case "worker" -> {
        check(
            options.size() >= 2,
            "Use worker PROJECT CHECKOUT [--limit N] [--watch] [--recover ID]");
        String key = options.removeFirst().toUpperCase(Locale.ROOT);
        Path repo = Path.of(options.removeFirst()).toAbsolutePath().normalize();
        int max = 1;
        boolean watch = false;
        String recover = "";
        while (!options.isEmpty())
          switch (options.removeFirst()) {
            case "--limit" -> max = Integer.parseInt(options.removeFirst());
            case "--watch" -> watch = true;
            case "--recover" -> {
              recover = options.removeFirst();
              check(!recover.isBlank(), "Missing recovery ID.");
            }
            default -> throw new IllegalArgumentException("Invalid worker option");
          }
        new Worker(store, new Runner()).run(key, repo, max, watch, recover);
      }
      case "server" -> serve(store, options);
      default -> throw new IllegalArgumentException("Choose server, bridge, queue, worker or credentials.");
    }
  }

  static void serve(Store store, Deque<String> options) throws Exception {
    boolean reset = false, open = false;
    int port = 8765;
    while (!options.isEmpty())
      switch (options.removeFirst()) {
        case "--open" -> open = true;
        case "--port" -> port = Integer.parseInt(options.removeFirst());
        case "--reset-password" -> reset = true;
        default -> throw new IllegalArgumentException("Invalid server option");
      }
    String host = System.getenv().getOrDefault("RELAY_HOST", "");
    var web = new Web(store, host, port);
    if (reset || store.read("account").isEmpty()) {
      String bootstrap = System.getenv("RELAY_BOOTSTRAP_PASSWORD");
      if (bootstrap != null && !bootstrap.isBlank() && store.read("account").isEmpty() && !reset) {
        web.auth.password(bootstrap);
        System.err.println("Passphrase set from RELAY_BOOTSTRAP_PASSWORD. Unset that variable.");
      } else {
        var console = System.console();
        check(console != null, "Run in an interactive terminal to set a passphrase.");
        while (true) {
          char[] first = console.readPassword("Private passphrase (12–256 characters): ");
          check(first != null, "Setup cancelled.");
          char[] second = console.readPassword("Repeat: ");
          try {
            check(Arrays.equals(first, second), "Passphrases must match.");
            web.auth.password(new String(first));
            break;
          } catch (IllegalArgumentException ex) {
            System.err.println(ex.getMessage());
          } finally {
            Arrays.fill(first, ' ');
            if (second != null) Arrays.fill(second, ' ');
          }
        }
      }
    }
    Runtime.getRuntime().addShutdownHook(new Thread(web::close));
    web.start();
    String url =
        host.isEmpty()
            ? "http://127.0.0.1:" + web.server.getAddress().getPort()
            : "https://" + host;
    System.out.println("Relay is running at " + url);
    if (open && host.isEmpty() && Desktop.isDesktopSupported())
      Desktop.getDesktop().browse(URI.create(url));
  }
}
