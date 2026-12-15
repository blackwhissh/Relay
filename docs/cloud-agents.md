# Cloud agents and the Relay board

This is the owner operating model for Cursor Cloud Agents with the hosted Relay board. It keeps the website simple: the board plans and tracks work; agents live in Cursor chats, not as a swarm launched from the dashboard.

## Roles

| Role | Where | Owns |
|------|--------|------|
| **Relay administrator** | One long-lived Cursor Cloud Agent on `blackwhissh/Relay` | Relay product code, board/worker docs, conventions, ticket quality for RL |
| **Product agent** | One long-lived Cursor Cloud Agent per product GitHub repository | Implementation for that product’s tickets |
| **Board** | `https://relay.karte.ge` (phone or PC) | Projects, tickets, status, Review → Done, optional queue |
| **Preferred agent** | Project setting (Codex / Cursor / future adapter) | Which **CLI** runs queued Local/Cloud worker jobs — not which Cloud Agent chat to open |

Do not treat “Preferred agent” as the Cloud Agent chat. Queue workers and interactive Cloud Agents are different machines. Never claim the same ticket on both at once.

## Pattern

1. **One home Cloud Agent per product repository.** Fresh chat per ticket only when context is polluted or two tickets must run in parallel on separate branches.
2. **Relay stays one home agent** for the Relay codebase itself (the administrator).
3. **New product** → new GitHub repo → new Cursor Cloud environment → one named long-lived agent → matching Relay project with `owner/repo` sync.
4. **Website stays a board**, not an agent control plane. Optional Local/Cloud workers remain for unattended queue runs; they are not required for the day-to-day Cloud Agent path.

## Day-to-day (phone or PC)

1. Triage and write criteria on the Relay board.
2. Open the product’s Cloud Agent (or the Relay administrator for RL work).
3. Send a ticket-scoped prompt, for example: `Work RL-29 from the Issue; implement criteria, test, open a PR, stop at Review.`
4. Review the PR; mark the ticket **Done** on the board yourself (or explicitly ask the interactive agent to update status when board MCP is available).

Hand-off without board MCP: paste the ticket id, Issue URL, or criteria into the agent chat.

## Unattended workers (optional)

- **Local / HostedWorker** — computer awake; claims queued Agent tickets for the project’s preferred CLI.
- **CloudWorker** — server claims when the project’s **Run tickets on** is Cloud.

Use these when you want queue pickup without messaging a Cloud Agent. Keep Auto-queue off unless you intend workers to spend allowance. Do not also start the same ticket in a Cloud Agent chat.

## Checklist for a new product

- [ ] GitHub repository created; root `AGENTS.md` copied from [docs/templates/AGENTS.md](templates/AGENTS.md) and trimmed.
- [ ] Cursor Cloud environment scoped to that repo only.
- [ ] One long-lived Cloud Agent named for the product.
- [ ] Relay project: ticket prefix, linked `owner/repo`, sync on if Issues should own ticket text.
- [ ] Preferred agent set only if you will use queued workers; otherwise leave the default and work via the product Cloud Agent.
- [ ] First tickets written so a fresh agent can finish from ticket + `AGENTS.md` + clone (see the Relay tickets skill checklist).
