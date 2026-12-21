# Dell Server Tools for Windows and Ubuntu

A Windows desktop app (Kotlin + Compose Multiplatform for Desktop) that mirrors the Android app in `../android/`:
manage a Dell iDRAC6 and the Proxmox VE host on it from a PC. Everything runs locally, there is no backend.

Status: foundation. See "Parity" for what exists and what is still to port.

## Build and run

Needs JDK 17. `./gradlew` bootstraps Gradle 8.10.2.

```bash
./gradlew run            # start the app
./gradlew test           # unit + integration + Compose UI tests (headless, runs on Linux/macOS/Windows)
./gradlew packageMsi     # Windows installer: build/compose/binaries/main/msi/
./gradlew packageExe     # Windows .exe installer
./gradlew linuxTarball   # Ubuntu release: build/linux/DellServerTools-linux-<version>.tar.gz
```

`packageMsi`/`packageExe` must run on Windows (jpackage needs the WiX Toolset 3.x on the PATH, which a
`windows-latest` runner has); they cannot be cross-built on Linux. `./gradlew packageDeb` works on Linux as a
packaging smoke test.

## How the shared code works

`../android/app/src/main/java/com/lilayam/dellservertools/core/` is platform-independent (the only "Android"
thing it uses is `org.json`, which is a normal dependency here). `build.gradle.kts` compiles that directory
into this module as an extra source root, so there is one copy and the Android build is untouched.
`core/update/` is excluded (the Android updater reads `releases/latest`).

The Android app's own `core/` unit tests, the Proxmox/iDRAC/SSH integration tests and their fakes
(`FakeProxmox`, `FakeIdracWeb`, an in-process iDRAC6-style SSHD) are copied into `build/shared-android-tests`
by the `syncSharedTests` task and run by `./gradlew test` too.

## Data and secrets

Files live in `%APPDATA%\DellServerTools\` (`profiles.json`, `trust.json` with pinned TLS/SSH fingerprints,
`secrets.json`). Passwords and API token secrets are protected with Windows DPAPI (`CryptProtectData`, via
`jna-platform`): only the same Windows user can decrypt them. On non-Windows development hosts a clearly weaker
AES key file is used instead (`FileKeyProtector`). An installed Ubuntu copy keeps its files in
`~/.config/DellServerTools/` and the AES key for them in the login keyring (libsecret, unlocked with your login). Secrets are never logged.

## Ubuntu

`linuxTarball` packs the app image (with its own Java runtime) and `packaging/linux/install.sh`, which installs per
user into `~/.local/share/dellservertools` (no sudo). The app then updates itself from `linux-v*` releases. Speak
mode uses `arecord`, whisper.cpp (`sudo apt install whisper.cpp`; the app downloads the `ggml-base.en` model once)
and Speech Dispatcher (`spd-say`); notifications go through `notify-send`, reminders start a closed app through a
systemd user timer.

The iDRAC6's legacy SSH algorithms are enabled for iDRAC profiles only (`SshShellSession(legacyAlgorithms = ...)`).

## Parity with the Android app

See the checklist in `CLAUDE.md`. The app has the Android app's features: server profiles and the SSH terminal,
Proxmox, GitHub runners and the runner manager, the Claude Control Deck with chat and speak mode (Windows speech),
Memory and Search, reminders, and logs to Grafana Loki. Where Windows works differently: "Send to > Claude memory"
and the tray's "Remember clipboard text" stand in for the share sheet, Task Scheduler starts the closed app for a
reminder, and web pages open in your browser instead of inside the app.

For the graphical iDRAC console (the legacy Java viewer) on Windows use `../pc-console/`, which is a
separate PowerShell launcher.
