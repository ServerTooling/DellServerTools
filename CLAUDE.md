# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## What this is

A monorepo, one folder per component, each with its own release stream:

- `android/`: an Android app (Kotlin, Jetpack Compose, package `com.lilayam.dellservertools`) for managing a Dell iDRAC6, the Proxmox VE host on it, and Claude Code Remote Control on Linux PCs. Everything runs on the phone; there is no backend.
- `linux-agent/`: the Benchyard Agent (command `benchyard-agent`, still installed as `claude-rc` too) the app talks to on Linux PCs (bash + Python stdlib). It has its own `CLAUDE.md`; `linux-agent/API.md` is the contract with `core/claude/`.
- `pve-runners/`: the Proxmox GitHub runners service (Go, its own module; run `go test ./...` from that folder). It has its own `CLAUDE.md` with its rules (public-repo privacy scan, private repos only, runners off the LAN). The app's GitHub runners screens talk to its web API.
- `windows/`: a Windows desktop app (Kotlin, Compose Desktop; own `CLAUDE.md`) mirroring the Android app. It compiles `android/.../core/` as a shared source root, so core changes affect both builds; run `./gradlew test` from that folder. It also runs on Ubuntu (`desktop/linux/`, per-user install). Releases use tag prefixes `windows-v*` (MSI) and `linux-v*` (tarball), both with `--latest=false`.
- `pc-console/`: a separate Windows PowerShell launcher for Dell's legacy Java iDRAC6 console, unrelated to the Gradle build.

## Public repository: no personal data

This repository is **public and open source** (Apache-2.0). Everything in it, including its full git history,
is readable by anyone and gets copied, cached and indexed. That applies to every contributor, people and AI agents
alike: never put personal or identifying data in **anything that reaches GitHub**: code, tests, fixtures, docs,
screenshots, logs, commit messages, branch and tag names, PR and issue text, review comments and release notes.

Never include:

- real IP addresses (LAN, Tailscale `100.x`, public), hostnames, domains, tailnet or MagicDNS names, MAC addresses
  or serial numbers;
- people's names, usernames, logins or email addresses (commit authorship by the GitHub noreply address is fine);
- names of private organizations, repositories, projects or customers, including ones a runner or the app is used
  with;
- local paths that contain a username, server or storage names from a real setup;
- passwords, API tokens, pairing codes, private keys, `viewer.jnlp` files.

Use placeholders instead: `192.0.2.x` (also `198.51.100.x`, `203.0.113.x`), `pve.example.org`, `mypc`,
`example-org/example-repo`, `owner@example.com`, `~/repos/myproject`. Describe a real incident in general terms
("a private repository's job", "the LAN subnet"). Real details can go in a private chat with the owner, never in the
repository. Before pushing, run `pve-runners/scripts/privacy-scan.sh` (from the repo root it scans every file; its
hits in `android/` and `linux-agent/` today are known false positives such as `git@github.com` and
`10.0.0.0/8`, so read each new hit). If you find personal data already in git history, don't rewrite history:
tell the owner privately.

## Names kept on purpose after the rename to Benchyard

The product is Benchyard (apps) and Benchyard Agent (`linux-agent/`), but identifiers that installed copies depend on
keep their old names: the Android applicationId/package `com.lilayam.dellservertools` and Keystore alias, the Windows
MSI `upgradeUuid` and `%APPDATA%\DellServerTools` (the MSI's `packageName`, which names its Start menu entry and
`Benchyard.exe`, is Benchyard; the Linux build keeps `DellServerTools` for `bin/DellServerTools`), tag prefixes, the
agent's units (`claude-rc-web`, `claude-rc-autostart`), data and config folders (`claude-control`, `claude-rc`), the `X-Requested-With: claude-rc-web`
header, the Loki label `dellservertools-app` and the `dellservertools://` scheme. Release assets are published under
both names (`Benchyard-*` and `DellServerTools-*`, `benchyard-agent-*` and `claude-control-*`) so that updaters of the
earlier name keep working; the Ubuntu desktop build, never released before the rename, is `Benchyard` only.

## Commands

Run from `android/` (needs JDK 17 and Android SDK platform 35; `./gradlew` bootstraps Gradle 8.10.2):

```bash
./gradlew testDebugUnitTest                 # unit + integration + E2E (Robolectric) — what CI gates on
./gradlew testDebugUnitTest -PtestForks=4   # override parallel test JVMs (default: cores/3, clamped 2..10)
./gradlew assembleDebug                     # APK: app/build/outputs/apk/debug/app-debug.apk
./gradlew connectedDebugAndroidTest         # E2E on a device/emulator (manual CI job only)
./gradlew testDebugUnitTest --tests 'com.lilayam.dellservertools.core.proxmox.LxcRequestTest'   # single test class
```

There is no lint task configured. Every push to `main` that touches `android/` is published as a signed GitHub release `v<YYYY.MM.N>` by `.github/workflows/release.yml`, which the in-app updater (`core/update/AppUpdate`, `ui/UpdateViewModel`) installs from via `releases/latest`; signing comes from `RELEASE_*` env vars/secrets, never a committed keystore. Only that workflow may mark a release "latest": other components publish under their own tag prefix (`linux-agent-v*`; `pve-runners-build-*`, `pve-runners-v*`, `pve-runners-template-*`) with `--latest=false`, and their updaters never read `releases/latest`. pve-runners releases and images are signed with the same app keystore (`pve-runners/scripts/sign-release.sh`, public half in `pve-runners/packaging/update-key.pub`), so that key's safety covers both. Every component's releases number themselves `YYYY.MM.N` (`.github/scripts/next-version.sh`: year and month, N restarting at 1 each month per tag prefix); never edit a `VERSION` file for a release, they only name what local builds show.

## Architecture

- `core/` is platform-independent logic that must stay unit-testable without Android: `JnlpParser`, `TerminalEmulator` (VT100), `SshShellSession` (JSch, host-key pinning), `QuickCommands`, `ServerProfile`. UI holds only wiring, no business logic.
- `core/proxmox/`: `ProxmoxClient` (REST API; login/CSRF/ticket renewal/API tokens), `PinnedTls` (trust-on-first-use pinning of self-signed certs), `ProxmoxModels`, and one request/param builder per operation (`LxcRequest`, `VmRequest`, `GuestEdit`, `CloneRequest`). New Proxmox calls get a builder plus tests asserting the exact API params sent.
- `RunnersClient` (pve-runners' API) has two transports: Proxmox credentials on the host, or, for a GitHub runner manager on a
  Linux PC (`ServerType.RUNNER_MANAGER`, its own device with its own pairing, port 8788), requests signed like the Benchyard
  agent's (`RunnersClient.pair`/`signed`, secret stored as `SecretKind.CLAUDE_DEVICE`). The runners screens serve both;
  `FakeRunnerManager` checks the signatures in tests.
- `core/claude/`: memory (`ClaudeMemory`: validation, search, quick-capture drafts; agent feature `memory`) and the estimated
  5-hour/7-day usage gauges (`ClaudeUsage`, `GET /api/v1/usage`, hidden on a 404) sit here too, with their screens in
  `ui/MemoryScreen` and the Control Deck (pages Now, Folders, System: `DeckModel` sorts, groups and searches the folders; which are shown or pinned is saved on the PC through the agent's `folder_prefs`, `FolderPrefs.kt`); text shared to the app (ACTION_SEND, not a viewer.jnlp) is saved as a memory.
  `ClaudeHostClient` (the Benchyard Agent's v1 API on a Linux PC, over Tailscale) and `ClaudeSigner` (HMAC request signing per `linux-agent/API.md`). The pairing secret is a `SecretKind.CLAUDE_DEVICE` in `SecretStore`. "Needs you" alerts (agent feature
  `session_state`): `SessionAlerts` decides what is new, what to alert and the batched "Finished" list for both apps;
  Android polls with WorkManager (`alerts/NeedsYouWorker`, `NeedsYouNotifier`), Windows with tray notifications. A folder has several in-app sessions next to Remote Control (agent feature `sessions`: `ChatTarget`, the sessions
  list of every conversation in the folder with archive (which also stops it on the PC: it asks before stopping Remote
  Control, and names a terminal that still has it open), agent 1.5.0+ "Move to Remote Control" and 1.6.0+ rename
  (written into Claude's transcript as `/rename` does; in a chat both sit in the top bar's ⋮ menu), `SessionList`/
  `SessionsSheet`; chats opened on a conversation from elsewhere show its earlier turns as `history` events); with an older agent the card
  keeps the either/or mode switch. In-app chats have a permission mode picker with only the agent's four modes (Manual `default`, Accept edits, Plan, Auto, as in the Claude app); never offer `bypassPermissions`/`dontAsk` (anything that skips permission checks), a model or an effort control: the Claude app owns those.
- `core/claude/ClaudeAssistant`: the Home assistant and quick questions (agent features `assistant`, `quick_question`):
  ordinary in-app chats in the agent's reserved folders `.assistant` and `.quick`, plus the read-only connections view.
  `ClaudeBuilds` (agent feature `runs`) is the Builds screen's shared logic: specs shown as plain text section by section,
  approved by hash, and built only from the user's tap. The agent (never Claude) pushes a cleanly finished build's
  branch; the screen shows the push result with Open PR / Push again and the project's "Push finished builds" switch.
- `core/idrac/IdracWebClient`: fetches the iDRAC web console preview image. Other iDRAC functions (racadm, power, SOL `console com2`) go over SSH.
- `ui/theme/`: the one app look ("Blueprint soft", light and dark from the phone setting): `AppTheme`, the `Blueprint` extra colours (states, grid, card), bundled Space Grotesk and IBM Plex Mono (`res/font`, licences in `android/third_party/fonts`), and drop-in `Button`/`OutlinedButton`/`FilledTonalButton`/`Card` that screens import instead of the material3 ones (Material 3 ignores theme shapes for buttons). Take colours from the theme, never hard-coded.
- `ui/`: Compose screens, with `ViewModel`s (`ServersViewModel`, `ProxmoxViewModel`, `TerminalViewModel`, `IdracScreenViewModel`); `Stores.kt` holds persistence (credentials encrypted with Android Keystore); `App.kt` is the navigation root.
- The iDRAC6 needs legacy SSH/TLS algorithms (SHA-1 KEX, `ssh-rsa`/`ssh-dss`, CBC). These are enabled **only** for iDRAC connections, never globally; keep that scoping.

## Testing layout (non-obvious)

- `src/test` — JVM unit tests (`core/`) and integration tests (`integration/`) that run against in-repo fakes over real sockets: `FakeProxmox` (HTTPS via MockWebServer), `FakeIdracWeb`, `FakeClaudeHost` (the Benchyard Agent, checking signatures itself), and an in-process Apache SSHD that speaks only iDRAC6-legacy algorithms. Never test against a live server.
- `src/sharedTest` — fakes (`testing/`) and Compose E2E tests (`e2e/`). This dir is added as a source root to **both** `test` (run under Robolectric, JUnit 4 via vintage engine) and `androidTest` (on device), so code there must work in both. `FakeAndroidKeyStore` stands in for the Keystore on the JVM.
- Unit tests use JUnit 5 (`useJUnitPlatform`); `forkEvery = 1` gives each test class its own JVM because Robolectric UI tests leak state.
- Give interactive widgets a `testTag` so E2E tests don't depend on layout.
- In-app Claude chats: `FakeClaudeHost` plays the agent with a scripted Claude (`FakeClaudeChats`); `ClaudeChatContractTest`
  and `FakeVoiceAudioTest` run the real `linux-agent` (`linux-agent/tests/contract_agent.py`, needs python3) with
  `fake_claude.py`. `FakeVoiceAudioTest` speaks and listens with real synthesized audio (espeak-ng + Vosk via
  `android/tools/fake-voice/setup.sh`, then `FAKE_VOICE_MODEL=<printed path>`); it skips without it. Speak mode's
  logic is tested with `ScriptedSpeech`, never the phone's mic. No test ever needs an Anthropic account.
- Every behavioral change needs matching tests (unit for pure logic, integration for anything talking to a server, E2E for new screens/flows).

## Conventions

- Kotlin official style, 4-space indent, ~120 cols; comments explain why, not what. No new dependencies without justification.
- No personal data anywhere, commit messages and PR text included (see "Public repository" above). `viewer.jnlp`
  files are git-ignored; they hold one-time tokens.
- Don't log credentials or weaken Keystore storage.
- Never require admin rights: no `sudo` in scripts, skills or instructions. The exceptions are the installers of
  services that need a one-time root step on their machine: `pve-runners/install.sh` (Proxmox host) and
  `pve-runners/gh-runner-manager-setup.sh` (creates the runner user and its firewall rule on a Linux PC); nothing
  runs as root after them. Tools and test dependencies install under
  the home folder (e.g. JDK in `~/.local/share/jdk-17`, the emulator via the SDK's `sdkmanager`, `apt-get download` +
  `dpkg -x` into a prefix, static binaries), idempotently and checksum-verified.
- Git worktrees go inside the repo at `.claude/worktrees/<name>` (git-ignored), never as sibling folders: the linux-agent
  lists every folder in `~/repos` as a project. `.claude/skills/e2e-local/` runs the local end-to-end checks.
