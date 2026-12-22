# Cloud agents and the Relay board

Owner operating model for the hosted Relay board. The website is a **board**: plan tickets, start **Run Agent**, and accept Review → Done. Do **not** add an AI chat panel to the site.

## Roles

| Role | Where | Owns |
|------|--------|------|
| **Relay administrator** | One long-lived Cursor Cloud Agent on `blackwhissh/Relay` | Relay product code, board/worker docs, conventions, ticket quality for RL |
| **Product agent** | One long-lived Cursor Cloud Agent per product GitHub repository | Implementation for that product’s tickets when the owner works in a chat |
| **Board** | `https://relay.karte.ge` (phone or PC) | Projects, tickets, **Run Agent**, status, Review → Done |
| **Worker CLI / location** | Project settings | Which CLI and Local/Cloud worker **Run Agent** uses |

## Product rules

1. **No AI chat in the Relay website.** Chats stay in Cursor (or Codex). The board must not embed an LLM.
2. **Run Agent starts work from the board.** An eligible Agent ticket can be queued from the website. The project worker claims it. Copy brief remains available when the owner will implement in a chat instead.
3. **One home Cloud Agent per product repository** when working in chat. Fresh chat per ticket only when context is polluted or two tickets must run in parallel.
4. **Relay stays one home agent** for the Relay codebase (administrator).
5. **New product** → new GitHub repo → new Cursor Cloud environment → one named long-lived agent → matching Relay project with `owner/repo` sync.
6. **Do not claim the same ticket in a chat and on a worker.** Cancel a queued job before starting that ticket in a chat.

## Day-to-day (phone or PC)

1. Sign in at `relay.karte.ge`.
2. Open a project with `owner/repo` and the intended Worker CLI and location.
3. Write Agent tickets with criteria, depends, and blockers.
4. Click **Run Agent**, or **Copy brief for Cloud Agent** if you will implement in a chat.
5. Watch Agent queue / live activity. A worker or chat leaves the ticket in Review.
6. Review the result or PR; mark the ticket **Done** on the board yourself.

## Unattended workers

`RunQueue.cmd`, `StartHostedWorker.cmd`, and CloudWorker claim tickets queued by **Run Agent**, MCP, or Auto-queue.

- Leave **Auto-queue** off unless you want every ready Agent ticket queued automatically on a Local or Cloud project.
- Cloud **Run Agent** needs the hosted cloud worker online and Cursor or Codex credentials on the server or in the dashboard vault.

See [hosted-worker-flow.md](hosted-worker-flow.md) and [cloud-worker.md](cloud-worker.md).

## Checklist for a new product

- [ ] GitHub repository created; root `AGENTS.md` copied from [docs/templates/AGENTS.md](templates/AGENTS.md) and trimmed.
- [ ] Cursor Cloud environment scoped to that repo only.
- [ ] One long-lived Cloud Agent named for the product.
- [ ] Relay project: ticket prefix, linked `owner/repo`, Worker CLI and location, sync on if Issues should own ticket text.
- [ ] First tickets written so a fresh agent can finish from ticket + `AGENTS.md` + clone.
