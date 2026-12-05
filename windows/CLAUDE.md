# CLAUDE.md (windows/)

Windows desktop app: Kotlin + Compose Desktop (JVM), packaged with `compose.desktop` nativeDistributions. Read the
root `CLAUDE.md` first; its rules (no real IPs/secrets, `192.0.2.x`, legacy iDRAC algorithms only for iDRAC
connections, tests for every behavior, no new dependencies without justification) apply here.

- Build/test from `windows/`: `./gradlew test`, `./gradlew run`, `./gradlew packageMsi` (Windows only).
- `core/` is shared with Android by source directory, not copied: never edit core for desktop needs; work around it
  in `desktop/`. Do not add Android-only code to core. Exclude `core/update/` (see build file).
- `desktop/` holds controllers (`TerminalController`, `ProxmoxController`, ... plain classes on a `CoroutineScope`,
  testable without UI) and Compose screens. Screens hold wiring only; give widgets a `testTag`.
- Controllers' scopes must use real threads (`rememberControllerScope`), never `rememberCoroutineScope`, or Compose
  UI tests never go idle.
- Secrets: `SecretStore` + `SecretProtector` (DPAPI on Windows). Never plaintext, never logged.
- Tests run headless on Linux: JUnit 5 with kotlin.test, Compose UI via `runComposeUiTest`, fakes from the Android
  tree (copied by `syncSharedTests`). Never hit a live server.
- Release stream: tag prefix `windows-v*` with `--latest=false`; only the Android workflow may mark "latest".

## Parity checklist (Android screen -> desktop)

| Android | Desktop |
|---|---|
| HomeScreen (profiles list/add/edit/delete) | done (`ProfilesScreen`, `ProfileEditScreen`) |
| TerminalScreen + quick commands | done (`TerminalScreen`); paste-script/upload and on-screen key bar missing |
| IdracScreenScreen (console preview) | done (`IdracPreviewScreen`); auto-refresh missing |
| JNLP import | missing |
| ProxmoxScreens / ProxmoxViewModel | partial: login, TLS pinning, nodes/guests, start/shutdown/reboot/stop; guest detail via `desktop/guests/` (below) |
| Guest detail + GuestActions, Create CT/VM, Edit guest, VmHardwareSections, Clone, Restore | done in `desktop/guests/` (`GuestsHost` + `GuestsController`, reached from the Proxmox screen's Details/New CT/New VM/Restore buttons); guest Shell/Console/Firewall/Graphs buttons and the unlock-via-host-shell run are hooks only (`GuestEnv.openShell`), pending those screens |
| Backup jobs, Firewall, Graphs, Node disks/system, Permissions, Storage | missing (core builders already compile in this module) |
| ProxmoxShellScreen / GuestShell, VncScreen | missing (core/vnc and core/proxmox TermProxy/VncProxy are shared) |
| ClaudeHostScreen / chat | done (`desktop/claude/`): pairing (`LinuxPcEditScreen`, secret only in `SecretStore` as CLAUDE_DEVICE), Control Deck (folders, start/stop/restart/log/keys/autostart, terminal feed, host health, folder disk use + worktrees, clone/new folder, agent update), legacy RC/in-app mode switch, sessions (list/archive/rename/move to Remote Control), typed chat (permissions, reactions, attachments, downloads, new session, take over). Not ported: speak mode (phone-only), the per-chat permission-mode picker (the Claude app owns permission mode/model/effort) |
| RunnersScreen | done (`desktop/runners/`): overview, actions (args, confirm, live output), settings (all field kinds, secrets, new pool, save/undo), add org/account in the browser; reached from the Proxmox screen's Runners button |
| WebScreen | done differently: `ExternalLinks` opens http(s) pages (the profile's console page) in the default browser; no embedded browser/JCEF (not worth ~100 MB) |
| Updater (UpdateViewModel) | done: `WindowsUpdate` + `UpdateController` + banner; lists releases, keeps only `windows-v*`, verifies the MSI's SHA-256, runs msiexec; MSI not Authenticode-signed yet. Workflow: `.github/workflows/windows-release.yml` (untested on a real runner) |
| pc-console (legacy Java console) | linked: iDRAC card has a "Java console help" button opening `pc-console/` on GitHub; launching the script from the app is not done |
