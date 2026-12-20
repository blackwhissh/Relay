# Agent contract (all CLIs)

This file is the durable brief for **every** worker and chat agent (Cursor, Codex, or any future `Agents.Adapter`). Keep it short. Prefer editing tickets and this file over long chats.

## Goals (in order)

1. **Correct** — meet acceptance criteria; run real checks for code changes.
2. **Consistent** — follow this file and the ticket; do not invent process.
3. **Fast / cheap** — smallest diff; fewest tool calls; no skill/MCP/board tourism on worker runs.

## Before editing

1. Read the ticket JSON (or board ticket) fully: title, description, steps, criteria, depends.
2. Read **only** this `AGENTS.md` for conventions (workers: do not open `.agents/skills/**` or MCP catalogs unless the ticket explicitly requires board updates in an interactive chat).
3. Open only the files the ticket names or clearly implies.

## Ticket quality (authors and planners)

A ticket is ready for Agent mode only if a fresh clone + this file are enough:

- **One outcome** — independently reviewable.
- **Concrete paths** — name files/packages when known.
- **Verifiable criteria** — how to prove done in the checkout (commands or content checks).
- **Self-contained** — no reliance on prior chat memory; put needed facts in the ticket or repo.
- **Depends / blocker** — use ticket depends for ordering; use blocker for external waits.
- **Manual vs Agent** — credentials, budget, and human approval stay Manual.

## Implementation rules

- Stay inside the assigned checkout. No commit, push, deploy, or secret access unless the owner explicitly asked in an interactive session.
- Prefer the smallest change that satisfies criteria.
- **Code / tests changed:** run the focused automated tests (or the project’s usual verify for that area).
- **Docs-only:** verify text and diff scope; do not run the full suite.
- Leave a short owner-facing summary (what changed, how verified, gaps). No path dumps.

## Review rules (worker review stage)

- Judge only what is verifiable in the checkout.
- Draft PR, board status, and local-worker online/offline are supervisor concerns — do not fail or mark inconclusive for those.
- Set `tests_run` true when automated tests **or** docs/content checks succeeded.

## Interactive Cloud Agents (owner)

For Cursor Cloud Agents with the hosted board, follow [docs/cloud-agents.md](docs/cloud-agents.md): this repo’s home agent is the **Relay administrator**; each other product repo gets its own long-lived agent. The board has **no AI chat** and **no Run Agent** control. Optional unattended workers are advanced-only — do not claim the same ticket in a chat and on a worker.

## Adding another agent CLI

Register an `Agents.Adapter` in Relay. Workers already inject the same prompts and will pick up this `AGENTS.md`. No per-agent copy of these rules is required.
