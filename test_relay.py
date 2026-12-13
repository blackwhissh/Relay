"""Run python -B -m unittest -v from this directory. No live network or AI requests."""

import json
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch
from fastapi.testclient import TestClient

import board
import bridge
import github_sync as gh
import server
import worker


class Relay(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        data = patch.object(board, "DATA", Path(tmp.name) / "data")
        data.start()
        self.addCleanup(data.stop)
        self.root = Path(tmp.name)
        self.act("new", values={"name": "Test", "key": "PR", "repo": "owner/repo"})

    def act(self, op, tid="", values=None, ids=None):
        return board.modify(lambda b: board.action(b, op, "PR", tid, values, ids))

    def ticket(self, **values):
        return self.act(
            "ticket",
            values={
                "title": "Task",
                "mode": "Codex",
                "criteria": "Test passes",
                **values,
            },
        )

    def p(self):
        return board.read()["projects"][0]

    def test_dependency_and_atomic_selection(self):
        self.ticket()
        self.ticket(depends=["PR-1"])
        with self.assertRaisesRegex(ValueError, "Blocked"):
            self.act("queue", ids=["PR-1", "PR-2"])
        self.assertEqual(self.p()["tickets"][0]["job"], "")
        with self.assertRaisesRegex(ValueError, "Circular"):
            self.act("ticket", "PR-1", {"depends": ["PR-2"]})
        self.act("ticket", "PR-1", {"status": "Done"})
        self.act("queue", ids=["PR-2"])
        with self.assertRaisesRegex(ValueError, "dependent"):
            self.act("ticket", "PR-1", {"status": "Review"})
        self.act("cancel", "PR-2")
        self.act("ticket", "PR-1", {"status": "Review"})

    def test_manual_and_missing_criteria(self):
        for i, changes in enumerate(
            [{"mode": "Manual"}, {"criteria": " "}, {"blocker": "Waiting"}], 1
        ):
            self.ticket(**changes)
            with self.assertRaises(ValueError):
                self.act("queue", ids=[f"PR-{i}"])

    def test_queue_and_conflict(self):
        self.ticket()
        self.ticket()
        v = board.read()["version"]
        self.act("queue", ids=["PR-1", "PR-2"])
        with self.assertRaises(board.Conflict):
            board.modify(lambda b: None, v)
        with self.assertRaises(ValueError):
            self.act("ticket", "PR-1", {"title": "Replaced"})
        self.act("comment", "PR-1", {"text": "Note"})
        self.assertEqual(self.p()["tickets"][0]["comments"][0]["text"], "Note")

    def test_cycles_and_feedback(self):
        d = board.today().isoformat()
        self.act("cycle", values={"name": "One", "start": d, "end": d})
        self.ticket(cycle="One", due=d)
        self.assertIn("Due today", board.advice(self.p())[0]["text"])
        self.assertEqual(len(board.advice(self.p())), 2)
        with self.assertRaises(ValueError):
            self.ticket(cycle="unknown")

    def test_sync_off_fresh_and_stale(self):
        sha = "a" * 40
        self.ticket(sha=sha)
        with patch.object(gh, "github") as request:
            gh.poll(self.p())
            request.assert_not_called()
            self.act("project", values={"sync": True})
            request.side_effect = [
                [{"sha": sha, "commit": {"message": "Repair bug"}}],
                {
                    "total_count": 1,
                    "check_runs": [{"status": "completed", "conclusion": "success"}],
                },
            ]
            gh.poll(self.p())
            self.assertEqual(self.p()["report"]["checks"][sha], "Passed")
            self.assertEqual(self.p()["tickets"][0]["status"], "To do")
            gh.poll(self.p())
            self.assertEqual(request.call_count, 2)

            def disable(old):
                self.act("project", values={"sync": False})
                return {"checks": {}}

            with patch.object(gh, "inspect", side_effect=disable):
                gh.poll(self.p(), force=True)
            self.assertEqual(self.p()["report"], {})

    def test_partial_results_never_green(self):
        for n, runs in [
            (1, []),
            (0, []),
            (1, [{"status": "completed", "conclusion": "skipped"}]),
            (1, [{"status": "running", "conclusion": None}]),
            (1, [{"status": "completed", "conclusion": "failure"}]),
        ]:
            with patch.object(
                gh, "github", return_value={"total_count": n, "check_runs": runs}
            ):
                self.assertNotEqual(gh.checks("repo", "ref"), "Passed")

    def test_web_auth_and_origin(self):
        server.password("unittest local password")
        client = TestClient(server.app, base_url="http://127.0.0.1")
        self.assertEqual(client.get("/board").status_code, 401)
        self.assertEqual(client.post("/login", json={}).status_code, 403)
        client.headers.update({"x-relay": "1"})
        self.assertEqual(
            client.post("/login", json={"password": "wrong"}).status_code, 401
        )
        self.assertEqual(
            client.post(
                "/login", json={"password": "unittest local password"}
            ).status_code,
            200,
        )
        self.assertEqual(client.get("/board").status_code, 200)
        self.assertEqual(
            client.post(
                "/change", headers={"origin": "http://example.org"}, json={}
            ).status_code,
            403,
        )
        self.assertEqual(
            client.post("/change", json={"op": "sample", "version": 0}).status_code, 409
        )
        self.assertEqual(client.post("/logout").status_code, 200)
        self.assertEqual(client.get("/board").status_code, 401)

    def test_bridge_stdio(self):
        reqs = [
            ("initialize", {"protocolVersion": "2025-06-18"}),
            ("tools/list", {}),
            ("tools/call", {"name": "read_board", "arguments": {"key": "PR"}}),
        ]
        payload = "".join(
            json.dumps({"jsonrpc": "2.0", "id": i, "method": m, "params": params})
            + "\n"
            for i, (m, params) in enumerate(reqs)
        )
        replies = subprocess.run(
            [sys.executable, "-B", str(board.ROOT / "bridge.py")],
            input=payload,
            capture_output=True,
            text=True,
            check=True,
            env={**os.environ, "RELAY_DATA": str(board.DATA)},
        ).stdout
        init, tools, project = [
            json.loads(line)["result"] for line in replies.splitlines()
        ]
        self.assertEqual(init["protocolVersion"], "2025-06-18")
        self.assertEqual(len(tools["tools"]), 7)
        self.assertEqual(
            json.loads(project["content"][0]["text"])["project"]["repo"], "owner/repo"
        )

    def test_bridge_edits(self):
        bridge.call(
            "save_ticket", {"key": "PR", "version": 1, "values": {"title": "First"}}
        )
        bridge.call(
            "add_comment", {"version": 2, "key": "PR", "tid": "PR-1", "text": "hello"}
        )
        self.assertEqual(self.p()["tickets"][0]["comments"][0]["text"], "hello")
        with self.assertRaises(board.Conflict):
            bridge.call(
                "save_ticket",
                {"version": 2, "key": "PR", "values": {"title": "Invalid"}},
            )

    def test_worker_with_real_git_and_stubbed_codex(self):
        repo = self.root / "source"
        repo.mkdir()
        worker.git(repo, "init")
        (repo / "a.txt").write_text("initial")
        worker.git(repo, "add", "a.txt")
        worker.git(
            repo,
            "-c",
            "user.name=Relay test",
            "-c",
            "user.email=test@example.invalid",
            "commit",
            "-m",
            "fixture",
        )
        worker.git(repo, "remote", "add", "origin", "https://github.com/owner/other")
        self.ticket()
        self.act("queue", ids=["PR-1"])
        with self.assertRaises(ValueError):
            worker.claim("PR", repo)
        worker.git(
            repo, "remote", "set-url", "origin", "https://github.com/owner/repo.git"
        )
        t, run = worker.claim("PR", repo)
        self.assertIsNone(worker.claim("PR", repo))

        def fake(exe, checkout, prompt, output, schema=None):
            if schema:
                output.write_text(
                    json.dumps(
                        {"verdict": "pass", "tests_run": False, "evidence": "No tests"}
                    )
                )
            else:
                (checkout / "a.txt").write_text("change")

        with patch.object(worker, "invoke", side_effect=fake):
            state, note = worker.execute("stub", repo, t, self.root / "job")
        self.assertEqual(state, "failed")
        self.assertEqual((repo / "a.txt").read_text(), "initial")
        self.assertEqual(worker.git(self.root / "job" / "code", "remote"), "")
        worker.finish("PR", t["id"], run, state, note)
        self.assertEqual(self.p()["tickets"][0]["status"], "Review")
        self.assertIn("No tests", self.p()["tickets"][0]["result"]["note"])

    def test_example_cannot_be_executed(self):
        with self.assertRaisesRegex(ValueError, "Example"):
            worker.validate(board.sample_project(), self.root)
        with self.assertRaises(ValueError):
            self.act("project", values={"repo": "foo/..", "sync": True})


if __name__ == "__main__":
    unittest.main()
