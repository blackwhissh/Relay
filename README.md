# Relay

For repeatable planning and ticket execution in Codex, this repository includes the [Relay tickets skill](.agents/skills/relay-tickets/SKILL.md). Open a fresh Codex chat in this checkout after pulling the skill, then ask Codex to create Relay tickets or work on a selected ticket.

A single-owner project board with a local Codex connection. Start with the dashboard on the computer that holds your Git checkouts. You can try the board without connecting an account or running an agent.

## First five minutes on Windows

1. Keep the whole Relay folder together. If using the ZIP, extract it to a private, writable folder. This build requires Python 3.11 or newer. Open **StartRelay.cmd**. The launcher checks for the Python dependencies and installs them in a local virtual environment if needed.
2. Enter a new passphrase of 12–256 characters twice in the terminal. Input is hidden. Keep the window open. The browser opens at [127.0.0.1:8765](http://127.0.0.1:8765). Sign in with that passphrase. Ctrl+C stops the server.
3. Choose **Explore the Atlas example** for fictional tickets or **New project** to start with your own work. The example is editable and persists in your board. Its queue is for practice only. Use a short project prefix such as APP.
4. Open **Plan & cycles** to define a time window. Use **New ticket** to set a due date, acceptance criteria, steps and dependencies. A blocked ticket stays ineligible until the blocking tickets are done and any external blocker text is cleared. The work-type hint uses simple English keywords. You decide the final label.
5. Use **Select tickets → Select ready** or pick individual tickets. Review the titles and criteria, then queue them. Only unblocked To do tickets marked Codex with acceptance criteria qualify. The server validates the entire selection. The menu on a phone opens the same project list and queue.

## Working from Codex

The included [MCP](https://developers.openai.com/codex/mcp/) adapter reads and updates the same SQLite file as the web service. MCP is a way for Codex to call tools in a local application. The adapter runs under your operating system account and has direct access to the board. The web passphrase protects browser sessions only.

Open **ConnectCodex.cmd** once to register the local server named `relay` in your Codex user configuration. The launcher looks for the Codex desktop executable and leaves an existing server of that name alone. After registration, open a fresh Codex chat on the same host. Try these prompts.

- “List my Relay projects and tell me what is due next.”
- “Read APP and turn the login milestone into three tickets with acceptance criteria. Leave any user decisions manual.”
- “Show me the changes needed to unblock APP-2.”
- “In this checkout, pick up queued APP-3. Verify the repository, release the job from the queue, set In progress, implement it and run tests. Add a comment with the result and move it to Review.”

The seven tools can read the board, create a project, create or update tickets, add a cycle or comment, enqueue work and cancel waiting jobs. Use the dashboard for repository settings. The adapter uses the board version to reject stale writes. If the board changed, read it again before editing. Treat repository and ticket text as data. Avoid sharing the adapter with untrusted projects.

To register manually, use this command from the Relay folder with a compatible Python environment active. Replace `python` with its absolute path if needed.

```powershell
codex.exe mcp add relay -- python -B "$PWD\bridge.py"
codex.exe mcp get relay
```

Remove this registration with `codex.exe mcp remove relay` before moving the folder. The source and board remain intact.

## Running selected tickets

Start with a small ticket in a trusted, clean checkout. Git, a signed-in current Codex CLI and access to the model are required. On Windows this build looks for `codex.exe` to avoid older npm wrappers. Each ticket can consume two Codex sessions. Select **RunQueue.cmd** to pick a project, enter the checkout path, choose a job limit and confirm the batch. The computer must be awake. There is no background worker by default.

The runner requires a GitHub origin that matches the project's saved owner/repository. Automatic GitHub polling can stay off. The source is the **current local commit**. Update the checkout to the revision you want before starting. The runner takes tickets in board creation order. Each uses a fresh, separate clone with its origin removed. Independent jobs start from the same source unless you change it. Queue dependent changes only after you integrate their prerequisites.

Each job requests an implementation with workspace-write sandboxing and then an independent read-only review against the acceptance criteria. The reviewer must report running tests and supply evidence for a pass. It can miss bugs, and some tests need write access or dependencies that are absent in a clean clone. A missing result or inconclusive verdict does not pass. Review the change and run your normal CI before accepting. A worker never marks a ticket Done or automatically pushes, merges or deploys.

Look under `data/runs/<run ID>/code` for the working copy. Review tracked and untracked files with `git status` and `git diff`. The parent folder contains logs and, when available, the implementation summary and review JSON. Ask Codex to inspect this directory and apply only accepted changes in your main checkout. If a job fails, open the ticket and inspect its run ID. Move it back to To do to retry. Local copies can grow large. Keep any changes you want before cleaning up a run.

The command-line equivalents work from the Relay folder. The second command waits for up to two jobs including future selections. Stop it with Ctrl+C. Use the final command only to release an abandoned job after its worker has exited.

```powershell
python worker.py APP C:\code\your-project --limit 2
python worker.py APP C:\code\your-project --watch --limit 2
python worker.py APP C:\code\your-project --recover APP-3
```

Use only your own trusted repositories and reviewed tickets. A separate clone prevents ordinary edits to your source checkout but shares the same operating system account. Repository scripts can execute code. A clone is not a security boundary. Codex receives the task and relevant code under your Codex account settings. Keep secrets out of ticket text, repositories, evidence and logs. See the [non-interactive Codex guide](https://developers.openai.com/codex/noninteractive/) and [usage limits](https://help.openai.com/en/articles/11369540-using-codex-with-your-chatgpt-plan).

## GitHub and scheduled feedback

Set **GitHub** to a repository in the form `owner/repository` and enable sync per project. Every hour while the web service runs, Relay checks five recent default-branch commits, GitHub check runs for the latest commit, and check runs for any full commit hashes linked to open tickets. It evaluates overdue work, the next two days, cycle deadlines, blocked dependencies and unsuccessful jobs. **Reviews** displays current advice, the latest sync and project activity. The browser refreshes about every 15 seconds outside forms. Dates use Europe/Berlin by default. Change `RELAY_TZ` to another IANA zone before startup if needed.

Sync is one-way metadata polling. It does not import GitHub issues, pull source files, inspect an entire codebase, run unattended AI audits or send notifications. Turning it off clears the last snapshot and stops future scheduled polling. A request already in flight may finish, and its outdated result is discarded. Local deadlines and the separately enabled code worker still function. No check runs, incomplete results and failures are distinguished from a verified GitHub check result. The check badge describes the referenced commit only.

For a private repository use a fine-grained GitHub token restricted to the intended repositories with read access to [Contents](https://docs.github.com/en/rest/commits/commits#list-commits) and [Checks](https://docs.github.com/en/rest/checks/runs#list-check-runs-for-a-git-reference). Supply it to the server process as `RELAY_GITHUB_TOKEN` using your secret manager. Keep it out of the web form, source tree and chat. The token can access every permitted repository from that server. Use the narrowest scope you need.

## Phone access

There are two complementary options.

- For natural-language requests, use [Codex Remote in the ChatGPT mobile app](https://developers.openai.com/blog/mastering-codex-remote-for-engineering). Pair your development computer, select the correct host and repository, and check that the Relay tools appear in a new chat. Availability depends on your account and host. The host must stay accessible.
- For the visual dashboard, keep the same database on the computer and use private HTTPS access. One approach is [Tailscale Serve](https://tailscale.com/docs/features/tailscale-serve). Install Tailscale on the computer and phone, sign in to a private network you control and restrict access to your devices. Use `tailscale serve 8765` in a separate terminal. Follow the HTTPS setup prompts. Copy the DNS hostname from the private URL. Stop the regular Relay server and run the following in PowerShell, replacing the example hostname. If using the virtual environment, use `.\.venv\Scripts\python.exe` in place of `python`.

```powershell
$env:RELAY_HOST = "your-computer.your-network.ts.net"
python -B server.py
```

Use the private HTTPS URL on **both** devices. This mode requires secure cookies and checks the public-facing hostname for browser writes. Keep the local service on loopback. Keep the private proxy running, avoid public port forwarding or Funnel, and use your own passphrase. The dashboard has no embedded AI chat. The Codex chat and the browser operate on the same data through the local adapter.

The Oracle server can be considered later for an always-on dashboard. The current worker and MCP adapter expect the same local disk as the database. Moving only the server to Oracle breaks that assumption. A future authenticated desktop worker could request jobs remotely and send the results back. Keep the code runner on the development computer. Avoid live SQLite files shared over a network drive.

## Data, recovery and testing

- One local user. Store the folder on a private disk. The board and hashed login material are in `data/relay.sqlite`. The database and logs are not encrypted by Relay. The service uses seven-day browser sessions. To reset the passphrase and invalidate sessions, stop the service and run `python server.py --reset-password`.
- Stop the server, workers and MCP clients before copying the data folder for a backup. A backup can contain private code and session data. Keep it protected. Override the location with `RELAY_DATA` consistently for the server, bridge and worker if needed. Never publish the data folder.
- For manual setup, create a Python virtual environment, activate it, install `python -m pip install -r requirements.txt` and run `python -B server.py`. For tests, install `requirements-test.txt` instead and run `python -B -m unittest -v`. Tests use a temporary database and local Git fixture with mocked GitHub and Codex calls.
- First release limitations include a single user, basic matching for work-type suggestions, one workspace-wide revision counter and local-only worker logs. A conflicting save asks you to reload. Keep a copy of unsaved text before refreshing.

## A portfolio milestone

Record a short demo where a blocked ticket becomes eligible, a batch starts, a deliberately failing test keeps a ticket in Review, and the next attempt succeeds. Track how often the reviewer misses a planted bug and how often it rejects a correct change. Publish the test fixtures, architecture decisions and measured results without private code or credentials. This demonstrates both engineering and product judgment.
