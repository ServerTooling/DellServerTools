# Plan: push finished builds

Spec: `docs/specs/2026-12-15-push-finished-builds-design.md`.

Readings taken (the simplest reading of the spec):

- "Ends blocked" is a run Claude left with steps unticked or an open permission question: those already end `failed`
  or `stopped`/`timed_out`, so only `done` runs are ever considered.
- The push result lives in a new `push` column of the runs table and is the run JSON's `push`:
  `{"result": "pushed"|"not_pushed"|"push_failed", "reason": <code>|null, "message": "<one line>", "detail": <scan
  output or git error>|null, "url": <compare URL>|null}`, or null for runs that were never up for a push.
  Reasons: `switched_off`, `unticked`, `no_commits`, `uncommitted`, `no_origin`, `privacy_scan`.
- The project's build settings are a new `projects` table in runs.db keyed by the project path (as approvals are).
  The switch is read as `push` on every spec, and set with `POST /api/v1/specs/settings {"folder", "push"}`.
  The Builds screen shows it on a spec, next to "Build it".
- `POST /api/v1/runs/<id>/push` is both "Push again" and the switched-off "Push": the same checks and push, minus the
  switch (the tap is the user's say-so); only for a `done` run (409 `not_done` otherwise).
- The privacy scan used is the one in the user's checkout (the project folder), not the branch's copy, so the branch
  under scan can't weaken it; it scans the worktree's files changed since the start commit (deleted ones left out).
- The push runs inside `_end` before the status is written, so a client that stops polling at `done` sees the result;
  git gets 120 s for it. Credentials in git's error (`scheme://user:token@host`) are replaced by `***`.
- Old agents send no `push` on runs and specs: the app then shows nothing about pushing and the old "Build it" text.

Steps:

- [x] Save the spec and this plan
- [x] Agent: compare URL from origin's URL (unit tests for SSH, HTTPS with and without .git, other hosts), credential scrubbing
- [x] Agent: `push` column (with migration for an existing runs.db) and the `projects` table with the push switch, default on
- [x] Agent: test with a bare `origin` that a done build is pushed (branch at the run's commit, `-u origin <branch>` only, never `--force`, other branches untouched) and failing runs are not; implement the checks and push in `_end`
- [ ] Agent: tests and code for not-pushed reasons (unticked step, no new commits, uncommitted changes, no origin) and the privacy-scan finding with its output (fake Claude words `dirty`, `leak`)
- [ ] Agent: test and code for a rejected push (`push_failed`, status stays `done`) and `POST runs/<id>/push` succeeding once the remote accepts
- [ ] Agent: test and code for the switch (`push` on specs, `POST specs/settings`), switched off → "Not pushed: switched off", on-demand push works
- [ ] Agent: Claude's disallowed tools still include `git push`, `git merge`, `gh pr`; prompt still says never push (test)
- [ ] Agent docs: API.md "Specs and runs" (push result, `runs/<id>/push`, `specs/settings`, spec `push`), linux-agent CLAUDE.md, Home prompt if it mentions never pushing
- [ ] App core: `ClaudeRun.push`, `ClaudeSpec.push`, client calls `pushRun` and `setPushSetting`, `ClaudeBuilds.push()` and `setPush()`, JSON parsing unit tests
- [ ] Fake builds backend (`FakeAgentBuilds`): push results, `runs/<id>/push`, `specs/settings`
- [ ] Android Builds screen: Pushed + Open PR, not-pushed reason, Push again, switched-off Push, the switch, the new "Build it" text; E2E tests
- [ ] Windows Builds screen: the same, with `BuildsUiTest` tests
- [ ] Run the agent's full checks: `python3 -m unittest discover -s tests -t tests` and `bash -n` from `linux-agent/`
- [ ] Run Android `./gradlew testDebugUnitTest` from `android/`
- [ ] Run Windows `./gradlew test` from `windows/`
- [ ] Run `pve-runners/scripts/privacy-scan.sh` over the changed files
