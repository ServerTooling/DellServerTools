#!/usr/bin/env python3
"""Tests for tested_tree.py. Run: python3 -m unittest discover -s .github/scripts -p 'test_*.py'"""

import os
import subprocess
import tempfile
import unittest

import tested_tree

REPO = "example-org/example-repo"
FORK = "someone-else/example-repo"
TREE = "a" * 40


def run(run_id, *, head=REPO, head_id=1, repo=REPO, repo_id=1, path=".github/workflows/android.yml",
        event="pull_request"):
    return {
        "id": run_id,
        "html_url": f"https://github.com/{repo}/actions/runs/{run_id}",
        "repository": {"id": repo_id, "full_name": repo},
        "head_repository": {"id": head_id, "full_name": head} if head else None,
        "path": path,
        "event": event,
    }


def artifact(run_id, name=None, expired=False):
    return {"name": name or tested_tree.ARTIFACT_PREFIX + TREE, "expired": expired, "workflow_run": {"id": run_id}}


class FakeApi:
    def __init__(self, artifacts, runs):
        self.artifacts = artifacts
        self.runs = {r["id"]: r for r in runs}
        self.calls = []

    def __call__(self, path, params=None):
        self.calls.append((path, params))
        if path == f"repos/{REPO}/actions/artifacts":
            return {"artifacts": self.artifacts}
        prefix = f"repos/{REPO}/actions/runs/"
        if path.startswith(prefix):
            return self.runs[int(path[len(prefix):])]
        raise AssertionError(path)


class LookupTest(unittest.TestCase):
    def lookup(self, artifacts, runs, tree=TREE):
        return tested_tree.lookup(tree, REPO, FakeApi(artifacts, runs))

    def test_trusted_record_from_this_repository_counts(self):
        for event in ("push", "pull_request", "merge_group", "workflow_dispatch"):
            self.assertEqual(self.lookup([artifact(7)], [run(7, event=event)]),
                             f"https://github.com/{REPO}/actions/runs/7", event)

    def test_branch_pre_build_workflow_counts(self):
        self.assertIsNotNone(self.lookup([artifact(7)], [run(7, event="push",
                                                             path=".github/workflows/android-branch.yml")]))

    def test_asks_for_the_artifact_by_exact_name(self):
        api = FakeApi([], [])
        tested_tree.lookup(TREE, REPO, api)
        self.assertEqual(api.calls[0][1]["name"], "android-tested-" + TREE)

    def test_no_record_means_build(self):
        self.assertIsNone(self.lookup([], []))

    def test_fork_pull_request_record_is_ignored(self):
        # A fork's pull_request run executes the fork's own workflow and could upload a record for any tree.
        self.assertIsNone(self.lookup([artifact(7)], [run(7, head=FORK, head_id=2)]))

    def test_fork_with_same_name_but_different_id_is_ignored(self):
        self.assertIsNone(self.lookup([artifact(7)], [run(7, head_id=2)]))

    def test_deleted_head_repository_is_ignored(self):
        self.assertIsNone(self.lookup([artifact(7)], [run(7, head=None)]))

    def test_other_workflow_is_ignored(self):
        self.assertIsNone(self.lookup([artifact(7)], [run(7, path=".github/workflows/windows.yml")]))

    def test_untrusted_events_are_ignored(self):
        for event in ("pull_request_target", "workflow_run", "issue_comment", None):
            self.assertIsNone(self.lookup([artifact(7)], [run(7, event=event)]), event)

    def test_run_of_another_repository_is_ignored(self):
        self.assertIsNone(self.lookup([artifact(7)], [run(7, repo=FORK, head=FORK)]))

    def test_expired_or_misnamed_artifacts_are_ignored(self):
        self.assertIsNone(self.lookup([artifact(7, expired=True)], [run(7)]))
        self.assertIsNone(self.lookup([artifact(7, name="android-tested-" + "b" * 40)], [run(7)]))

    def test_a_forged_record_does_not_hide_a_real_one(self):
        artifacts = [artifact(8), artifact(7)]
        runs = [run(8, head=FORK, head_id=2), run(7)]
        self.assertEqual(self.lookup(artifacts, runs), f"https://github.com/{REPO}/actions/runs/7")

    def test_mismatched_run_id_is_ignored(self):
        api = FakeApi([artifact(7)], [])
        api.runs[7] = run(9)
        self.assertIsNone(tested_tree.lookup(TREE, REPO, api))

    def test_malformed_tree_is_never_looked_up(self):
        api = FakeApi([artifact(7)], [run(7)])
        for tree in ("", "HEAD", "a" * 39, "A" * 40, TREE + "&name=x"):
            self.assertIsNone(tested_tree.lookup(tree, REPO, api), tree)
        self.assertEqual(api.calls, [])

    def test_sha256_tree_is_accepted(self):
        tree = "c" * 64
        api = FakeApi([artifact(7, name="android-tested-" + tree)], [run(7)])
        self.assertIsNotNone(tested_tree.lookup(tree, REPO, api))


class OpenPrsTest(unittest.TestCase):
    def test_counts_only_pull_requests_from_this_repository_branch(self):
        def fetch(path, params):
            self.assertEqual(path, f"repos/{REPO}/pulls")
            self.assertEqual(params["head"], "example-org:feature")
            self.assertEqual(params["state"], "open")
            return [
                {"head": {"ref": "feature", "repo": {"full_name": REPO}}},
                {"head": {"ref": "feature", "repo": {"full_name": FORK}}},
                {"head": {"ref": "other", "repo": {"full_name": REPO}}},
                {"head": {"ref": "feature", "repo": None}},
            ]
        self.assertEqual(tested_tree.open_prs("feature", REPO, fetch), 1)

    def test_no_pull_requests(self):
        self.assertEqual(tested_tree.open_prs("feature", REPO, lambda path, params: []), 0)


class ChangedTest(unittest.TestCase):
    def test_android_paths(self):
        for path in ("android/app/build.gradle.kts", "linux-agent/rc-web", ".github/workflows/android.yml",
                     ".github/workflows/android-branch.yml", ".github/actions/android-build/action.yml",
                     ".github/scripts/tested_tree.py"):
            self.assertTrue(tested_tree.touches_android([path]), path)

    def test_other_paths(self):
        for path in ("windows/build.gradle.kts", "pve-runners/main.go", "README.md", ".github/workflows/windows.yml",
                     ".github/workflows/android.yml.bak", "pc-console/x.ps1"):
            self.assertFalse(tested_tree.touches_android([path]), path)
        self.assertFalse(tested_tree.touches_android([]))


class ChangedCommandTest(unittest.TestCase):
    """The changed command against a real git repository."""

    def setUp(self):
        self.dir = tempfile.TemporaryDirectory()
        self.cwd = os.getcwd()
        os.chdir(self.dir.name)
        env = {"GIT_AUTHOR_NAME": "t", "GIT_AUTHOR_EMAIL": "t@example.com", "GIT_COMMITTER_NAME": "t",
               "GIT_COMMITTER_EMAIL": "t@example.com"}
        self.git = lambda *a: subprocess.run(["git", *a], check=True, capture_output=True, text=True,
                                             env={**os.environ, **env}).stdout.strip()
        self.git("init", "-q", "-b", "main")
        self.commit("README.md")
        self.base = self.git("rev-parse", "HEAD")

    def tearDown(self):
        os.chdir(self.cwd)
        self.dir.cleanup()

    def commit(self, path):
        os.makedirs(os.path.dirname(path) or ".", exist_ok=True)
        with open(path, "a") as f:
            f.write("x\n")
        self.git("add", path)
        self.git("commit", "-q", "-m", path)
        return self.git("rev-parse", "HEAD")

    def test_docs_only_change_skips(self):
        head = self.commit("docs/notes.md")
        self.assertEqual(tested_tree.main(["", "changed", self.base, head]), 1)

    def test_app_change_builds(self):
        head = self.commit("android/app/x.kt")
        self.assertEqual(tested_tree.main(["", "changed", self.base, head]), 0)

    def test_unknown_commit_builds(self):
        self.assertEqual(tested_tree.main(["", "changed", "0" * 40, self.base]), 0)


if __name__ == "__main__":
    unittest.main()
