"""Specs, approvals and builds end to end: the agent's API, real git worktrees, the scripted Claude."""
import json
import os
import shutil
import sqlite3
import stat
import subprocess
import threading
import time
import unittest
from unittest import mock

from helpers import AGENT, HOME, ROOT, Running, server
from test_chat import SECRET, fake_log

import chat
import chat_mcp
import runs

SPEC = "2026-01-31-dark-mode-design.md"
TEXT = "# Dark mode\n\n## Goal\n\nA dark look.\n"
PROJECT = ROOT / "buildme"
ORIGIN = HOME / "origin.git"


def git(*args, cwd=PROJECT):
    return subprocess.run(["git", "-c", "user.name=Test", "-c", "user.email=test@example.com", *args], cwd=cwd, check=True,
                          capture_output=True, text=True).stdout.strip()


class Plan(unittest.TestCase):
    def test_counts_checkboxes_outside_code_blocks(self):
        steps = runs.plan_steps("# Plan\n- [x] One\n  * [ ] Two\n1. [X] Three\n```\n- [ ] not this\n```\n- [] nor this\n"
                                "~~~~\n- [ ] no\n~~~\n- [ ] no\n~~~~\n+ [ ]  Four  words\n[ ] no bullet\n")
        self.assertEqual([("One", True), ("Two", False), ("Three", True), ("Four words", False)],
                         [(s["text"], s["done"]) for s in steps])

    def test_the_compare_url_is_built_only_for_github(self):
        branch = "claude-run/2026-01-31-dark-mode-abc123"
        url = f"https://github.com/example-org/example-repo/compare/{branch}?expand=1"
        for remote in ("git@github.com:example-org/example-repo.git", "git@github.com:example-org/example-repo",
                       "https://github.com/example-org/example-repo", "https://github.com/example-org/example-repo.git",
                       "https://github.com/example-org/example-repo/", "ssh://git@github.com/example-org/example-repo.git",
                       "https://user:token@github.com/example-org/example-repo.git"):
            self.assertEqual(url, runs.compare_url(remote, branch), remote)
        for remote in ("git@gitlab.com:example-org/example-repo.git", "https://git.example.org/example-org/example-repo",
                       "https://github.com.example.org/a/b", "/srv/git/repo.git", "https://github.com/only-owner",
                       "https://github.com/a/b/c", "https://github.com/a/b c", "git@github.com:../x.git", ""):
            self.assertIsNone(runs.compare_url(remote, branch), remote)

    def test_credentials_never_show_in_gits_error(self):
        said = runs.scrub("fatal: unable to access 'https://user:ghp_secret@github.com/a/b.git/': 403\n"
                          "remote: https://x-access-token:abc@example.org/r")
        self.assertNotIn("ghp_secret", said)
        self.assertNotIn("abc@", said)
        self.assertIn("https://***@github.com/a/b.git/", said)

    def test_claude_itself_still_can_not_push_merge_or_open_a_pull_request(self):
        args = runs.claude_args("/x/mcp.json")
        denied = args[args.index("--disallowedTools") + 1:args.index("--append-system-prompt")]
        for rule in ("Bash(git push:*)", "Bash(git merge:*)", "Bash(gh pr:*)"):
            self.assertIn(rule, denied)
        self.assertIn("Never push, merge, open a pull request", runs.SYSTEM_PROMPT)
        self.assertIn("Never push, merge", runs.BRIEF)

    def test_the_time_limit_can_not_be_turned_off(self):
        for raw, seconds in {"": 43200, "0": 60, "7200": 7200, "999999": 86400, "inf": 43200, "-1": 43200}.items():
            with mock.patch.dict(os.environ, RC_RUN_TIMEOUT=raw):
                self.assertEqual(seconds, runs._timeout(), raw)


class RunsTest(unittest.TestCase):
    def setUp(self):
        self.agent = Running()
        self.addCleanup(self.agent.close)
        self.agent.store.add("Pixel-test", SECRET)
        self.addCleanup((HOME / ".claude.json").unlink, True)
        shutil.rmtree(PROJECT, ignore_errors=True)
        shutil.rmtree(runs.data_dir(), ignore_errors=True)
        self.addCleanup(shutil.rmtree, runs.data_dir(), True)
        self.addCleanup(shutil.rmtree, PROJECT, True)
        self.addCleanup(self.stop_all)
        patch = mock.patch.object(runs, "POLL", 0.05)
        patch.start()
        self.addCleanup(patch.stop)
        (PROJECT / "docs" / "specs").mkdir(parents=True)
        (PROJECT / "README").write_text("x\n")
        git("init", "-q", "-b", "main")
        git("add", "README")
        git("commit", "-qm", "first")
        shutil.rmtree(ORIGIN, ignore_errors=True)
        self.addCleanup(shutil.rmtree, ORIGIN, True)
        git("init", "-q", "--bare", str(ORIGIN))
        git("remote", "add", "origin", str(ORIGIN))
        self.trust(PROJECT)
        self.write(TEXT)

    def stop_all(self):
        for r in server.RUNS.store.runs():
            server.RUNS.stop(r["id"])

    @staticmethod
    def trust(*paths):
        (HOME / ".claude.json").write_text(json.dumps(
            {"projects": {str(p.resolve()): {"hasTrustDialogAccepted": True} for p in paths}}))

    @staticmethod
    def write(text, name=SPEC):
        (PROJECT / "docs" / "specs" / name).write_bytes(text if isinstance(text, bytes) else text.encode())

    def api(self, method, path, body=None):
        return self.agent.signed(method, path, body, secret=SECRET)

    def spec(self):
        return self.api("GET", f"/api/v1/specs?folder=buildme&spec={SPEC}")[1]["spec"]

    def approve(self, hash_=None):
        return self.api("POST", "/api/v1/specs/approve",
                        {"folder": "buildme", "spec": SPEC, "hash": hash_ or self.spec()["hash"]})

    def start(self, **more):
        return self.api("POST", "/api/v1/runs", {"folder": "buildme", "spec": SPEC, **more})

    def build(self, *words):
        self.write(TEXT + "".join(f"\nFAKE:{w}\n" for w in words))
        self.assertEqual(200, self.approve()[0])
        code, r = self.start()
        self.assertEqual(201, code, r)
        return r["run"]["id"]

    def detail(self, run_id, after=0):
        code, r = self.api("GET", f"/api/v1/runs/{run_id}?after={after}")
        self.assertEqual(200, code, r)
        return r

    def until(self, run_id, test, seconds=30):
        end = time.time() + seconds
        while True:
            r = self.detail(run_id)["run"]
            if test(r):
                return r
            self.assertLess(time.time(), end, r)
            time.sleep(0.05)

    def over(self, run_id):
        return self.until(run_id, lambda r: r["status"] != "running")

    @staticmethod
    def pushed():
        """{branch: commit} of what the bare origin holds."""
        out = git("for-each-ref", "--format=%(refname:short) %(objectname)", "refs/heads", cwd=ORIGIN)
        return dict(line.split() for line in out.splitlines())

    def alert(self, run_id):
        sessions = self.api("GET", "/api/v1/sessions/state")[1]["sessions"]
        return next((s for s in sessions if s.get("run") == run_id), None)

    # ------------------------------------------------------------------ specs

    def test_lists_specs_and_an_approval_holds_only_for_the_text_approved(self):
        (PROJECT / "docs" / "specs" / "notes.md").write_text("no spec")
        listed = [s for s in self.api("GET", "/api/v1/specs")[1]["specs"] if s["folder"] == "buildme"]
        self.assertEqual([(SPEC, "Dark mode", "new", None)],
                         [(s["spec"], s["title"], s["state"], s["lastRun"]) for s in listed])
        self.assertNotIn("text", listed[0])
        self.assertEqual("not_approved", self.start()[1]["code"])
        read = self.spec()
        self.assertEqual(TEXT, read["text"])
        self.write(TEXT + "more")
        self.assertEqual("spec_changed", self.approve(read["hash"])[1]["code"], "it changed while being read")
        self.assertEqual("new", self.spec()["state"])
        self.assertEqual("approved", self.approve()[1]["spec"]["state"])
        self.write(TEXT + "more, and worse")
        self.assertEqual("changed", self.spec()["state"])
        self.assertEqual("spec_changed", self.start()[1]["code"])
        self.assertEqual([], self.api("GET", "/api/v1/runs")[1]["runs"])

    def test_only_spec_names_in_listed_folders_and_no_links(self):
        outside = HOME / "outside"
        outside.mkdir(exist_ok=True)
        self.addCleanup(shutil.rmtree, outside)
        (outside / SPEC).write_text("secret")
        bad = ["../../../outside/" + SPEC, "/etc/passwd", "..", "", "2026-01-31-x-design.md/..", SPEC + "\n", "README",
               "2026-01-31-" + "a" * 200 + "-design.md", "2026-01-31-Up-design.md", None, 5, [SPEC]]
        for name in bad:
            for path in ("/api/v1/runs", "/api/v1/specs/approve"):
                code, r = self.api("POST", path, {"folder": "buildme", "spec": name})
                self.assertEqual((400, "bad_spec"), (code, r["code"]), name)
        for folder in ("..", "../home", ".hidden", ".assistant", ".runs", str(PROJECT), None):
            self.assertEqual("unknown_folder", self.api("POST", "/api/v1/runs", {"folder": folder, "spec": SPEC})[1]["code"])
        self.assertEqual("bad_request", self.start(path="/tmp")[1]["code"])
        specs = PROJECT / "docs" / "specs"
        for link, target in ((specs / SPEC, outside / SPEC), (specs, outside), (PROJECT / "docs", outside)):
            with self.subTest(link=link.name):
                shutil.rmtree(link) if link.is_dir() else link.unlink()
                link.symlink_to(target)
                self.assertEqual("unknown_spec", self.start()[1]["code"])
                self.assertEqual([], [s for s in self.api("GET", "/api/v1/specs")[1]["specs"] if s["folder"] == "buildme"])
                link.unlink()
                specs.mkdir(parents=True, exist_ok=True)
                self.write(TEXT)
        (specs / SPEC).unlink()
        os.mkfifo(specs / SPEC)
        self.assertEqual("unknown_spec", self.start()[1]["code"])

    def test_a_spec_that_would_not_show_as_it_is_can_not_be_approved(self):
        for text in ("# A\n‮gnp.exe", "# A\nx​y", "# A\n\x1b[8mhidden", b"# A\n\xff", "  \n", "# A\n\U000e0041"):
            self.write(text)
            s = self.spec()
            self.assertTrue(s["problem"], text)
            self.assertEqual("", s["text"])
            self.assertEqual("spec_unreadable", self.approve(s["hash"])[1]["code"])
        self.write("# Größe ✅\r\n\ttabs are fine 👩‍💻\r\n")
        self.assertEqual(200, self.approve()[0])
        self.write("x" * (runs.MAX_SPEC_BYTES + 1))
        self.assertEqual("unknown_spec", self.start()[1]["code"])

    def test_nothing_is_approved_or_started_without_a_paired_devices_signature(self):
        for path in ("/api/v1/specs/approve", "/api/v1/runs"):
            body = {"folder": "buildme", "spec": SPEC, "hash": "0" * 64}
            self.assertEqual(401, self.agent.request("POST", path, body)[0])
            self.assertEqual(401, self.agent.signed("POST", path, body, secret="0" * 64)[0])
        self.assertEqual(["approve", "share_file"], [t["name"] for t in chat_mcp.TOOLS], "no tool for it either")

    # ------------------------------------------------------------------ builds

    def test_a_build_works_in_its_own_worktree_and_reports_the_plans_progress(self):
        (PROJECT / "README").write_text("the user's unsaved work\n")
        before = git("status", "--porcelain")
        mark = len(fake_log())
        run_id = self.build()
        r = self.over(run_id)
        self.assertEqual(("done", None, "history", 3, 3), (r["status"], r["error"], r["group"], r["done"], r["total"]))
        self.assertEqual([("Step 1", True), ("Step 2", True), ("Step 3", True)], [(s["text"], s["done"]) for s in r["steps"]])
        self.assertEqual("Built it. All checks pass.", r["summary"])
        self.assertEqual(3, r["commits"])
        self.assertGreater(r["tokens"]["cacheRead"], 0)
        self.assertEqual("main", git("branch", "--show-current"))
        self.assertEqual(before, git("status", "--porcelain"), "the user's checkout is as it was")
        where = PROJECT / r["worktree"]
        self.assertEqual(PROJECT / ".claude" / "worktrees", where.parent)
        self.assertTrue(where.is_dir(), "a worktree is never deleted")
        self.assertEqual(r["branch"], git("branch", "--show-current", cwd=where))
        self.assertTrue(r["branch"].startswith("claude-run/2026-01-31-dark-mode-"))
        self.assertEqual(1, (PROJECT / ".git" / "info" / "exclude").read_text().count("/.claude/worktrees/"))
        log = fake_log()[mark:]
        argv = next(e["data"] for e in log if e["kind"] == "argv")
        self.assertEqual("acceptEdits", argv[argv.index("--permission-mode") + 1])
        for never in ("--dangerously-skip-permissions", "bypassPermissions", "dontAsk", "--model", "--effort"):
            self.assertNotIn(never, argv)
        for rule in ("Bash(git push:*)", "Bash(gh pr:*)", f"Read(/{runs.data_dir()}/**)"):
            self.assertIn(rule, argv)
        brief = next(e["data"] for e in log if e["kind"] == "stdin")["message"]["content"][0]["text"]
        self.assertTrue(brief.startswith("Build the approved spec"))
        self.assertTrue(brief.rstrip().endswith(TEXT.rstrip()))
        self.assertIn("Never push, merge", brief)
        self.assertEqual(brief, server.RUNS.store.get(run_id)["prompt"])
        events = self.detail(run_id)["events"]
        self.assertIn(("assistant", "Built it. All checks pass."), [(e["type"], e["text"]) for e in events])
        self.assertEqual([], self.detail(run_id, events[-1]["seq"])["events"])
        with server.RUNS.lock:  # its chat goes right after its status
            self.assertEqual([], [m for _, m in chat.all_chats() if m["folder"] == chat.RUNS_FOLDER])
        self.assertEqual("idle", self.alert(run_id)["state"])
        self.assertEqual({"id": run_id, "status": "done", "hash": self.spec()["hash"]},
                         next(s["lastRun"] for s in self.api("GET", "/api/v1/specs")[1]["specs"] if s["spec"] == SPEC))
        self.assertEqual("already_built", self.start()[1]["code"], "a built design isn't built again by a stray tap")
        for again in ("yes", None):
            self.assertEqual(400, self.start(again=again)[0])
        self.assertEqual(201, self.start(again=True)[0], "an approved spec can be built again, next to the old worktree")

    def test_a_finished_build_is_pushed_after_claude_and_only_its_branch(self):
        calls = []
        real = runs._git

        def spy(path, env, *args, **kw):
            calls.append(args)
            return real(path, env, *args, **kw)

        with mock.patch.object(runs, "_git", spy):
            r = self.over(self.build())
        self.assertEqual("done", r["status"])
        self.assertEqual({"result": "pushed", "reason": None, "message": "Pushed", "detail": None, "url": None}, r["push"],
                         "no URL for a remote that isn't on github.com")
        where = PROJECT / r["worktree"]
        self.assertEqual({r["branch"]: git("rev-parse", "HEAD", cwd=where)}, self.pushed(), "main stays where it is")
        self.assertEqual(f"origin/{r['branch']}", git("rev-parse", "--abbrev-ref", "@{upstream}", cwd=where))
        self.assertEqual([(*runs.NO_HOOKS, "push", "--no-verify", "-u", "origin", r["branch"])],
                         [a for a in calls if "push" in a])
        self.assertFalse([a for a in calls if any("force" in x or x.startswith("+") for x in a)])
        self.assertEqual(r["push"], self.api("GET", "/api/v1/runs")[1]["runs"][0]["push"])

    def test_a_build_that_did_not_finish_is_never_pushed(self):
        for word in ("half", "error", "crash"):  # blocked (steps left unticked), failed
            with self.subTest(word):
                r = self.over(self.build(word))
                self.assertEqual(("failed", None), (r["status"], r["push"]))
        run_id = self.build("hang")
        self.until(run_id, lambda r: r["done"] == 1)
        self.assertEqual(("stopped", None), (lambda r: (r["status"], r["push"]))(
            self.api("POST", f"/api/v1/runs/{run_id}/stop", {})[1]["run"]))
        run_id = self.build("hang")
        self.until(run_id, lambda r: r["done"] == 1)
        with mock.patch.object(runs, "TIMEOUT", 0):
            self.assertEqual(("timed_out", None), (lambda r: (r["status"], r["push"]))(self.over(run_id)))
        run_id = self.build("hang")
        self.until(run_id, lambda r: r["done"] == 1)
        d = chat.CHATS / server.RUNS.store.get(run_id)["chat"]
        claude = fake_log()[-1]["pid"]
        with server.RUNS.lock:
            for pid in (chat.runner_info(d)["pid"], claude):
                os.kill(pid, 9)
            time.sleep(0.2)
            runs.Runs(server.ENV, server.GIT_ENV).recover()
        self.assertEqual(("interrupted", None), (lambda r: (r["status"], r["push"]))(self.detail(run_id)["run"]))
        self.assertEqual({}, self.pushed())

    def test_a_done_build_that_is_not_clean_is_not_pushed_and_says_why(self):
        r = self.over(self.build("dirty"))
        self.assertEqual("done", r["status"])
        self.assertEqual(("not_pushed", "uncommitted", "Not pushed: the worktree has uncommitted changes"),
                         (r["push"]["result"], r["push"]["reason"], r["push"]["message"]))
        where = PROJECT / r["worktree"]
        (where / "scratch.txt").unlink()
        stored = server.RUNS.store.get(r["id"])
        plan = where / stored["plan"]
        ticked = plan.read_text()
        plan.write_text(ticked.replace("- [x] Step 2", "- [ ] Step 2"))
        self.assertEqual("unticked", server.RUNS._push(stored)["reason"])
        plan.write_text(ticked)
        git("reset", "-q", "--soft", stored["base"], cwd=where)
        self.assertEqual("no_commits", server.RUNS._push(stored)["reason"])
        git("commit", "-qm", "all of it", cwd=where)
        git("remote", "remove", "origin")
        self.assertEqual(("no_origin", "Not pushed: the project has no remote named origin"),
                         (lambda p: (p["reason"], p["message"]))(server.RUNS._push(stored)))
        self.assertEqual({}, self.pushed())

    def test_a_privacy_scan_finding_stops_the_push(self):
        scan = PROJECT / "pve-runners" / "scripts" / "privacy-scan.sh"
        scan.parent.mkdir(parents=True)
        shutil.copy(AGENT.parent / "pve-runners" / "scripts" / "privacy-scan.sh", scan)
        git("add", "-A")
        git("commit", "-qm", "the scan")
        r = self.over(self.build("leak"))
        self.assertEqual(("done", "not_pushed", "privacy_scan", "Not pushed: privacy scan found something"),
                         (r["status"], r["push"]["result"], r["push"]["reason"], r["push"]["message"]))
        self.assertIn("notes.txt:1:192.168." + "1.20", r["push"]["detail"])
        self.assertEqual({}, self.pushed())
        r = self.over(self.build())
        self.assertEqual("pushed", r["push"]["result"], "a clean branch passes the scan")

    def test_findings_the_changed_files_already_had_do_not_stop_the_push(self):
        scan = PROJECT / "pve-runners" / "scripts" / "privacy-scan.sh"
        scan.parent.mkdir(parents=True)
        shutil.copy(AGENT.parent / "pve-runners" / "scripts" / "privacy-scan.sh", scan)
        remote = "git" + "@github.com:example-org/example-repo.git"  # one of the scan's known false positives
        (PROJECT / "README").write_text(f"clone {remote}\n")
        git("add", "-A")
        git("commit", "-qm", "the scan, and a README it flags")
        r = self.over(self.build("touch"))
        self.assertEqual(("done", "pushed"), (r["status"], r["push"]["result"]), r["push"])
        r = self.over(self.build("touch", "leak"))
        self.assertEqual("privacy_scan", r["push"]["reason"], "what the branch adds still stops it")
        self.assertIn("notes.txt:1:192.168." + "1.20", r["push"]["detail"])
        self.assertNotIn("README", r["push"]["detail"], "only the new finding is reported")

    def test_a_build_that_changes_gits_settings_is_not_pushed_and_hooks_never_run(self):
        r = self.over(self.build("reroute"))
        self.assertEqual(("done", "not_pushed", "git_settings"), (r["status"], r["push"]["result"], r["push"]["reason"]))
        self.assertEqual("Not pushed: the repository's git settings changed during the build", r["push"]["message"])
        code, again = self.api("POST", f"/api/v1/runs/{r['id']}/push", {})
        self.assertEqual((200, "git_settings"), (code, again["run"]["push"]["reason"]), "Push again checks it too")
        self.assertEqual({}, self.pushed())
        git("config", "--unset", "remote.origin.pushurl")
        ran = PROJECT / "hook-ran"
        hook = PROJECT / ".git" / "hooks" / "pre-push"
        hook.write_text(f"#!/bin/sh\ntouch {ran}\n")
        hook.chmod(0o755)
        git("branch", "-q", "mine")
        git("push", "-q", "-u", "origin", "mine")  # the user's own push meanwhile: not a reason to refuse
        ran.unlink()
        r = self.over(self.build())
        self.assertEqual("pushed", r["push"]["result"], r["push"])
        self.assertFalse(ran.exists(), "a hook in the repository never runs with the push")

    def test_pushing_holds_no_lock_and_the_build_ends_done_once_it_is_in(self):
        release, started = threading.Event(), threading.Event()
        real = runs.Runs._push

        def slow(runs_, r, *a):
            started.set()
            release.wait(30)
            return real(runs_, r, *a)

        with mock.patch.object(runs.Runs, "_push", slow):
            run_id = self.build()
            self.assertTrue(started.wait(30))
            self.assertTrue(server.RUNS.lock.acquire(timeout=2), "the lock is free while it pushes")
            server.RUNS.lock.release()
            r = self.api("POST", f"/api/v1/runs/{run_id}/stop", {})[1]["run"]
            self.assertEqual(("running", None), (r["status"], r["push"]), "Claude is done: stop doesn't undo it")
            release.set()
            r = self.over(run_id)
        self.assertEqual(("done", "pushed"), (r["status"], r["push"]["result"]))

    def test_a_rejected_push_leaves_the_build_done_and_can_be_tried_again(self):
        hook = ORIGIN / "hooks" / "pre-receive"
        hook.write_text("#!/bin/sh\necho 'no pushes today' >&2\nexit 1\n")
        hook.chmod(0o755)
        r = self.over(self.build())
        self.assertEqual(("done", "history", "push_failed"), (r["status"], r["group"], r["push"]["result"]))
        self.assertIn("no pushes today", r["push"]["detail"])
        self.assertEqual("idle", self.alert(r["id"])["state"], "a failed push doesn't make the build need you")
        code, again = self.api("POST", f"/api/v1/runs/{r['id']}/push", {})
        self.assertEqual((200, "push_failed"), (code, again["run"]["push"]["result"]))
        hook.unlink()
        code, again = self.api("POST", f"/api/v1/runs/{r['id']}/push", {})
        self.assertEqual((200, "done", "pushed"), (code, again["run"]["status"], again["run"]["push"]["result"]))
        self.assertEqual([r["branch"]], list(self.pushed()))
        self.assertEqual("pushed", self.detail(r["id"])["run"]["push"]["result"])

    def test_only_a_done_build_can_be_pushed(self):
        run_id = self.build("half")
        self.assertEqual("failed", self.over(run_id)["status"])
        self.assertEqual((409, "not_done"), (lambda c, r: (c, r["code"]))(*self.api("POST", f"/api/v1/runs/{run_id}/push", {})))
        self.assertEqual("unknown_run", self.api("POST", "/api/v1/runs/0123456789abcdef/push", {})[1]["code"])
        self.assertEqual({}, self.pushed())

    def test_with_the_switch_off_nothing_is_pushed_until_the_user_asks(self):
        self.assertTrue(self.spec()["push"], "on by default")
        self.assertTrue(next(s for s in self.api("GET", "/api/v1/specs")[1]["specs"] if s["spec"] == SPEC)["push"])
        for bad in ({"folder": "buildme", "push": "no"}, {"folder": "buildme"}, {"folder": "..", "push": False},
                    {"folder": "buildme", "push": False, "path": "/tmp"}):
            self.assertEqual(400, self.api("POST", "/api/v1/specs/settings", bad)[0], bad)
        self.assertEqual(401, self.agent.request("POST", "/api/v1/specs/settings", {"folder": "buildme", "push": False})[0])
        code, r = self.api("POST", "/api/v1/specs/settings", {"folder": "buildme", "push": False})
        self.assertEqual((200, {"folder": "buildme", "push": False}), (code, r["settings"]))
        self.assertFalse(self.spec()["push"])
        r = self.over(self.build())
        self.assertEqual(("done", "not_pushed", "switched_off", "Not pushed: switched off"),
                         (r["status"], r["push"]["result"], r["push"]["reason"], r["push"]["message"]))
        self.assertEqual({}, self.pushed())
        r = self.api("POST", f"/api/v1/runs/{r['id']}/push", {})[1]["run"]
        self.assertEqual("pushed", r["push"]["result"])
        self.assertEqual([r["branch"]], list(self.pushed()))
        self.assertTrue(self.api("POST", "/api/v1/specs/settings", {"folder": "buildme", "push": True})[1]["settings"]["push"])

    def test_a_build_that_goes_wrong_needs_attention_until_dismissed(self):
        for word, error in {"half": "2 of 3 steps not done", "noplan": "without a plan", "error": "usage limit",
                            "crash": "stopped unexpectedly"}.items():
            with self.subTest(word):
                run_id = self.build(word)
                r = self.over(run_id)
                self.assertEqual(("failed", "attention"), (r["status"], r["group"]))
                self.assertIn(error, r["error"])
                a = self.alert(run_id)
                self.assertEqual(("needs_you", "input", None, r["error"], r["ended"]),
                                 (a["state"], a["reason"], a["folder"], a["question"], a["waitingSince"]))
                self.assertEqual("history", self.api("POST", f"/api/v1/runs/{run_id}/dismiss", {})[1]["run"]["group"])
                self.assertIsNone(self.alert(run_id))

    def test_permission_questions_go_to_the_user_and_only_through_the_run(self):
        run_id = self.build("permission")
        r = self.until(run_id, lambda r: r["asks"])
        ask = r["asks"][0]
        self.assertEqual(("Bash", "Bash: npm test"), (ask["tool"], ask["summary"]))
        a = self.alert(run_id)
        self.assertEqual(("needs_you", "permission", "Bash: npm test"), (a["state"], a["reason"], a["question"]))
        cid = server.RUNS.store.get(run_id)["chat"]
        self.assertNotIn(cid, json.dumps(self.detail(run_id)) + json.dumps(self.api("GET", "/api/v1/chats")[1]))
        for op in ("send", "permission", "permission_mode", "interrupt", "stop", "delete"):
            self.assertEqual("unknown_chat", self.api("POST", f"/api/v1/chat/{op}", {"chat": cid, "id": ask["id"], "allow": True})[1]["code"])
        for mode in ("bypassPermissions", "dontAsk", None):
            self.assertEqual(400, self.api("POST", f"/api/v1/runs/{run_id}/permission_mode", {"mode": mode})[0])
        self.assertEqual(200, self.api("POST", f"/api/v1/runs/{run_id}/permission_mode", {"mode": "auto"})[0])
        self.until(run_id, lambda r: r["permissionMode"] == "auto")
        self.assertEqual("already_running", self.start()[1]["code"], "the same design isn't started twice")
        self.assertEqual("already_running", self.start(again=True)[1]["code"], "not even on purpose")
        with mock.patch.object(runs, "MAX_ACTIVE", 2):
            self.assertEqual("already_running", self.start()[1]["code"], "also when another build could run")
        other = "2026-02-01-light-mode-design.md"
        self.write("# Light mode\n", other)
        h = self.api("GET", f"/api/v1/specs?folder=buildme&spec={other}")[1]["spec"]["hash"]
        self.assertEqual(200, self.api("POST", "/api/v1/specs/approve", {"folder": "buildme", "spec": other, "hash": h})[0])
        self.assertEqual("busy", self.api("POST", "/api/v1/runs", {"folder": "buildme", "spec": other})[1]["code"],
                         "one build at a time")
        code, r = self.api("POST", f"/api/v1/runs/{run_id}/permission", {"id": ask["id"], "allow": False})
        self.assertEqual((200, []), (code, r["run"]["asks"]))
        self.assertEqual("done", self.over(run_id)["status"])
        self.assertIn("Tests: deny", [e["text"] for e in self.detail(run_id)["events"]])
        self.assertEqual("not_running", self.api("POST", f"/api/v1/runs/{run_id}/permission_mode", {"mode": "auto"})[1]["code"])

    def test_stop_ends_claude_and_keeps_the_worktree(self):
        run_id = self.build("hang")
        r = self.until(run_id, lambda r: r["done"] == 1)
        pid = fake_log()[-1]["pid"]
        self.assertEqual("active", r["group"])
        r = self.api("POST", f"/api/v1/runs/{run_id}/stop", {})[1]["run"]
        self.assertEqual(("stopped", "history", 1), (r["status"], r["group"], r["done"]))
        self.assertFalse(os.path.exists(f"/proc/{pid}/cwd"), "Claude is gone")
        self.assertTrue((PROJECT / r["worktree"]).is_dir())
        self.assertIsNone(self.alert(run_id), "the user knows")

    def test_a_build_that_takes_too_long_is_stopped(self):
        run_id = self.build("hang")
        self.until(run_id, lambda r: r["done"] == 1)
        with mock.patch.object(runs, "TIMEOUT", 0):
            r = self.over(run_id)
        self.assertEqual(("timed_out", "attention"), (r["status"], r["group"]))
        self.assertEqual("needs_you", self.alert(run_id)["state"])

    def test_background_work_is_waited_for(self):
        r = self.over(self.build("background"))
        self.assertEqual(("done", 3), (r["status"], r["done"]))

    def test_after_an_agent_restart_a_live_build_goes_on_and_a_dead_one_is_interrupted(self):
        run_id = self.build("permission")
        ask = self.until(run_id, lambda r: r["asks"])["asks"][0]
        stray = chat.create_chat(chat.RUNS_FOLDER, PROJECT, continue_last=False)
        again = runs.Runs(server.ENV, server.GIT_ENV)  # the agent, started anew
        again.recover()
        self.assertEqual("running", again.store.get(run_id)["status"])
        self.assertFalse((chat.CHATS / stray["id"]).exists(), "a chat no build owns is ended")
        again.answer(run_id, {"id": ask["id"], "allow": True})
        self.assertEqual("done", self.over(run_id)["status"])
        # A real agent has one Runs; this second one's follower would check the next build without its lock.
        end = time.time() + 10
        while again.watching and time.time() < end:
            time.sleep(0.05)
        self.assertFalse(again.watching)

        run_id = self.build("hang")
        self.until(run_id, lambda r: r["done"] == 1)
        d = chat.CHATS / server.RUNS.store.get(run_id)["chat"]
        claude = fake_log()[-1]["pid"]
        with server.RUNS.lock:  # the agent is down while the PC goes down
            for pid in (chat.runner_info(d)["pid"], claude):
                os.kill(pid, 9)
            time.sleep(0.2)
            runs.Runs(server.ENV, server.GIT_ENV).recover()
        r = self.detail(run_id)["run"]
        self.assertEqual(("interrupted", "attention"), (r["status"], r["group"]))
        self.assertEqual("needs_you", self.alert(run_id)["state"])

    def test_a_build_cut_off_before_claude_started_is_interrupted(self):
        self.approve()
        with mock.patch.object(runs.Runs, "_launch"):
            run_id = self.start_direct()
            runs.Runs(server.ENV, server.GIT_ENV).recover()
        self.assertEqual("interrupted", self.detail(run_id)["run"]["status"])

    @staticmethod
    def start_direct():
        return server.RUNS.start(server.folders(), {"folder": "buildme", "spec": SPEC})["run"]["id"]

    def test_says_why_a_build_can_not_start(self):
        self.approve()
        self.trust()
        self.assertEqual("not_trusted", self.start()[1]["code"])
        self.trust(PROJECT)
        shutil.move(PROJECT / ".git", PROJECT / "git.away")
        self.assertEqual("not_git", self.start()[1]["code"])
        git("init", "-q")
        self.assertEqual("no_commits", self.start()[1]["code"])
        shutil.rmtree(PROJECT / ".git")
        shutil.move(PROJECT / "git.away", PROJECT / ".git")
        away = HOME / "away"
        away.mkdir()
        self.addCleanup(shutil.rmtree, away)
        (PROJECT / ".claude").symlink_to(away)
        r = self.over(self.start()[1]["run"]["id"])
        self.assertEqual("failed", r["status"])
        self.assertIn("is a link", r["error"])
        self.assertEqual([], [p for p in away.rglob("*") if p.name != "worktrees"], "nothing was checked out there")

    # ------------------------------------------------------------------ the store

    def test_the_store_is_private_and_bounded(self):
        store = runs.RunStore()
        with mock.patch.object(runs, "KEEP_RUNS", 3), mock.patch.object(runs, "KEEP_EVENTS", 5):
            for i in range(6):
                store.add({"id": f"{i:016x}", "status": "running" if i == 0 else "failed", "created": i})
                store.update(f"{i:016x}", events=[(n, 0, "tool", "x") for n in range(1, 21)])
            store.prune()
        self.assertEqual([5, 4, 3, 0], [int(r["id"], 16) for r in store.runs()], "an active run is never dropped")
        self.assertEqual([16, 17, 18, 19, 20], [e["seq"] for e in store.events(f"{5:016x}", 0)])
        with sqlite3.connect(store.path) as c:
            self.assertEqual(20, c.execute("SELECT count(*) FROM events").fetchone()[0])
        c.close()
        self.assertEqual(0o600, stat.S_IMODE(store.path.stat().st_mode))
        self.assertEqual(0o700, stat.S_IMODE(store.path.parent.stat().st_mode))
        store.path.write_bytes(b"not a database" * 100)
        self.assertEqual((503, "store_failed"), (lambda c, r: (c, r["code"]))(*self.api("GET", "/api/v1/runs")))
        self.assertEqual(200, self.api("GET", "/api/v1/sessions/state")[0], "the other alerts still work")
        store.path.unlink()

    def test_an_older_store_gains_the_push_result_and_pushing_is_on_by_default(self):
        store = runs.RunStore()
        store.path.parent.mkdir(parents=True, exist_ok=True)
        with sqlite3.connect(store.path) as c:  # runs.db as agents before pushing made it
            c.execute("CREATE TABLE runs(id TEXT PRIMARY KEY, folder TEXT, path TEXT, spec TEXT, hash TEXT, title TEXT, "
                      "prompt TEXT, session TEXT, chat TEXT, branch TEXT, worktree TEXT, plan TEXT, base TEXT, status TEXT, "
                      "error TEXT, summary TEXT, created REAL, ended REAL, dismissed INTEGER DEFAULT 0, commits INTEGER, "
                      "done INTEGER DEFAULT 0, total INTEGER DEFAULT 0, steps TEXT DEFAULT '[]', tokens TEXT DEFAULT '{}', "
                      "asks TEXT DEFAULT '[]', background INTEGER DEFAULT 0, turn TEXT DEFAULT 'null', seq INTEGER DEFAULT 0)")
            c.execute("INSERT INTO runs(id, status, created) VALUES('00000000000000aa', 'done', 1)")
        c.close()
        self.assertIsNone(store.get("00000000000000aa")["push"])
        self.assertIsNone(store.get("00000000000000aa")["gitconfig"], "an older run has no settings to trust: not pushed")
        store.update("00000000000000aa", push={"result": "pushed"})
        self.assertEqual({"result": "pushed"}, store.get("00000000000000aa")["push"])
        self.assertTrue(store.push_on("/somewhere"))
        store.set_push("/somewhere", False)
        self.assertFalse(store.push_on("/somewhere"))
        self.assertTrue(store.push_on("/elsewhere"))
        store.set_push("/somewhere", True)
        self.assertTrue(store.push_on("/somewhere"))

    def test_the_agent_advertises_it_and_the_home_chat_knows_how(self):
        import assistant
        self.assertIn("runs", self.api("GET", "/api/v1/info")[1]["features"])
        self.assertIn("docs/specs/YYYY-MM-DD-<topic>-design.md", assistant.home_prompt())
        self.assertIn("Only the user approves", assistant.home_prompt())
        # Questions come before the spec and its plan exist: Home asks them one at a time, the build asks none.
        self.assertIn("one question at a time", assistant.home_prompt())
        self.assertIn("the build that follows asks nothing", assistant.home_prompt())
        self.assertIn("never holds open questions", assistant.home_prompt())
        self.assertIn("Don't ask questions", runs.BRIEF)
        self.assertIn("AskUserQuestion", runs.claude_args("mcp.json"))
        self.assertIn("runs.py", (AGENT / "CLAUDE.md").read_text())


if __name__ == "__main__":
    unittest.main()
