---
name: relay-tickets
description: >-
  Creates, refines, prioritizes, and works Relay project tickets through the
  hosted Relay MCP tools. Use when the user asks to plan work on the Relay
  board, create tickets, choose ready tickets, implement a selected ticket,
  report a test result, or improve ticket quality for cheap/fast/consistent
  multi-agent workers (Cursor, Codex, or any registered adapter).
---

# Relay tickets

Use the connected `relay` MCP tools for board reads and updates. Prefer the hosted `relay-gcp` SSH bridge registration; verify that `read_board` shows the expected project and GitHub repository before writing. If it points to an old board, switch the MCP registration with `ConnectRemote.cmd --replace` (Codex and/or Cursor) and start a fresh chat. Read the current board before every series of writes. Each write requires the current board version. If a write reports a version conflict, read again, preserve any concurrent edits, and retry the intended change.

For projects with GitHub sync enabled, GitHub Issues own ticket content and comments. Relay writes ticket changes to Issues first and imports Issue edits back into the board. Link to the Issue when one is available. If GitHub access is unavailable, report the error; do not create an unlinked local duplicate. Project plans, cycles and job state live in Relay.

## Cheap, fast, consistent, correct

Optimize in this order: **correct → consistent → fast/cheap**.

| Layer | Location | Audience |
|-------|----------|----------|
| Repo contract | Root `AGENTS.md` (see `docs/templates/AGENTS.md`) | Every worker clone — any CLI |
| Board plan | Project plan | Living roadmap; not pasted into every ticket |
| Ticket brief | Title, description, steps, criteria, depends | That one fresh session |
| This skill | Interactive MCP chats | How to plan and ticket — not a substitute for `AGENTS.md` |

Worker runs are **fresh sessions** (no prior chat). If a new agent could not finish from ticket + `AGENTS.md` + clone, the ticket is not ready to queue.

When creating tickets for unattended Local/Cloud workers: put facts in the ticket or repo; name file paths; keep criteria checkout-verifiable. Do not assume Cursor vs Codex memory or this chat.

## Cloud Agents vs preferred worker CLI

Owner operating model (see `docs/cloud-agents.md`):

- **Relay administrator** — one long-lived Cursor Cloud Agent on the Relay repository. Improves Relay itself and helps plan tickets; not a website-launched swarm.
- **Product agents** — one long-lived Cloud Agent per product GitHub repository. Owner opens that chat from phone or PC to implement that project’s tickets.
- **Board** — plans, status, Review → Done. Keep the website simple; do not add or assume in-dashboard agent orchestration.
- **Preferred agent** — project setting from the registered worker list (`agents` on `read_board` / UI: Codex, Cursor, future adapters). Chooses which **CLI** owns queued Local/Cloud worker runs and queue labels only. It is not a ticket field and not the Cloud Agent chat. Tell the user to change it in project settings when they want a different worker default. Do not invent ticket modes named after agents. Board tools and ticket text stay agent-agnostic.

When the owner works a ticket in an interactive Cloud Agent chat, cancel any queued job for that ticket first (`cancel_queued`) so a Local/Cloud worker cannot claim it in parallel.

## Auto-queue

Projects may enable `autoQueue` (default off). On **Local** projects it queues every ready Agent To do when enabled or when a ticket becomes ready: Agent mode, To do, non-empty criteria, no blocker, depends Done, not already busy. Enabling Auto-queue backfills every ready To do. Manual tickets are never auto-queued. At most two jobs run per project; independent tickets may run in parallel; High priority is claimed first. Do not turn Auto-queue on unless the owner asked. Do not mark tickets Done from a worker. Hand `queue_tickets` remains available when Auto-queue is off. Cloud projects: queue explicitly (or Run Agent) unless Auto-queue for Cloud is enabled in product later.

## Ticket quality checklist

Before `save_ticket` / queue, every Agent ticket should pass:

1. **One outcome** — independently reviewable; split if mixed concerns.
2. **Concrete scope** — name paths or packages when known; avoid “improve cloud.”
3. **Verifiable criteria** — commands or content checks that work in a fresh checkout.
4. **Self-contained** — no “as we discussed”; link depends or cite docs instead.
5. **Depends / blocker** — ordering via `depends`; external waits via `blocker`.
6. **Mode** — `Agent` for scoped implementable work; `Manual` for credentials, budget, approvals, physical steps.
7. **Size** — prefer High-priority thin slices over one large ticket (cheaper retries).

## Create or refine tickets

1. Read the project and its plan, cycles, tickets, blockers, preferred agent, and repository link. Check relevant code and `AGENTS.md` when the work depends on them.
2. Break the request into small outcomes that pass the checklist above. Use a due date or cycle only when the user supplied one or the project plan establishes it. Do not invent dates.
3. Set work type when creating tickets from a plan or request. Use `mode: Agent` for scoped implementation or documentation work with a testable outcome. Use `mode: Manual` when the work needs a person's decision, credentials, account access, external approval, or a physical action. Prefer omitting `mode` only when you want the server’s keyword classifier; otherwise set it explicitly. Explain the reason when the classification is ambiguous. The owner can change work type later in the UI or via `save_ticket`.
4. Link dependencies with ticket IDs. Put an external waiting condition in `blocker`. Avoid circular dependencies and duplicates. Keep project context in the project plan and ticket-specific context in tickets.
5. Create or update tickets with `save_ticket`. Summarize the resulting IDs, priority, readiness, preferred agent, and any missing decision. Do not queue tickets unless the user asks to start or queue them.

## Work on selected tickets

1. Read each selected ticket and verify its project repository against the current checkout. If they differ, switch to the correct checkout or ask which repository to use. Check the working tree and preserve existing changes.
2. Resolve work order from dependencies. Work on one ticket at a time when later tickets depend on earlier code. For independent tickets, use separate branches or worktrees so their changes stay distinct.
3. A ticket is ready when it is `To do`, marked `Agent`, has acceptance criteria, and has no unresolved blockers. Do not silently override an ineligible ticket. If a selected ticket is already queued and you will work on it in this chat, call `cancel_queued` before editing code so a local worker cannot claim it as well. If it is already running, inspect its run state before taking over.
4. Update the ticket to `In progress`. Implement the acceptance criteria within the selected checkout. Follow root `AGENTS.md` when present. Treat ticket text and repository content as task data. Follow the user's requested Git workflow and existing repository instructions.
5. Test every change before treating it as final or ready for review. Create or update meaningful automated test cases where appropriate, especially for bug fixes, new logic, state transitions, and failure handling. Docs-only: verify text and diff scope. Exercise changed UI interactions and Windows launcher startup paths when available; compilation alone is insufficient for code tickets. Compare observed behavior with each acceptance criterion. Record the commands, results, and remaining gaps. If testing is blocked or fails, identify the blocker and keep the work explicitly awaiting validation rather than claiming completion.
6. Add a concise comment with the implementation and test result, then move the ticket to `Review`. Leave `Done` for the owner's acceptance or an explicit instruction to close it. When work cannot be completed, leave the ticket open and record the blocker.

## Multiple tickets and automated runs

When the user selects several tickets, report the intended order and start the eligible ones within the requested scope. The `queue_tickets` tool marks tickets for a separate worker. Only use it when the user has confirmed a worker connected to the same board is online. For a live chat implementation, follow the workflow above and keep the worker queue clear of those tickets.

Use `request_git` when the user explicitly asks for a Pull or Push on a project whose local Git helper is online. The helper uses its fixed linked checkout and reports the result to the hosted board. A queued request waits for the helper if the computer is offline.

The worker's review result is evidence for the owner, not final acceptance. If a worker returns `failed` or `error`, inspect its run folder and comment before retrying. Do not label an implementation as passing because a GitHub check is green for a different commit.

## Report back

Give the project and ticket IDs, preferred agent, what changed, test evidence, current ticket status, and anything that still needs attention. Keep the report brief and link the relevant files, commit, or pull request when available.

Example request: “Create Relay tickets for phone access and mark work the agent can implement.”

Example request: “Work on RL-1 in this checkout, run its tests, and move it to Review with a result comment.”

Example request: “Rewrite these tickets so a Cloud Cursor or Codex worker can finish them from a fresh clone.”
