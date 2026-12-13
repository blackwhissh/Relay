"""Opt-in read-only GitHub polling. Never run repository contents in the web service."""

import json
import os
import threading
import urllib.error
import urllib.request
from datetime import datetime, timezone
from board import read, modify, lookup, now, advice, event

wake = threading.Event()
INTERVAL = 3600


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        return None


def github(path):
    headers = {
        "Accept": "application/vnd.github+json",
        "User-Agent": "relay-personal-board",
    }
    token = os.environ.get("RELAY_GITHUB_TOKEN")
    if token:
        headers["Authorization"] = "Bearer " + token
    req = urllib.request.Request(
        "https://api.github.com/repos/" + path, headers=headers
    )
    with urllib.request.build_opener(NoRedirect).open(req, timeout=12) as res:
        return json.load(res)


def checks(repo, sha):
    result = github(f"{repo}/commits/{sha}/check-runs?per_page=100")
    runs = result["check_runs"]
    if result["total_count"] > len(runs):
        return "Incomplete"
    if not runs:
        return "No checks"
    if any(
        r["conclusion"]
        in (
            "failure",
            "timed_out",
            "cancelled",
            "action_required",
            "startup_failure",
            "stale",
        )
        for r in runs
    ):
        return "Failed"
    if any(r["status"] != "completed" for r in runs):
        return "Pending"
    return (
        "Passed" if all(r["conclusion"] == "success" for r in runs) else "Inconclusive"
    )


def inspect(p):
    repo = p["repo"]
    commits = github(repo + "/commits?per_page=5")
    report = {
        "commits": [
            {"sha": c["sha"], "title": c["commit"]["message"].split("\n")[0][:160]}
            for c in commits
        ],
        "checks": {},
    }
    refs = list(
        dict.fromkeys(
            [c["sha"] for c in commits[:1]]
            + [t["sha"] for t in p["tickets"] if t["sha"] and t["status"] != "Done"]
        )
    )
    for sha in refs:
        try:
            report["checks"][sha] = checks(repo, sha)
        except (OSError, ValueError, KeyError):
            report["checks"][sha] = "Unavailable"
    return report


def poll(p, force=False):
    at = p["report"].get("at")
    if not p["sync"] or (
        not force
        and at
        and (datetime.now(timezone.utc) - datetime.fromisoformat(at)).total_seconds()
        < INTERVAL
    ):
        return
    try:
        report = inspect(p)
    except urllib.error.HTTPError as ex:
        report = {
            "error": f"GitHub returned {ex.code}. Check the repository, permissions and rate limit."
        }
    except Exception:
        report = {"error": "Could not read GitHub. Retrying in an hour."}
    report["at"] = now()

    def save(b):
        live = lookup(b["projects"], "key", p["key"])
        if (
            not live["sync"]
            or live["epoch"] != p["epoch"]
            or live["report"].get("at") != at
        ):
            raise ValueError("Sync settings changed")
        report["feedback"] = advice(live)
        live["report"] = report
        event(
            live,
            "GitHub review unavailable"
            if report.get("error")
            else "Reviewed GitHub checks and deadlines",
        )

    try:
        modify(save)
    except ValueError:
        pass


def scheduler(stop):
    while not stop.is_set():
        wake.clear()
        for key in [p["key"] for p in read()["projects"] if p["sync"]]:
            if stop.is_set():
                return
            project = lookup(read()["projects"], "key", key)
            poll(project)
        wake.wait(60)
