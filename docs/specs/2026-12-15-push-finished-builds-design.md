# Push finished builds

## Goal

When a build finishes cleanly, its branch should be on GitHub without the user having to ask. Today every build stops
at a local branch, and the user has to get someone to push it before they can open a pull request. The push must be
done by the build runner's own code, the same way every time, and never by Claude.

## Behaviour

- When a run ends, the runner (`linux-agent/rc-web/runs.py`) decides whether to push. It pushes only when all of these
  hold:
  - the run status is `done`;
  - every step in the run's plan is ticked (`- [x]`);
  - the branch has at least one commit beyond the commit the run started from;
  - the worktree has no uncommitted changes;
  - the project has a remote named `origin`;
  - pushing is switched on for the project (see below).
  Runs that end `failed`, `timed_out`, `interrupted` or `stopped`, or end blocked, are never pushed.
- Before pushing, the runner runs `pve-runners/scripts/privacy-scan.sh` on the files the branch changes (compared with
  the start commit) when the project has that script. If the scan reports anything, the runner does not push and the
  run shows "Not pushed: privacy scan found something" with the scan's output.
- The push is exactly `git push -u origin <run branch>`, run in the run's worktree with the server's existing git
  credentials. It never pushes `main` or any other branch, never force-pushes, and never merges or opens a pull
  request.
- The push happens after Claude's session has ended. Claude stays blocked from `git push`, `git merge` and `gh pr`
  exactly as today, and its prompt keeps saying it must never push.
- A push failure (no network, rejected, no permission) never changes the run's status: it stays `done`. The run
  records the push result separately: `pushed`, `not_pushed` (with the reason) or `push_failed` (with git's error,
  without any credentials in it).
- The run record (the runs table and the run's JSON) gains a push result and, when pushed, the GitHub URL that
  compares the branch for a new pull request, built from `origin`'s URL (SSH or HTTPS forms of github.com). For other
  hosts there is no URL, only "Pushed".
- Builds screen (Android and Windows), on a finished run:
  - pushed: a "Pushed" line and an "Open PR" button that opens the compare URL in the browser;
  - not pushed: the reason, in one line;
  - push failed: the error and a "Push again" button, which repeats the same checks and push;
  - the "nothing is pushed or merged" text under "Build it" changes to say that a finished build's branch is pushed
    to GitHub, and nothing is merged.
- Per-project switch "Push finished builds", stored by the agent with the project's other build settings, on by
  default. When it is off, finished runs show "Not pushed: switched off" and a "Push" button that does the same push
  on demand.

## Out of scope

- Opening pull requests automatically, or any GitHub API use or token. The user opens the PR from the compare link.
- Merging, rebasing or updating branches.
- Letting Claude start builds, or watch them and report back to the assistant (a separate spec).
- Deleting remote branches after merge.

## Tests

- `linux-agent/tests/test_runs.py`, using a temporary bare repo as `origin`:
  - a `done` run with all steps ticked and new commits is pushed, and the bare repo has the branch at the run's commit;
  - `failed`, `timed_out`, `interrupted`, `stopped` and blocked runs are not pushed;
  - a done run with an unticked plan step, no new commits, or uncommitted changes is not pushed, and gives the
    reason;
  - a privacy-scan finding stops the push and is reported;
  - a rejected push leaves the status `done` with `push_failed`, and "Push again" succeeds once the remote accepts;
  - with the switch off nothing is pushed, and the on-demand push works;
  - the compare URL is right for `git@github.com:owner/repo.git` and `https://github.com/owner/repo(.git)`, and
    missing for other hosts;
  - only the run branch is pushed, never with `--force`;
  - Claude's disallowed tools still include `git push`, `git merge` and `gh pr`.
- Android and Windows Builds screen tests with the fake builds backend: the Pushed / Open PR, not-pushed reason,
  Push again and switched-off states each render and call the right endpoint.
