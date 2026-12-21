# Hosted dashboard and local worker

Local worker path for projects whose Worker location is Local. The hosted board starts work with **Run Agent** (see [cloud-agents.md](cloud-agents.md)). Cloud projects use the cloud worker instead.

Relay uses one hosted board and can keep unattended code execution on the trusted computer that owns the checkout.

```text
Phone or computer browser
        │ HTTPS + session cookie
        ▼
Hosted Relay web service
        │ SQLite board, encrypted key vault, GitHub Issue sync
        │ SSH MCP bridge (Codex/Cursor)
        ▼
Codex or Cursor chat

Local computer
        │ SSH bridge polling
        │ SSH credentials fetch (non-MCP jar mode)
        ▼
HostedWorker / GitLink ── clean, validated checkout ── GitHub repository
```

## Authentication and trust boundaries

- The web service is reachable at `https://relay.karte.ge`. It binds its Java server to loopback; Caddy handles the public HTTPS endpoint.
- The browser receives an HttpOnly, Secure, SameSite session cookie after the single owner signs in. Mutating browser requests require the expected host, origin and `X-Relay: 1` header.
- Codex and Cursor use the `relay-gcp` SSH alias to start the Java bridge on the VM. The bridge reads and writes the same SQLite board as the web service. SSH keys authenticate the computer; the bridge does not expose a public port.
- Workspace model keys live in the hosted vault (`RELAY_DATA/secrets.key` plus encrypted SQLite `secrets`). Chat MCP tools stay secret-free. `read_board` never returns key material.
- GitHub sync uses the repository-limited `RELAY_GITHUB_TOKEN` stored in `/opt/relay/relay.env` with mode 600. Ticket content and comments are written to GitHub Issues first and imported back into Relay. The GitHub token is not a dashboard field.
- The local Git helper never receives the GitHub token. It uses the existing SSH key to call the bridge and the checkout’s own Git credential configuration for `pull` and `push`.

## Ticket and queue flow

1. A ticket is created or edited in Relay. With sync enabled, Relay creates or updates the matching GitHub Issue and then saves the board snapshot.
2. A user or Auto-queue marks eligible Agent tickets `job: queued`. Queue state remains in Relay because GitHub Issues do not own execution leases.
3. `HostedWorker` (StartHostedWorker) claims queued tickets through the SSH bridge. It reads the current version, claims one queued ticket in a transaction, and records `job: running` plus a run ID. A version conflict causes it to reread rather than overwrite a phone edit.
4. Before each run the hosted worker fetches only the selected adapter’s keys with a non-MCP jar mode over the same SSH trust path:

```text
ssh -T relay-gcp "RELAY_DATA=/opt/relay/data /opt/jdk/bin/java -jar /opt/relay/relay.jar credentials Cursor"
```

The worker injects those values into the CLI child environment and never prints them to the console or ticket notes. Unknown agent names fail instead of falling back to Codex.
5. The worker creates an isolated run folder, uses the linked repository revision, runs the project's preferred agent (Codex or Cursor) and its review, then records the result. Optional project **Model** is passed as `--model`. A successful or failed run moves the ticket to Review; the owner decides whether to move it to Done.
6. Heartbeats renew the lease and may include sanitized `activity` plus a `live[]` action feed. `/live` on the dashboard shows those lines. Results release the lease.

The hosted bridge exposes `claim_ticket`, `heartbeat_ticket`, and `report_ticket_result`. A claim requires a run ID, worker identity, and 30–3600 second lease. The board records the owner and lease expiry atomically. Heartbeats require the same ticket and run ID. Results require the same owner, release the lease, preserve the result note, and move the ticket to Review. A mismatched run ID is rejected.

`CODEX_API_KEY` is the Codex exec key. `OPENAI_API_KEY` is not used. Cursor jobs never receive Anthropic or Gemini slots. Claude Code and Gemini CLI adapters are the next slice.

## Local Git Pull and Push

The project’s Pull and Push controls create a short-lived request on the hosted board. `StartGitHelper.cmd` polls through SSH, validates the checkout origin against the project repository, requires a clean working tree, claims the request, and runs `git pull --ff-only` or `git push --porcelain`. It reports `running`, `passed`, or `failed` back to the board. Requests wait safely if the computer is offline.

## Remaining work

- Keep owner review mandatory for agent output; do not make a green GitHub workflow a substitute for ticket acceptance.
- Extra CLI adapters, Connect scripts, and cloud image installs for Claude Code and Gemini CLI come in the next slice.
