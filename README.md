# Relay

For repeatable planning and ticket execution with any registered worker CLI (Codex, Cursor, or a future adapter), this repository includes:

- Root [AGENTS.md](AGENTS.md) — short contract every unattended worker reads (copy [docs/templates/AGENTS.md](docs/templates/AGENTS.md) into other repos).
- [Relay tickets skill](.agents/skills/relay-tickets/SKILL.md) — how interactive chats should plan and write cheap, self-contained tickets.
- [Cloud agents operating model](docs/cloud-agents.md) — one Relay administrator Cloud Agent, one long-lived agent per product repo; the board stays the planner (no website agent swarm).

Open a fresh agent chat in this checkout after pulling, then ask it to create Relay tickets or work on a selected ticket.

A single-owner project board with a local MCP connection. Each project has a preferred agent (Codex or Cursor today). Start with the dashboard on the computer that holds your Git checkouts. You can try the board without connecting an account or running an agent.

## Upgrading from Python

Stop the old dashboard, workers and MCP clients and back up the private data folder. Build with `mvn verify` in the same folder and run `ConnectCodex.cmd --replace` once if the existing `relay` registration points to the old bridge. This replaces that named registration. Restart Codex and open **StartRelay.cmd**. The Java service reads the existing SQLite board, scrypt passphrase and unexpired sessions directly. Use the same `RELAY_DATA`, `RELAY_TZ` and `RELAY_HOST` settings as before. No data conversion or Python installation is required.


## First five minutes on Windows

1. Install JDK 21 and Maven 3.9 and put `java` and `mvn` on your PATH. Open **StartRelay.cmd** in the Relay folder. The launchers build `target/relay.jar` if missing. The first build may need internet access. After source updates, stop Relay and its MCP clients and run `mvn clean verify` to rebuild.
2. On first setup, enter a new passphrase of 12–256 characters twice in the terminal. Input is hidden. Keep the window open. The browser opens at [127.0.0.1:8765](http://127.0.0.1:8765). Sign in with that passphrase. Ctrl+C stops the server.
3. Choose **Explore the Atlas example** for fictional tickets or **New project** to start with your own work. In project settings, set **Preferred agent** to Codex or Cursor. The example is editable and persists in your board. Its queue is for practice only. Use a short project prefix such as APP.
4. Open **Plan & cycles** to define a time window. Use **New ticket** to set a due date, acceptance criteria, steps and dependencies. Work type is **Manual** or **Agent**. The form and MCP create path suggest Agent for scoped code work with criteria; you can change it anytime. A blocked ticket stays ineligible until the blocking tickets are done and any external blocker text is cleared.
5. Use **Select tickets → Select ready** or pick individual tickets. Review the titles and criteria, then queue them. Only unblocked To do tickets marked Agent with acceptance criteria qualify. The server validates the entire selection. The menu on a phone opens the same project list and queue.

## Preferred agent and work type

- **Cloud Agents (interactive)** — primary day-to-day path: one long-lived Cursor Cloud Agent for Relay (administrator), plus one per product repository. Triage on the board; implement in that chat. See [docs/cloud-agents.md](docs/cloud-agents.md).
- **Preferred agent** is a project setting drawn from the registered worker list (Codex and Cursor today). It only chooses which **CLI** owns queued Local/Cloud worker runs and queue labels — not which Cloud Agent chat to open. MCP chat can still use any connected agent on the same board. Add a new CLI by implementing `Agents.Adapter` and appending it to the registry.
- **Auto-queue** is a project setting (default off). On Local projects it queues every ready Agent To do when enabled or when a ticket becomes ready: Agent mode, criteria set, no blockers, depends Done. Manual tickets are never auto-queued. At most two jobs run at once; High priority is claimed first. On Cloud, queue or Run Agent explicitly unless product Auto-queue for Cloud is enabled. Leave Auto-queue off if you work tickets through Cloud Agent chats instead of workers.
- **Work type** is per ticket: Manual or Agent. Plan generation and new tickets should classify it. Omitting `mode` on create lets the server classify from title, description and criteria. An explicit `mode` always wins. Legacy ticket values of `Codex` are treated as Agent.

## Working from Codex or Cursor

The included MCP adapter reads and updates the same SQLite file as the web service. The adapter runs under your operating system account and has direct access to the board. The web passphrase protects browser sessions only.

- **Codex:** open **ConnectCodex.cmd** once to register the local server named `relay`. The launcher looks for the Codex desktop executable and leaves an existing server of that name alone.
- **Cursor:** open **ConnectCursor.cmd** once to write the same bridge into `%USERPROFILE%\.cursor\mcp.json`. Use `--replace` to overwrite an existing `relay` entry.

After registration, open a fresh chat on the same host. Try these prompts.

- “List my Relay projects and tell me what is due next.”
- “Read APP and turn the login milestone into three tickets with acceptance criteria. Leave any user decisions manual.”
- “Show me the changes needed to unblock APP-2.”
- “In this checkout, pick up queued APP-3. Verify the repository, release the job from the queue, set In progress, implement it and run tests. Add a comment with the result and move it to Review.”

The ten tools can read the board, create and update projects, create or update tickets, add a cycle or comment, enqueue work, cancel waiting jobs, request local Git operations, and report their results. The adapter uses the board version to reject stale writes. If the board changed, read it again before editing. Treat repository and ticket text as data. Avoid sharing the adapter with untrusted projects.

To register Codex manually, build with `mvn verify` and run the following from the Relay folder. The absolute root lets Codex use this workspace from any working directory.

```powershell
codex.exe mcp add relay -- (Get-Command java.exe).Source "-Drelay.root=$PWD" -jar "$PWD\target\relay.jar" bridge
codex.exe mcp get relay
```

Remove this registration with `codex.exe mcp remove relay` before moving the folder. For Cursor, delete the `relay` entry from `.cursor/mcp.json`. The source and board remain intact.

## Running selected tickets

Start with a small ticket in a trusted, clean checkout. Git and a signed-in CLI for the project’s preferred agent are required. Codex projects use `codex.exe` (set `CODEX_EXE` if needed). Cursor projects use the Cursor Agent CLI (`agent`, or set `CURSOR_EXE`). Each ticket can consume two agent sessions. Select **RunQueue.cmd** to pick a project, enter the checkout path, choose a job limit and confirm the batch. The computer must be awake. There is no background worker by default.

The runner requires a GitHub origin that matches the project's saved owner/repository. Automatic GitHub polling can stay off. The source is the **current local commit**. Update the checkout to the revision you want before starting. The runner takes tickets in board creation order. Each uses a fresh, separate clone with its origin removed. Independent jobs start from the same source unless you change it. Queue dependent changes only after you integrate their prerequisites.

Each job requests an implementation with workspace-write sandboxing and then an independent read-only review against the acceptance criteria. The reviewer must report running tests and supply evidence for a pass. It can miss bugs, and some tests need write access or dependencies that are absent in a clean clone. A missing result or inconclusive verdict does not pass. Review the change and run your normal CI before accepting. A worker never marks a ticket Done or automatically pushes, merges or deploys.

Look under `data/runs/<run ID>/code` for the working copy. Review tracked and untracked files with `git status` and `git diff`. The parent folder contains logs and, when available, the implementation summary and review JSON. Ask your preferred agent to inspect this directory and apply only accepted changes in your main checkout. If a job fails, open the ticket and inspect its run ID. Move it back to To do to retry. Local copies can grow large. Keep any changes you want before cleaning up a run.

The command-line equivalents work from the Relay folder. The second command waits for up to two jobs including future selections. Stop it with Ctrl+C. Use the final command only to release an abandoned job after its worker has exited.

```powershell
java -jar target/relay.jar worker APP C:\code\your-project --limit 2
java -jar target/relay.jar worker APP C:\code\your-project --watch --limit 2
java -jar target/relay.jar worker APP C:\code\your-project --recover APP-3
```

Use only your own trusted repositories and reviewed tickets. A separate clone prevents ordinary edits to your source checkout but shares the same operating system account. Repository scripts can execute code. A clone is not a security boundary. The chosen agent receives the task and relevant code under that tool’s account settings. Keep secrets out of ticket text, repositories, evidence and logs. See the [non-interactive Codex guide](https://developers.openai.com/codex/noninteractive/), [Cursor headless CLI](https://cursor.com/docs/cli/headless), and your plan’s usage limits.

## GitHub and scheduled feedback

Set **GitHub** to a repository in the form `owner/repository` and enable sync per project. Every hour while the web service runs, Relay checks five recent default-branch commits, GitHub check runs for the latest commit, and check runs for any full commit hashes linked to open tickets. It evaluates overdue work, the next two days, cycle deadlines, blocked dependencies and unsuccessful jobs. **Reviews** displays current advice, the latest sync and project activity. The browser refreshes about every 15 seconds outside forms. Dates use Europe/Berlin by default. Change `RELAY_TZ` to another IANA zone before startup if needed.

With sync enabled, GitHub Issues own ticket titles, content, status and comments. Relay imports Issues marked with a `relay-id`, creates an Issue for each new ticket, and sends ticket edits and comments to GitHub before saving them locally. It checks Issues each minute and reviews commits, checks and deadlines each hour. Project plans, cycles, queue state and run results remain in Relay. Turning sync off stops GitHub polling and leaves the last imported tickets on the board. The worker still needs its own local checkout. No check runs, incomplete results and failures are distinguished from a verified GitHub check result. The check badge describes the referenced commit only.

For a private repository use a fine-grained GitHub token restricted to the intended repositories with read access to [Contents](https://docs.github.com/en/rest/commits/commits#list-commits) and [Actions](https://docs.github.com/en/rest/actions/workflow-runs), plus read/write access to [Issues](https://docs.github.com/en/rest/issues/issues) and issue comments. Supply it to the server process as `RELAY_GITHUB_TOKEN` using your secret manager. Keep it out of the web form, source tree and chat. The token can access every permitted repository from that server. Use the narrowest scope you need.

For the hosted server, run `powershell -NoProfile -ExecutionPolicy Bypass -File scripts/install-github-token.ps1` in a local PowerShell window. Paste the token into the hidden prompt. The installer sends it to the server over SSH, updates the protected `/opt/relay/relay.env`, and restarts Relay.

## Phone access

There are two complementary options.

- For natural-language requests, use [Codex Remote in the ChatGPT mobile app](https://developers.openai.com/blog/mastering-codex-remote-for-engineering). Pair your development computer, select the correct host and repository, and check that the Relay tools appear in a new chat. Availability depends on your account and host. The host must stay accessible.
- For the visual dashboard, keep the same database on the computer and use private HTTPS access. One approach is [Tailscale Serve](https://tailscale.com/docs/features/tailscale-serve). Install Tailscale on the computer and phone, sign in to a private network you control and restrict access to your devices. Use `tailscale serve 8765` in a separate terminal. Follow the HTTPS setup prompts. Copy the DNS hostname from the private URL. Stop the regular Relay server and run the following in PowerShell, replacing the example hostname.

```powershell
$env:RELAY_HOST = "your-computer.your-network.ts.net"
java -jar target/relay.jar server
```

Use the private HTTPS URL on **both** devices. This mode requires secure cookies and checks the public-facing hostname for browser writes. Keep the local service on loopback. Keep the private proxy running, avoid public port forwarding or Funnel, and use your own passphrase. The dashboard has no embedded AI chat. Agent chats and the browser operate on the same data through the local adapter.

## Hosted dashboard on Google Cloud (`relay.karte.ge`)

### Pull and Push from a project

The project header has **Pull / Push** controls. They create a request on the hosted board. The command runs on your computer only while its local helper is online. From the Relay checkout, start `StartGitHelper.cmd RL D:/Java/Relay relay-gcp` and leave that terminal open. Run one helper per project, giving its project key and the full local checkout path. The helper verifies the checkout's GitHub origin, requires a clean working tree, uses `git pull --ff-only` for Pull, and uses `git push --porcelain` for Push. It does not create commits. The last result appears in the project's Git controls on both phone and computer. Requests remain queued while the helper is offline. The helper requires your existing SSH access to the Relay host.

The always-on web UI runs on a Compute Engine VM (`e2-small`, Frankfurt) while Codex/Cursor on your PC talk to the **same** board through an SSH MCP bridge. Unattended **RunQueue** still expects a local board and local checkouts; use chat + MCP for the hosted board.

The hosted worker adapter can run one queued ticket locally with `java -jar target/relay.jar hosted-worker RL D:/Java/Relay relay-gcp`. Add `--watch` to keep polling. On Windows, open **StartHostedWorker.cmd** from the Relay folder to run this project in watch mode. It claims through the SSH bridge, renews its lease, runs the configured agent in an isolated folder, and reports the result. Keep the computer awake and the checkout clean. For Cursor projects, run `agent login` once (or set `CURSOR_API_KEY`) before starting the worker; the worker refuses to claim tickets while the CLI is logged out.

See [the hosted dashboard and local worker flow](docs/hosted-worker-flow.md) for the trust boundaries, queue lifecycle, and remaining hosted-worker work.

### DNS and firewall

1. Create an **A** record `relay.karte.ge` → the VM public IP (currently `34.179.150.76`). If using Cloudflare, set **DNS only** (grey cloud) so Caddy can issue Let’s Encrypt certificates.
2. Allow inbound **TCP 80** and **443** to the VM tags `http-server` / `https-server` (GCP default rules or an equivalent firewall). Keep **22** restricted. Do not expose port **8765**.

### One-time server setup

From this PC (`ssh relay-gcp` → `User@34.179.150.76`, key `~/.ssh/google_compute_engine`):

```bash
# After the jar exists at /opt/relay/relay.jar (first GitHub deploy or scp)
bash /opt/relay/deploy/setup-oracle.sh
sudo systemctl stop relay.service || true
# Interactive passphrase:
cd /opt/relay && RELAY_HOST=relay.karte.ge RELAY_DATA=/opt/relay/data /opt/jdk/bin/java -jar relay.jar server --reset-password
# Or first boot only: echo 'RELAY_BOOTSTRAP_PASSWORD=your-passphrase' | tee /opt/relay/relay.env && chmod 600 /opt/relay/relay.env
sudo systemctl start relay.service
# Remove RELAY_BOOTSTRAP_PASSWORD from relay.env after the first successful start.
```

Open [https://relay.karte.ge](https://relay.karte.ge) and sign in. The server sets `RELAY_HOST=relay.karte.ge` for Secure `__Host-relay` cookies. The VM must be running (`ssh relay-gcp` works) before deploy or setup.

### CI/CD

GitHub Actions in this repo:

- **CI** — Maven `verify` on pushes and pull requests to `master`/`main`.
- **Deploy** — on every push to `master`/`main` (and on manual **workflow_dispatch**), verifies, uploads a run-scoped `relay.jar`, installs units, and restarts the service. A single concurrency group prevents overlapping uploads from racing on the VM.

Repository secrets required for deploy: `DEPLOY_HOST`, `DEPLOY_USER`, `DEPLOY_SSH_KEY` (private key body). Do not store the web passphrase in GitHub.

### MCP against the hosted board

Run **ConnectRemote.cmd** (optional `--replace`, `--codex`, or `--cursor`). It registers MCP as:

`ssh -T relay-gcp "RELAY_DATA=/opt/relay/data /opt/jdk/bin/java -jar /opt/relay/relay.jar bridge"`

Use a fresh chat afterward. Keep RunQueue on a local `StartRelay.cmd` board only; do not point the worker at the hosted data directory over a network mount.

## Data, recovery and testing

- One local user. Store the folder on a private disk. The board and hashed login material are in `data/relay.sqlite`. The database and logs are not encrypted by Relay. The service uses seven-day browser sessions. To reset the passphrase and invalidate sessions, stop the service and run `java -jar target/relay.jar server --reset-password`.
- Stop the server, workers and MCP clients before copying the data folder for a backup. A backup can contain private code and session data. Keep it protected. Override the location with `RELAY_DATA` consistently for the server, bridge and worker if needed. Never publish the data folder.
- Build and run the JUnit suite with `mvn verify`, then run `java -jar target/relay.jar server` from the checkout. The JAR includes the UI, SQLite driver and dependencies. Tests use temporary databases, loopback HTTP, a local Git fixture and simulated GitHub and agent calls.
- Run `mvn "-Dtest=RelayTest#windowsLaunchers" test` for the launcher check. On Windows it invokes a stand-in Codex executable outside PATH with `CODEX_EXE` and writes a Cursor MCP registration with a temporary `USERPROFILE`. Set `CODEX_EXE` or `CURSOR_EXE` to absolute paths for the connector or worker.
- First release limitations include a single user, basic matching for work-type suggestions, one workspace-wide revision counter and local-only worker logs. A conflicting save asks you to reload. Keep a copy of unsaved text before refreshing.

## A portfolio milestone

Record a short demo where a blocked ticket becomes eligible, a batch starts, a deliberately failing test keeps a ticket in Review, and the next attempt succeeds. Track how often the reviewer misses a planted bug and how often it rejects a correct change. Publish the test fixtures, architecture decisions and measured results without private code or credentials. This demonstrates both engineering and product judgment.
