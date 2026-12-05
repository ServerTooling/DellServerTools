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
| TerminalScreen + quick commands | done (`TerminalScreen`, with Paste script (`PasteScriptDialog`, load from a file) and the key bar (`TerminalKeyBar`)) |
| IdracScreenScreen (console preview) | done (`IdracPreviewScreen`); auto-refresh missing |
| JNLP import | done (`JnlpImport`, "Import .jnlp" on the profiles screen, `FilePicker`) |
| ProxmoxScreens / ProxmoxViewModel | partial (storage detail/upload/download/volumes/prune/add-edit in `node/StorageActions.kt`; Restore from a backup volume missing): login, TLS pinning, nodes/guests, start/shutdown/reboot/stop |
| GuestActions, Create CT/VM, Edit guest, VmHardwareSections, Clone, Restore | missing (core builders already compile in this module) |
| Backup jobs, Firewall, Graphs, Node disks/certificates, Node system, Permissions, Storage (+ prune, add/edit), node/guest shell, VNC | done (`desktop/node/`, opened from the Proxmox screen via `NodeToolsBar`/`GuestToolButtons`; shared server calls in `NodeWorkbench`); storage volume "Restore..." button waits for the Restore screen |
| ProxmoxShellScreen / GuestShell, VncScreen | done (`node/ProxmoxShellScreen`, `node/VncScreen`; mouse and keyboard act on the VM directly) |
| ClaudeHostScreen / chat | missing (core/claude compiles here; CLAUDE_DEVICE secret kind exists; no permission/model/effort controls) |
| RunnersScreen | missing (core `RunnersClient` compiles here) |
| WebScreen | done differently: `ExternalLinks` opens http(s) pages (the profile's console page) in the default browser; no embedded browser/JCEF (not worth ~100 MB) |
| Updater (UpdateViewModel) | done: `WindowsUpdate` + `UpdateController` + banner; lists releases, keeps only `windows-v*`, verifies the MSI's SHA-256, runs msiexec; MSI not Authenticode-signed yet. Workflow: `.github/workflows/windows-release.yml` (untested on a real runner) |
| pc-console (legacy Java console) | linked: iDRAC card has a "Java console help" button opening `pc-console/` on GitHub; launching the script from the app is not done |
