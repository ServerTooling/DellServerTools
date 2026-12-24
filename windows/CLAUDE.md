# CLAUDE.md (windows/)

Desktop app for Windows and Ubuntu: Kotlin + Compose Desktop (JVM), packaged with `compose.desktop` nativeDistributions. Read the
root `CLAUDE.md` first; its rules (no real IPs/secrets, `192.0.2.x`, legacy iDRAC algorithms only for iDRAC
connections, tests for every behavior, no new dependencies without justification) apply here.

- Build/test from `windows/`: `./gradlew test`, `./gradlew run`, `./gradlew packageMsi` (Windows only), `./gradlew linuxTarball` (Linux release, `build/linux/`).
- `core/` is shared with Android by source directory, not copied: never edit core for desktop needs; work around it
  in `desktop/`. Do not add Android-only code to core. Exclude `core/update/` (see build file).
- `desktop/` holds controllers (`TerminalController`, `ProxmoxController`, ... plain classes on a `CoroutineScope`,
  testable without UI) and Compose screens. Screens hold wiring only; give widgets a `testTag`.
- Controllers' scopes must use real threads (`rememberControllerScope`), never `rememberCoroutineScope`, or Compose
  UI tests never go idle.
- Secrets: `SecretStore` + `SecretProtector` (DPAPI on Windows; on an installed Linux copy an AES key kept in the
  login keyring through libsecret, `KeyringProtector`/`LibsecretKeyring`, with a key file only when there is no
  keyring; tests and `./gradlew run` never touch the keyring). Never plaintext, never logged.
- Tests run headless on Linux: JUnit 5 with kotlin.test, Compose UI via `runComposeUiTest`, fakes from the Android
  tree (copied by `syncSharedTests`). Never hit a live server.
- Release streams: tag prefixes `windows-v*` and `linux-v*`, both `--latest=false`; only the Android workflow may
  mark "latest". Pick behaviour by OS only at the edges (`Services`, `Main.kt`, controller defaults) with
  `LinuxInstall.isLinux`/`installedLauncher()`, and keep each OS's code callable from tests on Linux.

## Ubuntu (`desktop/linux/`, `voice/LinuxSpeech.kt`, `update/LinuxUpdate.kt`)

Per-user install, no root: `~/.local/share/dellservertools/app/<version>` with a `current` symlink and the launcher
`current/bin/DellServerTools` (`packaging/linux/install.sh`). An installed copy adds the menu entry and the Thunar
"Send To" and Nautilus "Scripts" entries (`--remember <files>`, the stand-in for Explorer's Send to). Windows ->
Linux: DPAPI -> libsecret keyring; MSI + msiexec -> verified tarball, unpacked beside the running version, `current`
switched atomically, restart via `setsid`; System.Speech -> `arecord` + `Endpointer` + whisper.cpp's `whisper-cli`
(apt package `whisper.cpp`, model `ggml-base.en` downloaded once and checked against a pinned SHA-256) and
`spd-say`; Task Scheduler -> one systemd user timer (`SystemdWake`, `Persistent=true`); tray notifications ->
`notify-send` with an Open action (GNOME shows no AWT tray notifications, and usually no tray icon either).

## Parity checklist (Android screen -> desktop)

| Android | Desktop |
|---|---|
| HomeScreen (profiles list/add/edit/delete, Hide/Show into a collapsed Hidden section) | done (`ProfilesScreen`, `ProfileEditScreen`; `Services.setHidden`) |
| TerminalScreen + quick commands | done (`TerminalScreen`, with Paste script (`PasteScriptDialog`, load from a file) and the key bar (`TerminalKeyBar`)) |
| IdracScreenScreen (console preview) | done (`IdracPreviewScreen`, with Android's "Auto" refresh every 3 s, on by default, paused while a certificate question is open) |
| JNLP import | done (`JnlpImport`, "Import .jnlp" on the profiles screen, `FilePicker`) |
| ProxmoxScreens / ProxmoxViewModel | done: login, TLS pinning (and certificate reconnect), nodes, guest cards (power actions + Details), node tools bar (`NodeToolsBar`, incl. Add storage), storage rows (open the storage screen), New CT/New VM/Restore, Host shell, Runners |
| Guest detail + GuestActions, Create CT/VM, Edit guest, VmHardwareSections, Clone, Restore | done in `desktop/guests/` (`GuestsHost` + `GuestsController`, reached from the Proxmox screen's Details/New CT/New VM/Restore buttons). The detail's Shell (`pct enter`) and the Unlock... confirmation run their command in the SSH terminal (`Screen.Terminal.initialCommand`, as Android's `openShell`); Console (termproxy shell for CTs, VNC for VMs), Firewall and Graphs open the node tools over the detail |
| Backup jobs, Firewall, Graphs, Node disks/certificates, Node system, Permissions, Storage (+ prune, add/edit) | done (`desktop/node/`, opened from the Proxmox screen via `NodeToolsBar` and from the guest detail; shared server calls in `NodeWorkbench`). Storage volume "Restore..." leads to the guests' `RestoreScreen`; Updates "Upgrade in shell" runs `apt-get dist-upgrade` in the SSH terminal |
| ProxmoxShellScreen / GuestShell, VncScreen | done (`node/ProxmoxShellScreen`, `node/VncScreen`; mouse and keyboard act on the VM directly) |
| ClaudeHostScreen / chat | done (`desktop/claude/`): pairing (`LinuxPcEditScreen`, secret only in `SecretStore` as CLAUDE_DEVICE), Control Deck in three pages with a side menu (Now: Needs you, finished, Running, Favourites, Home; Folders: My folders / Hidden with search, Show/Hide/pin saved on the PC via `folder_prefs`; System: host health, usage, Memory, Search, Builds, Connections, agent update; an opened folder has start/stop/restart/log/keys/autostart, terminal feed, disk use + worktrees; clone/new folder, API-key warning). Shared logic is `core/claude/DeckModel` + `FolderPrefs`; the helpers `DeckTest` drive it in tests, Claude alerts as tray notifications while the app runs (`NeedsYouPoller`, `Main.kt`), legacy RC/in-app mode switch, sessions (list/archive/rename/move to Remote Control), typed chat (permissions, reactions, attachments, downloads, new session, take over), the per-chat permission-mode picker (the four agent modes only, as on Android), and speak mode (`SpeakPanel`, Speak buttons on a folder, a favourite and Home; the shared `core/voice` `VoiceController` with `desktop/voice/WindowsSpeech`: Windows dictation and voice through System.Speech in a helper that Windows PowerShell compiles from `resources/speech/DstSpeech.cs`; the space bar works as the mic; tests use `ScriptedSpeech`, never a microphone) |
| MemoryScreen, UsageCard, Remember this (Claude host) | done (`desktop/claude/MemoryScreen.kt`, `MemoryController`; Memory row and usage gauges on the Control Deck's System page, shown only when the agent has `memory` / `/api/v1/usage`). The share target is done differently (`desktop/share/`): Explorer's "Send to > Claude memory" (`SendToShortcut`, in the user's own SendTo folder), the tray's "Remember clipboard text" and `--remember <files>` open `MemoryShareScreen`; one copy runs (`ShareInbox` lock), a second start hands its text over through the `inbox` folder |
| HomeCard, ConnectionsDialog (Home assistant, quick question) | done (`desktop/claude/HomeCard.kt`; shared `core/claude/ClaudeAssistant`, shown only when the agent has `assistant` / `quick_question`). Home has Speak too |
| BuildsScreen (specs to approve, builds) | done (`desktop/claude/BuildsScreen.kt`; shared `core/claude/ClaudeBuilds`, shown only when the agent has `runs`), with a build's four permission modes: nobody is in the Claude app to pick one for it, and a finished build's push (Pushed / Open PR, why not, Push again, the project's "Push finished builds" switch) |
| RunnersScreen | done (`desktop/runners/`): overview, actions (args, confirm, live output), settings (all field kinds, secrets, new pool, save/undo), add org/account in the browser; reached from the Proxmox screen's Runners button |
| WebScreen | done differently: `ExternalLinks` opens http(s) pages (the profile's console page) in the default browser; no embedded browser/JCEF (not worth ~100 MB) |
| Updater (UpdateViewModel) | done: `WindowsUpdate` + `UpdateController`; checks at start and every 6 h while in the tray (tray notification for a new version), "Version x / Check for updates" on the Servers screen and in the tray menu, banner with Update/Later; lists releases, keeps only `windows-v*`, verifies the MSI's SHA-256, then installs quietly: the app exits, a hidden PowerShell waits for it, runs `msiexec /qn` (per-user MSI, no admin) with a log, writes the exit code to `last-install.txt` and restarts the app, which reports the result. MSI not Authenticode-signed yet. Workflow: `.github/workflows/windows-release.yml` (untested on a real runner) |
| pc-console (legacy Java console) | linked: iDRAC card has a "Java console help" button opening `pc-console/` on GitHub; launching the script from the app is not done |
| SearchScreen (Claude host) | done (`desktop/claude/SearchScreen.kt`, `SearchController`; a row on the System page, shown only when the agent has `search`); a chat hit opens that conversation, a note opens in Memory |
| RemindersScreen, alarms | done differently (`desktop/reminders/`, `ReminderController`): stored in `reminders.json` in the data folder, announced by tray notifications while the app runs; ones that came due while it was closed are announced once at the next start and listed in a "missed while closed" notice until dismissed. A closed app is started for the next reminder by one Task Scheduler task for the user (`TaskSchedulerWake`, `--reminder-wake`, no admin rights; it starts minimized and the reminder counts as on time) |
| LogsScreen, LogShipWorker (Grafana Loki) | done (`desktop/logs/`): `DesktopLogs` spools the shared `AppLog` (errors shown, crashes, background checks) and sends while the app runs (every 15 minutes, a minute after an error); `LogsController` hands the settings to every paired Linux PC; the runner manager settings have "Use the app's Logs settings"; token only in `SecretStore` |
| Runner-failure alerts | done (`desktop/runners/RunnerFailurePoller`): tray notification while the app runs; hosts are watched once the Runners screen has read their status |
