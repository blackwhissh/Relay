# Agent contract (template)

Copy to the repository root as `AGENTS.md` and trim to the project. Works with Relay workers for any preferred agent (Cursor, Codex, or a future adapter).

## Goals (in order)

1. Correct — meet acceptance criteria; run real checks for code changes.
2. Consistent — follow this file and the ticket.
3. Fast / cheap — smallest diff; fewest tool calls.

## Before editing

1. Read the ticket fully (title, description, steps, criteria, depends).
2. Read only this `AGENTS.md` for conventions.
3. Open only files the ticket names or clearly implies.

## Ticket quality

Ready for Agent mode only if a fresh clone + this file are enough: one outcome, concrete paths, verifiable criteria, self-contained context, correct depends/blocker, Manual for human-only work.

## Implementation

- Stay in the checkout. No commit/push/deploy/secrets unless the owner asked interactively.
- Smallest change that satisfies criteria.
- Code changes: run focused tests. Docs-only: verify text and diff scope.
- Short owner-facing summary; no path dumps.

## Interactive Cloud Agents

Give this repository one long-lived Cursor Cloud Agent (environment scoped to this repo). Use the Relay board for tickets. Start work with **Run Agent**, or copy the agent brief and implement in that chat. The Relay site has no AI chat. Do not share one Cloud Agent across unrelated product repos.

## Project-specific notes

- Build / test command:
- Do not touch:
- Where durable docs live:
