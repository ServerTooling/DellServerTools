#!/usr/bin/env python3
"""Decides whether the Android build may be skipped because the exact same code already passed.

A passing build uploads an artifact named android-tested-<tree>, where <tree> is `git rev-parse HEAD^{tree}` of the
checkout it tested. Artifacts are repository-wide (unlike actions/cache, which is scoped to a branch), so a record
made by a branch push is visible to the pull request run and to the merge queue's gh-readonly-queue ref.

Trust: pull_request runs from forks also run in this repository and can upload artifacts under any name, with a
workflow file the fork edited. A record counts only when the run that made it came from this repository itself
(head repository == repository, so never a fork), from one of the Android workflow files, on an event a fork cannot
trigger here with its own head repository. Anything that fails, or looks odd, means "not tested": the build runs.

Usage (GITHUB_TOKEN, GITHUB_REPOSITORY and optionally GITHUB_API_URL from the environment):
  tested_tree.py lookup <tree>          prints the run URL and exits 0 if a trusted record exists, else exits 1
  tested_tree.py open-prs <branch>      prints the number of open pull requests from that branch of this repository
  tested_tree.py changed <base> <head>  exits 0 if base...head touches what the Android build tests, else 1
"""

import json
import os
import re
import subprocess
import sys
import urllib.parse
import urllib.request

ARTIFACT_PREFIX = "android-tested-"
TRUSTED_WORKFLOWS = {".github/workflows/android.yml", ".github/workflows/android-branch.yml"}
TRUSTED_EVENTS = {"push", "pull_request", "merge_group", "workflow_dispatch"}
# What the Android build tests: the app, the real agent its contract tests run, and the build definition itself.
ANDROID_PATHS = re.compile(
    r"^(android/|linux-agent/|\.github/workflows/android(-branch)?\.yml$|\.github/actions/android-build/"
    r"|\.github/scripts/tested_tree\.py$)"
)
TREE = re.compile(r"^[0-9a-f]{40}([0-9a-f]{24})?$")


def github_fetch(path, params=None):
    api = os.environ.get("GITHUB_API_URL", "https://api.github.com")
    url = f"{api}/{path}"
    if params:
        url += "?" + urllib.parse.urlencode(params)
    request = urllib.request.Request(url, headers={
        "Accept": "application/vnd.github+json",
        "Authorization": f"Bearer {os.environ['GITHUB_TOKEN']}",
        "X-GitHub-Api-Version": "2022-11-28",
    })
    with urllib.request.urlopen(request, timeout=30) as response:
        return json.load(response)


def trusted_run(run, repo):
    """True only for a run of this repository's own code: no fork, an Android workflow, a known event."""
    repository = run.get("repository") or {}
    head = run.get("head_repository") or {}
    if repository.get("full_name") != repo or head.get("full_name") != repo:
        return False
    if repository.get("id") is None or head.get("id") != repository.get("id"):
        return False
    if (run.get("path") or "").split("@")[0] not in TRUSTED_WORKFLOWS:
        return False
    return run.get("event") in TRUSTED_EVENTS


def lookup(tree, repo, fetch):
    """Returns the URL of a trusted run that recorded this tree as tested, or None."""
    if not TREE.match(tree):
        return None
    name = ARTIFACT_PREFIX + tree
    listing = fetch(f"repos/{repo}/actions/artifacts", {"name": name, "per_page": 100})
    for artifact in listing.get("artifacts", []):
        if artifact.get("name") != name or artifact.get("expired"):
            continue
        # The listing's own workflow_run summary is only a hint; the run itself is what gets checked.
        run_id = (artifact.get("workflow_run") or {}).get("id")
        if not isinstance(run_id, int):
            continue
        run = fetch(f"repos/{repo}/actions/runs/{run_id}")
        if run.get("id") == run_id and trusted_run(run, repo):
            return run.get("html_url") or str(run_id)
    return None


def open_prs(branch, repo, fetch):
    owner = repo.split("/")[0]
    pulls = fetch(f"repos/{repo}/pulls", {"state": "open", "head": f"{owner}:{branch}", "per_page": 100})
    return sum(1 for pr in pulls if ((pr.get("head") or {}).get("repo") or {}).get("full_name") == repo
               and (pr.get("head") or {}).get("ref") == branch)


def touches_android(paths):
    return any(ANDROID_PATHS.match(p) for p in paths)


def main(argv):
    command = argv[1] if len(argv) > 1 else ""
    if command == "changed" and len(argv) == 4:
        diff = subprocess.run(["git", "diff", "--name-only", f"{argv[2]}...{argv[3]}"], capture_output=True, text=True)
        if diff.returncode != 0:  # No usable diff: assume it does, so the build runs.
            print(f"git diff failed, building: {diff.stderr.strip()}", file=sys.stderr)
            return 0
        return 0 if touches_android(diff.stdout.splitlines()) else 1
    repo = os.environ.get("GITHUB_REPOSITORY", "")
    if command == "lookup" and len(argv) == 3:
        try:
            url = lookup(argv[2], repo, github_fetch)
        except Exception as e:  # Any doubt means build.
            print(f"lookup failed, building: {e}", file=sys.stderr)
            return 1
        if url:
            print(url)
            return 0
        return 1
    if command == "open-prs" and len(argv) == 3:
        print(open_prs(argv[2], repo, github_fetch))
        return 0
    print(__doc__, file=sys.stderr)
    return 2


if __name__ == "__main__":
    sys.exit(main(sys.argv))
