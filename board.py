"""Relay's single-owner domain model. One small, versioned SQLite document per workspace."""

import contextlib
import json
import os
import sqlite3
from datetime import date, datetime, timedelta, timezone
from pathlib import Path
from typing import Literal
from zoneinfo import ZoneInfo
from pydantic import BaseModel, ConfigDict, Field, model_validator

ROOT = Path(__file__).resolve().parent
DATA = Path(os.getenv("RELAY_DATA", ROOT / "data")).resolve()
ZONE = ZoneInfo(os.getenv("RELAY_TZ", "Europe/Berlin"))
STATUS = ["To do", "In progress", "Review", "Done"]


def now():
    return datetime.now(timezone.utc).isoformat(timespec="seconds")


def today():
    return datetime.now(ZONE).date()


class Conflict(ValueError):
    pass


@contextlib.contextmanager
def connection():
    DATA.mkdir(mode=0o700, parents=True, exist_ok=True)
    db = sqlite3.connect(DATA / "relay.sqlite", timeout=10)
    try:
        db.execute(
            "CREATE TABLE IF NOT EXISTS kv (k TEXT PRIMARY KEY, v TEXT NOT NULL)"
        )
        with db:
            yield db
    finally:
        db.close()


def get(db, key, default=None):
    row = db.execute("SELECT v FROM kv WHERE k=?", (key,)).fetchone()
    return json.loads(row[0]) if row else default


def put(db, key, value):
    db.execute("INSERT OR REPLACE INTO kv VALUES (?,?)", (key, json.dumps(value)))


class Model(BaseModel):
    model_config = ConfigDict(extra="forbid", str_strip_whitespace=True)


class Project(Model):
    key: str = Field(pattern=r"^[A-Z][A-Z0-9]{1,7}$")
    name: str = Field(min_length=1, max_length=65)
    description: str = Field(default="", max_length=2000)
    repo: str = Field(
        default="", pattern=r"^$|^[a-zA-Z0-9][a-zA-Z0-9-]{0,38}/[a-zA-Z0-9_.-]{1,100}$"
    )
    sync: bool = False
    plan: str = Field(default="", max_length=6000)

    @model_validator(mode="after")
    def valid_repo(self):
        if self.repo.endswith(("/.", "/..")) or (self.sync and not self.repo):
            raise ValueError(
                "Provide a GitHub repository as owner/name to enable sync."
            )
        return self


class Cycle(Model):
    name: str = Field(min_length=1, max_length=60)
    start: date
    end: date

    @model_validator(mode="after")
    def dates(self):
        if self.start > self.end:
            raise ValueError("The cycle must end on or after its first day.")
        return self


class Step(Model):
    text: str = Field(min_length=1, max_length=300)
    done: bool = False


class Ticket(Model):
    title: str = Field(min_length=1, max_length=150)
    description: str = Field(default="", max_length=4000)
    criteria: str = Field(default="", max_length=3000)
    status: Literal["To do", "In progress", "Review", "Done"] = "To do"
    priority: Literal["High", "Medium", "Low"] = "Medium"
    mode: Literal["Codex", "Manual"] = "Manual"
    blocker: str = Field(default="", max_length=350)
    depends: list[str] = Field(default_factory=list, max_length=60)
    steps: list[Step] = Field(default_factory=list, max_length=60)
    due: date | None = None
    cycle: str = ""
    sha: str = Field(default="", pattern=r"^$|^[a-f0-9]{40}$")


def lookup(rows, attr, value):
    for row in rows:
        if row[attr] == value:
            return row
    raise ValueError(f"Unknown {attr} {value}")


def blockers(p, t):
    unresolved = [
        k for k in t["depends"] if lookup(p["tickets"], "id", k)["status"] != "Done"
    ]
    return ([t["blocker"]] if t["blocker"] else []) + unresolved


def eligibility(p, t):
    if t["status"] != "To do" or t.get("job") in ("queued", "running"):
        return "Already assigned or started"
    if blockers(p, t):
        return "Blocked by " + ", ".join(blockers(p, t))
    if t["mode"] != "Codex":
        return "Marked for manual work"
    if not t["criteria"]:
        return "Add acceptance criteria first"
    return ""


def verify_dependencies(t, tickets):
    by_id = {row["id"]: row for row in tickets}
    todo = list(t["depends"])
    seen = set()
    while todo:
        key = todo.pop()
        if key == t["id"]:
            raise ValueError("Circular dependency. Pick a different blocker.")
        if key not in by_id:
            raise ValueError(f"Unknown ticket {key}")
        if key not in seen:
            seen.add(key)
            todo.extend(by_id[key]["depends"])


def empty():
    return {"version": 0, "projects": []}


def new_project(values, sample=False):
    return {
        **Project.model_validate(values).model_dump(),
        "cycles": [],
        "tickets": [],
        "events": [],
        "report": {},
        "sample": sample,
        "epoch": 0,
    }


def event(p, message):
    p["events"] = [{"at": now(), "message": message}] + p["events"][:149]


def sample_project():
    # A fictional, fully editable board. No connected repo or synthetic execution results.
    def d(n):
        return (today() + timedelta(days=n)).isoformat()

    p = new_project(
        dict(
            key="AT",
            name="Atlas",
            description="A personal travel journal for saving places, routes and field notes.",
            plan="1. Capture places and notes offline.\n2. Test the map on a phone.\n3. Share a read-only itinerary.",
        ),
        True,
    )
    p["cycles"] = [
        dict(name="Cycle 03", start=d(-6), end=d(7)),
        dict(name="Cycle 04", start=d(8), end=d(21)),
    ]
    examples = [
        (
            "Save map pins for offline use",
            0,
            "High",
            "Codex",
            1,
            ["Store coordinates", "Add offline fallback", "Test without a connection"],
            "",
        ),
        ("Cache the last viewed route", 0, "Medium", "Codex", 3, [], ""),
        (
            "Export a trip as a PDF",
            0,
            "Low",
            "Codex",
            6,
            ["Create print layout", "Check page breaks"],
            "",
        ),
        (
            "Build the trip timeline",
            1,
            "High",
            "Codex",
            0,
            [
                "Group by date",
                "Display local time",
                "Handle empty days",
                "Test long trips",
            ],
            "",
        ),
        (
            "Design the place detail sheet",
            1,
            "Medium",
            "Manual",
            2,
            [],
            "Waiting for field photos",
        ),
        (
            "Fix duplicate journal entries",
            2,
            "High",
            "Codex",
            1,
            ["Deduplicate by ID", "Add regression test"],
            "",
        ),
        ("Set up the journal database", 3, "Medium", "Codex", -3, [], ""),
        ("Define the color palette", 3, "Low", "Manual", -2, [], ""),
    ]
    criteria = [
        "Saved markers remain visible after restarting in airplane mode.",
        "The last viewed route loads offline with a visible timestamp.",
        "A three-day trip exports without clipped text.",
        "Entries are ordered by local date, including days across time zones.",
        "The sheet fits a 360 px phone and a desktop screen.",
        "Retrying a save produces exactly one entry.",
        "An empty journal opens after migration.",
        "Text meets the chosen contrast target.",
    ]
    for i, (title, state, priority, mode, days, steps, wait) in enumerate(examples):
        t = Ticket(
            title=title,
            status=STATUS[state],
            priority=priority,
            mode=mode,
            due=d(days),
            blocker=wait,
            criteria=criteria[i],
            cycle="Cycle 03",
            depends=["AT-2"] if i == 0 else [],
            steps=[
                {"text": s, "done": state == 2 or (state == 1 and j < 2)}
                for j, s in enumerate(steps)
            ],
        )
        comments = (
            [{"text": "Test on a long weekend trip as well.", "at": now()}]
            if i in (2, 3)
            else []
        )
        p["tickets"].append(
            {
                **t.model_dump(mode="json"),
                "id": f"AT-{i + 1}",
                "comments": comments,
                "job": "",
            }
        )
    event(p, "Example project created")
    return p


def read():
    with connection() as db:
        return get(db, "board", empty())


def present(b):
    b["today"] = today().isoformat()
    for p in b["projects"]:
        for t in p["tickets"]:
            t["blockedBy"] = blockers(p, t)
            t["ineligible"] = eligibility(p, t)
        p["advice"] = advice(p)
    return b


def advice(p):
    items = []
    for t in p["tickets"]:
        if t["status"] == "Done":
            continue
        why = blockers(p, t)
        late = (date.fromisoformat(t["due"]) - today()).days if t["due"] else None
        if late is not None and late <= 2:
            urgency = (
                "Overdue"
                if late < 0
                else (
                    "Due today"
                    if late == 0
                    else f"Due in {late} day" + ("s" if late > 1 else "")
                )
            )
            fix = (
                "Resolve " + ", ".join(why)
                if why
                else "Review scope and confirm the deadline"
            )
            items.append((late, t["id"], f"{urgency}. {fix}."))
        elif why:
            items.append((3, t["id"], "Unblock by resolving " + ", ".join(why) + "."))
        if t.get("result", {}).get("state") in ("failed", "error"):
            items.append((-10000, t["id"], "Inspect the last run before retrying."))
    for c in p["cycles"]:
        remain = sum(
            t["cycle"] == c["name"] and t["status"] != "Done" for t in p["tickets"]
        )
        if remain and c["end"] <= (today() + timedelta(days=2)).isoformat():
            items.append(
                (
                    1,
                    "",
                    f"{c['name']} ends {c['end']} with {remain} open. Adjust scope or move unfinished work.",
                )
            )
    return [{"id": k, "text": msg} for _, k, msg in sorted(items)]


def modify(fn, version=None):
    with connection() as db:
        db.execute("BEGIN IMMEDIATE")
        b = get(db, "board", empty())
        if version is not None and version != b["version"]:
            raise Conflict("The board changed on another device. Reload before saving.")
        fn(b)
        b["version"] += 1
        put(db, "board", b)
        return b


def action(b, op, key="", tid="", values=None, ids=None):
    values = values or {}
    if op in ("new", "sample"):
        p = sample_project() if op == "sample" else new_project(values)
        if any(other["key"] == p["key"] for other in b["projects"]):
            raise ValueError("This project key is already taken.")
        if op != "sample":
            event(p, "Project created")
        b["projects"].append(p)
        return
    p = lookup(b["projects"], "key", key)
    rows = p["tickets"]
    if op == "project":
        prev = {k: p[k] for k in Project.model_fields}
        model = Project.model_validate({**prev, **values})
        if model.key != key:
            raise ValueError("Project keys are permanent.")
        if model.repo != p["repo"] or model.sync != p["sync"]:
            if (
                any(t["job"] in ("queued", "running") for t in rows)
                and model.repo != p["repo"]
            ):
                raise ValueError("Finish or cancel jobs before changing repositories.")
            p["epoch"] += 1
            p["report"] = {}
            if model.repo != p["repo"]:
                for t in rows:
                    t["sha"] = ""
        p.update(model.model_dump())
        event(p, "Project settings updated")
    elif op == "cycle":
        c = Cycle.model_validate(values).model_dump(mode="json")
        if any(x["name"] == c["name"] for x in p["cycles"]):
            raise ValueError("Choose a unique cycle name.")
        p["cycles"].append(c)
        event(p, "Added " + c["name"])
    elif op == "ticket":
        old = lookup(rows, "id", tid) if tid else {}
        if old.get("job") in ("running", "queued"):
            raise ValueError(
                "Cancel queued work or wait for the active job before editing."
            )
        prev = {k: old[k] for k in Ticket.model_fields} if old else {}
        fields = Ticket.model_validate({**prev, **values}).model_dump(mode="json")
        if fields["cycle"]:
            lookup(p["cycles"], "name", fields["cycle"])
        if not old:
            old = {"id": f"{key}-{len(rows) + 1}", "job": "", "comments": []}
            rows.append(old)
        if any(
            k in fields and fields[k] != old.get(k)
            for k in ("description", "title", "criteria", "steps", "sha")
        ):
            old.pop("result", None)
        old.update(fields)
        verify_dependencies(old, rows)
        if old["status"] == "Done" and blockers(p, old):
            raise ValueError("Resolve the blockers first.")
        if old["status"] != "Done" and any(
            old["id"] in x["depends"]
            and (x["job"] in ("running", "queued") or x["status"] == "Done")
            for x in rows
        ):
            raise ValueError("Reopen dependent tickets or release their jobs first.")
        event(p, old["id"] + (" updated" if tid else " created") + " · " + old["title"])
    elif op == "comment":
        t = lookup(rows, "id", tid)
        message = values.get("text", "")
        if not isinstance(message, str) or not 1 <= len(message.strip()) <= 2000:
            raise ValueError("Write a comment of 1–2,000 characters.")
        t["comments"].append({"text": message.strip(), "at": now()})
        event(p, tid + " · Comment added")
    elif op == "queue":
        if not ids or len(set(ids)) != len(ids):
            raise ValueError("Select one or more distinct tickets.")
        for k in ids:
            t = lookup(rows, "id", k)
            reason = eligibility(p, t)
            if reason:
                raise ValueError(k + " · " + reason)
            t["job"] = "queued"
            t.pop("result", None)
        event(p, "Queued for Codex · " + ", ".join(ids))
    elif op == "cancel":
        t = lookup(rows, "id", tid)
        if t["job"] != "queued":
            raise ValueError("Only waiting jobs can be cancelled.")
        t["job"] = ""
        event(p, tid + " removed from queue")
    else:
        raise ValueError("Unknown board action")
