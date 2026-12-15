# Hosted dashboard and local worker

Advanced / optional worker path. Prefer Cursor Cloud Agents for day-to-day implementation; the board UI no longer exposes Run Agent or batch queue (see [cloud-agents.md](cloud-agents.md)).

Relay uses one hosted board and can keep unattended code execution on the trusted computer that owns the checkout.

```text
Phone or computer browser
        │ HTTPS + session cookie
        ▼
Hosted Relay web service
        │ SQLite board and GitHub Issue sync
        │ SSH MCP bridge (Codex/Cursor)
        ▼
Codex or Cursor chat

Local computer
        │ SSH bridge polling
        ▼
GitLink helper ── clean, validated checkout ── GitHub repository
```

## Authentication and trust boundaries

- The web service is reachable at `https://relay.karte.ge`. It binds its Java server to loopback; Caddy handles the public HTTPS endpoint.
- The browser receives an HttpOnly, Secure, SameSite session cookie after the single owner signs in. Mutating browser requests require the expected host, origin and `X-Relay: 1` header.
- Codex and Cursor use the `relay-gcp` SSH alias to start the Java bridge on the VM. The bridge reads and writes the same SQLite board as the web service. SSH keys authenticate the computer; the bridge does not expose a public port.
- GitHub sync uses the repository-limited `RELAY_GITHUB_TOKEN` stored in `/opt/relay/relay.env` with mode 600. Ticket content and comments are written to GitHub Issues first and imported back into Relay.
- The local Git helper never receives the GitHub token. It uses the existing SSH key to call the bridge and the checkout’s own Git credential configuration for `pull` and `push`.

## Ticket and queue flow

1. A ticket is created or edited in Relay. With sync enabled, Relay creates or updates the matching GitHub Issue and then saves the board snapshot.
2. A user selects eligible Agent tickets and queues them. The hosted board records `job: queued`; queue state remains in Relay because GitHub Issues do not own execution leases.
3. A local worker is a separate process and must be configured against the same board before it can claim work. It reads the current version, claims one queued ticket in a transaction, and records `job: running` plus a run ID. A version conflict causes it to reread rather than overwrite a phone edit.
4. The worker creates an isolated run folder, uses the linked repository revision, runs the project's preferred agent (Codex or Cursor) and its review, then records the result. A successful or failed run moves the ticket to Review; the owner decides whether to move it to Done.
5. The current hosted deployment is safe for interactive Codex work and GitLink operations. The existing `RunQueue.cmd` worker still uses a local board, so hosted queue execution needs a hosted-worker adapter before it can claim these tickets.

The hosted bridge now exposes the first adapter protocol operations: `claim_ticket`, `heartbeat_ticket`, and `report_ticket_result`. A claim requires a run ID, worker identity, and 30–3600 second lease. The board records the owner and lease expiry atomically. Heartbeats require the same ticket and run ID. Results require the same owner, release the lease, preserve the result note, and move the ticket to Review. A mismatched run ID is rejected.

## Local Git Pull and Push

The project’s Pull and Push controls create a short-lived request on the hosted board. `StartGitHelper.cmd` polls through SSH, validates the checkout origin against the project repository, requires a clean working tree, claims the request, and runs `git pull --ff-only` or `git push --porcelain`. It reports `running`, `passed`, or `failed` back to the board. Requests wait safely if the computer is offline.

## Remaining deployment work

- Add a hosted-worker mode that claims queued tickets through the SSH bridge instead of opening the local SQLite file.
- Add an explicit worker heartbeat and stale-lease recovery before allowing unattended execution.
- Keep owner review mandatory for agent output; do not make a green GitHub workflow a substitute for ticket acceptance.
