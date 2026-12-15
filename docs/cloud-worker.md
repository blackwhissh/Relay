# Cloud worker

Advanced / optional. Day-to-day work uses Cursor Cloud Agents; the board UI does not start workers (see [cloud-agents.md](cloud-agents.md)).

To use the server worker: under project settings → **Optional unattended workers**, set **Worker location** to Cloud and **Worker CLI** to Codex or Cursor. Queue tickets via MCP or Auto-queue (not the website). The supervisor checks for new work every four seconds and claims one job at a time. Local Git Pull and Push still use the helper on the computer with the linked checkout.

Cursor Grok Build API keys (`CURSOR_API_KEY`) are supported for unattended cloud jobs.

Workers for every preferred agent read root `AGENTS.md` (when present) for project conventions; keep that file short so cloud runs stay cheap.

## Following a run

On the project board, open **Agent activity** to see queued and running tickets. The panel shows the ticket, stage, worker name, latest command or file-change event, and last update. **Open ticket** opens the same run in its ticket. The activity panel refreshes while it is visible. After a run, select **Recent results → View result** to read the review evidence. A failed or interrupted run moves to Review so the owner can inspect it.

The server clones the linked repository’s default branch for each run. The preferred agent edits the isolated checkout. A separate reviewer opens the implementation read-only and can test a temporary copy. A passing review triggers publication to a new branch and a draft PR. The owner decides whether to merge. Configure commit authorship with RELAY_COMMIT_NAME and RELAY_COMMIT_EMAIL on the worker service. The default identity is Relay <relay@localhost>.

## Server setup

The tested server runs Debian 13, systemd 257, Docker and Java 21. The service files use the existing Relay account named User. The supervisor needs Git, the Docker CLI, iptables, unprivileged user namespaces and noninteractive permission to start and stop its systemd job units. The dashboard and worker share the SQLite board and have separate JAR files.

1. Copy the files in deploy/cloud-worker and the built target/relay.jar into /opt/relay-cloud, owned by the Relay service account. Run bash /opt/relay-cloud/install.sh as that account. The installer builds the image (Codex CLI and Cursor Agent CLI), prepares its read-only filesystem, configures the isolated job network and starts the supervisor.
2. Sign in for each agent you will run (see below). Codex and Cursor credentials are independent; the supervisor only requires the credentials that match the project’s preferred agent.
3. For projects using Maven, populate /opt/relay-cloud/m2 with public dependencies from a trusted build of the project. Each job gets a private temporary copy and can run Maven offline. Jobs requiring additional tools or dependencies need them provisioned in the image or cache.
4. The GitHub credential configured in /opt/relay/relay.env needs Contents and Pull requests read/write to publish changes, plus Issues read/write for ticket sync. Select Cloud for the project after the runtime and login checks pass.

### Codex device auth

Run the server login below and approve the device sign-in with the Codex account that should run tickets. The login file is stored under `/opt/relay-cloud/auth/auth.json` (CODEX_HOME). Codex’s job sandbox denies that file to shell tools inside the stage.

~~~sh
docker run --rm -it --user "$(id -u):$(id -g)" \
  --mount type=bind,src=/opt/relay-cloud/auth,dst=/auth \
  relay-cloud:0.1 login --device-auth
~~~

### Cursor headless auth

Prefer an API key. The cloud host has no browser, so put `CURSOR_API_KEY` in `/opt/relay/relay.env` (loaded by `relay-cloud-worker.service`) and restart the worker. The supervisor passes the key into Cursor stages as an environment variable and does not mount Codex’s `auth.json` into those jobs.

~~~sh
# /opt/relay/relay.env (owner-only)
CURSOR_API_KEY=your_cursor_user_api_key
sudo systemctl restart relay-cloud-worker.service
~~~

Alternatively, store a Cursor CLI login file at `/opt/relay-cloud/auth/cursor/auth.json` (the Linux owner-only file from `agent login`, normally under `~/.config/cursor/auth.json`). Only that subdirectory is mounted into Cursor jobs (`XDG_CONFIG_HOME=/auth`). Example device-style login against the job image:

~~~sh
mkdir -p /opt/relay-cloud/auth/cursor
docker run --rm -it --user "$(id -u):$(id -g)" --entrypoint agent \
  --mount type=bind,src=/opt/relay-cloud/auth/cursor,dst=/auth/cursor \
  -e XDG_CONFIG_HOME=/auth -e HOME=/tmp/relay-home -e NO_OPEN_BROWSER=1 \
  relay-cloud:0.1 login
~~~

Open the printed URL on a trusted device, then confirm with `agent status` using the same mounts. Prefer `CURSOR_API_KEY` when possible so login material stays out of the job filesystem.

## Execution and recovery

Each implementation and review runs in a transient systemd service. It uses a read-only filesystem exported from the trusted image, a private PID namespace, a 1 GB memory limit, 150% CPU quota, a 256-task limit and a 256 MB temporary filesystem. Codex uses its own filesystem sandbox for shell commands and masks the server login file. Cursor stages use the Agent CLI print mode (`agent -p --force --trust`) with the same isolation, timeouts and network rules; secrets are either injected as `CURSOR_API_KEY` without mounting Codex auth, or limited to the Cursor login subdirectory. The job receives its own checkout and a read-only Git metadata mount. The network namespace uses the relay-jobs bridge, which blocks the host, metadata and private IPv4 destinations. GitHub credentials stay with the supervisor.

A stage can run for up to 30 minutes. The supervisor checks elapsed time, file count and disk usage every ten seconds. The run budget is 65 minutes, 512 MB overall, 32 MB per log and 30,000 files. Completed run directories are retained for seven days, up to ten runs, and cleaned between jobs. The result journal lets a restarted worker report a saved result. An expired unfinished run is interrupted and requires inspection before anyone queues it again.

~~~sh
systemctl status relay-cloud-worker.service
journalctl -u relay-cloud-worker.service --since '30 minutes ago'
systemctl list-units 'relay-cloud-*-implement.service' 'relay-cloud-*-review.service'
~~~

Private run files and logs live under /opt/relay-cloud/runs. When updating the worker artifact or runtime scripts, wait until the active job reports its result. Restarting the separate dashboard service does not interrupt an active job.

## Validation

Run mvn verify on the final source. For the server release probe, create a fresh /opt/relay-cloud/runs/cloud-<16 hex digits>/job/code checkout and initialize its Git metadata. Create probe-auth/auth.json beside job with a nonempty disposable marker. Run bash run-stage.sh <run-name> probe from /opt/relay-cloud. The probe checks the memory and network boundaries, masked marker, read-only Git metadata and full offline Maven build. Queue a real hosted ticket via MCP (Codex and Cursor worker CLIs) to verify pickup, actual command execution, live activity and the review outcome.
