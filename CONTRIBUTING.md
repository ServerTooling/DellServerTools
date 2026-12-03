# Contributing to Dell Server Tools

Thanks for your interest in improving Dell Server Tools. This is a small,
home-lab-focused project: an Android app for managing a Dell iDRAC6 and the
Proxmox VE host on it, the claude-rc agent for Linux PCs, a Go service that
runs ephemeral GitHub Actions runners on Proxmox, and a PC helper for the
legacy iDRAC6 console.

**This repository is public and open source.** Before anything else, read
[No personal data](#no-personal-data): it applies to every contributor,
people and AI coding agents alike.

## Ground rules

- Be respectful. Assume good faith.
- This project is **not affiliated with Dell or Proxmox**. "iDRAC" and
  "PowerEdge" are trademarks of Dell Inc.; "Proxmox" is a trademark of Proxmox
  Server Solutions GmbH.
- By contributing you agree your contribution is licensed under the repository's
  [Apache-2.0 license](LICENSE).

## Ways to help

- **Report a bug or request a feature:** open an issue. For a bug, include the
  app version, your iDRAC/Proxmox version, what you did, and the exact error
  text or task log.
- **Pick up planned work:** the native-feature roadmap is tracked in issue #1
  and its sub-issues.
- **Send a pull request:** see below.

## Project layout

```
android/                      the Android app (Kotlin, Jetpack Compose)
  app/src/main/java/com/lilayam/dellservertools/
    core/        platform-independent logic (unit tested): JNLP parsing,
                 the VT100 terminal emulator, SSH, Proxmox API client and
                 the request/param builders
    core/proxmox/ the Proxmox REST client, models and request builders
    core/idrac/   the iDRAC web client (screen preview)
    ui/          Jetpack Compose screens and view models
  app/src/test/           JVM unit + integration tests
  app/src/sharedTest/     fakes + end-to-end tests shared by JVM (Robolectric)
                          and on-device runs
  app/src/androidTest/    on-device entry point for the shared E2E tests
linux-agent/                  claude-rc agent for Linux PCs (bash + Python stdlib);
                              API.md is its contract with the app
pve-runners/                  ephemeral GitHub Actions runners on Proxmox (Go)
pc-console/                   Windows launcher for the iDRAC6 graphical console
```

`linux-agent/` and `pve-runners/` each have their own `CLAUDE.md` with the
rules for that component; the root `CLAUDE.md` covers the whole repository.

## Building and testing

You need JDK 17 and the Android SDK (platform 35).

```bash
cd android
./gradlew testDebugUnitTest     # unit + integration + E2E (via Robolectric)
./gradlew assembleDebug         # build the debug APK
./gradlew connectedDebugAndroidTest   # E2E on a connected device/emulator
```

`./gradlew` is a bootstrap script that downloads Gradle on first use.

The other components:

```bash
cd linux-agent && python3 -m unittest discover -s tests -t tests
cd pve-runners && go test ./... && go vet ./... && gofmt -l . && scripts/privacy-scan.sh
```

GitHub Actions runs the unit/integration suite — which includes the Compose
end-to-end tests on the JVM via Robolectric — on every push and pull request;
please make sure it is green. The on-device emulator E2E pass is a manual job
(Actions → Android → *Run workflow*), since the GitHub-hosted emulator is
unreliable to boot.

## Tests are required

Every behavioral change needs matching tests. Follow the existing pattern:

- **Pure logic** (parsing, param building, the terminal emulator) → a plain
  **unit test** under `app/src/test/.../core`.
- **Anything that talks to a server** → an **integration test** that runs
  against the in-repo fakes (`FakeProxmox`, `FakeIdracWeb`, the in-process SSH
  server) over real sockets — never a live server.
- **A new screen or flow** → an **end-to-end test** in `app/src/sharedTest`
  driving the Compose UI against a fake. Give interactive widgets a `testTag`
  so tests can find them without depending on layout.

New Proxmox calls should assert the exact API parameters sent (see the existing
create/edit/delete tests for the style).

## Coding style

- Kotlin official style (`kotlin.code.style=official`); 4-space indent, ~120 col.
- Keep platform-independent logic in `core/` so it can be unit tested without
  Android. UI holds no business logic beyond wiring.
- Match the surrounding code's naming and comment density. Comments explain
  *why*, not *what*.
- No new dependencies without a clear reason in the PR description.

## No personal data

Everything here, including the full git history, is public: it is copied,
cached and indexed, and deleting it later doesn't take it back. So nothing
personal or identifying goes into **anything that reaches GitHub**: code,
tests, fixtures, docs, screenshots, logs, commit messages, branch and tag
names, pull request and issue text, review comments and release notes. This
applies equally to AI coding agents working on your behalf; make sure yours
follows the "Public repository" section of [CLAUDE.md](CLAUDE.md).

Never include:

- real IP addresses (LAN, Tailscale, public), hostnames, domains, tailnet or
  MagicDNS names, MAC addresses or serial numbers;
- people's names, usernames or email addresses (commit with your GitHub
  noreply address if you don't want your email public);
- names of private organizations, repositories, projects or customers, for
  example the ones you run the runners for;
- local paths containing your username, or server and storage names from
  your setup;
- passwords, API tokens, pairing codes, private keys, or `viewer.jnlp` files
  (they contain one-time session tokens and are git-ignored).

Use placeholders: `192.0.2.x` (TEST-NET; also `198.51.100.x`,
`203.0.113.x`), `pve.example.org`, `mypc`, `example-org/example-repo`,
`owner@example.com`, `<your idrac ip>`. Describe what happened on your setup in
general terms. `pve-runners/scripts/privacy-scan.sh` catches private IPs,
home-network hostnames, emails and token formats (run it from the repository
root to scan everything), but not names, so read your diff and your commit
messages before pushing.

## Security

- Credentials in the app are optional and, when saved, encrypted with the
  Android Keystore. Don't add code that logs them or weakens that.
- The iDRAC6 needs legacy TLS/SSH algorithms; those are enabled **only** for
  iDRAC connections, never globally. Keep that scoping.
- Found a vulnerability? Please open an issue asking for a private contact
  rather than posting details publicly.

## Pull request checklist

- [ ] The tests of each component you changed pass locally (see above).
- [ ] New/changed behavior has unit, integration, and/or E2E tests.
- [ ] No personal data in code, tests, docs, commit messages or the PR text
      (see [No personal data](#no-personal-data)).
- [ ] Commit messages explain the change; the PR description says what and why.
- [ ] Linked to the relevant issue where one exists.
