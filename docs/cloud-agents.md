# Cloud agents and the Relay board

Owner operating model for Cursor Cloud Agents with the hosted Relay board. The website is a **board only**: plan and track work here; implement in Cursor chats. Do **not** add an AI chat panel to the site.

## Roles

| Role | Where | Owns |
|------|--------|------|
| **Relay administrator** | One long-lived Cursor Cloud Agent on `blackwhissh/Relay` | Relay product code, board/worker docs, conventions, ticket quality for RL |
| **Product agent** | One long-lived Cursor Cloud Agent per product GitHub repository | Implementation for that product’s tickets |
| **Board** | `https://relay.karte.ge` (phone or PC) | Projects, tickets, status, Review → Done |
| **Worker CLI (optional)** | Project setting under *Optional unattended workers* | Which CLI a HostedWorker / CloudWorker / RunQueue process uses — not which Cloud Agent chat to open |

## Product rules

1. **No AI chat in the Relay website.** Chats stay in Cursor (or Codex). The board may deep-link or offer **Copy brief for Cloud Agent**; it must not embed an LLM.
2. **No Run Agent / queue-from-UI.** The board does not start workers. Cancel leftover worker jobs only if something else queued them.
3. **One home Cloud Agent per product repository.** Fresh chat per ticket only when context is polluted or two tickets must run in parallel.
4. **Relay stays one home agent** for the Relay codebase (administrator).
5. **New product** → new GitHub repo → new Cursor Cloud environment → one named long-lived agent → matching Relay project with `owner/repo` sync.

## Day-to-day (phone or PC)

1. Triage and write criteria on the Relay board.
2. Open the ticket → **Copy brief for Cloud Agent** (or paste the Issue URL / id).
3. Open the product’s Cloud Agent (or the Relay administrator for RL work) and send the brief.
4. Review the PR; mark the ticket **Done** on the board yourself.

## Unattended workers (advanced, optional)

Backend queue APIs and launchers (`RunQueue.cmd`, `StartHostedWorker.cmd`, CloudWorker) still exist for power users. They are not the primary path.

- Leave **Auto-queue** off unless you intentionally run a worker.
- Never claim the same ticket in a Cloud Agent chat and on a worker.

See [hosted-worker-flow.md](hosted-worker-flow.md) and [cloud-worker.md](cloud-worker.md) only when you need that path.

## Checklist for a new product

- [ ] GitHub repository created; root `AGENTS.md` copied from [docs/templates/AGENTS.md](templates/AGENTS.md) and trimmed.
- [ ] Cursor Cloud environment scoped to that repo only.
- [ ] One long-lived Cloud Agent named for the product.
- [ ] Relay project: ticket prefix, linked `owner/repo`, sync on if Issues should own ticket text.
- [ ] First tickets written so a fresh agent can finish from ticket + `AGENTS.md` + clone.
