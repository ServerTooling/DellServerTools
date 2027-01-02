# Benchyard

<img src="design/icons/png/benchyard-android.png" alt="Benchyard icon" width="96" align="right">

An Android app (also for Windows and Ubuntu) for managing a home-lab Dell PowerEdge server and the
[Proxmox VE](https://www.proxmox.com/en/proxmox-virtual-environment) host running on it, from your phone.
No Java and no PC required. It also manages [Claude Code Remote Control](https://claude.ai/code) sessions on your
Linux PCs, through a small agent ([`linux-agent/`](linux-agent)).

This repository holds every component, each in its own folder with its own releases:

| Folder | What | Releases |
| --- | --- | --- |
| [`android/`](android) | the app | `v<x.y.z>` on every app change to `main` (numbered automatically); always the "latest" release |
| [`linux-agent/`](linux-agent) | Benchyard Agent for Linux PCs | `linux-agent-v<x.y.z>` on every change to `main` (numbered automatically) |
| [`pve-runners/`](pve-runners) | ephemeral GitHub Actions runners on the Proxmox host (Go service) | `pve-runners-v<x.y.z>` on every runner change to `main`, `pve-runners-template-…` images |
| [`windows/`](windows) | desktop app for Windows and Ubuntu (same features as the app) | `windows-v<x.y.z>` (MSI) and `linux-v<x.y.z>` (tarball) on every desktop change to `main` |
| [`pc-console/`](pc-console) | Windows launcher for the iDRAC6 Java console | none (run from a checkout) |

## Features

### iDRAC6 (PowerEdge R610 / R710 / R910 and similar)

The iDRAC6 Virtual Console is a Java Web Start applet (`viewer.jnlp`), and modern Java no longer runs it.
This app talks to the iDRAC over **SSH** instead:

- **Server screen**: the iDRAC's "Virtual Console Preview" (the picture on the iDRAC home page), refreshed
  every few seconds, with pinch-to-zoom. Shows BIOS, boot and OS screens. It's a picture: to type, use the
  serial console below or a full graphical console (see [Graphical console](#graphical-console-optional)).
- **Power control**: power status, power on, graceful shutdown, power off, power cycle, hard reset
  (each asks for confirmation).
- **Health**: system info, System Event Log, iDRAC log, Serial Over LAN settings.
- **Server text console (Serial Over LAN)**: `console com2` attaches you to the server's serial console,
  so you can watch it boot, enter the BIOS (F2/F10/F11/F12 buttons included), and log in to the OS
  and run commands. Ctrl+\ goes back to the iDRAC prompt.
- **Any `racadm` command** from a built-in terminal.
- **Import `viewer.jnlp`**: open or share the file with the app and it fills in the iDRAC address and username.

> The interactive graphical Java KVM viewer (Avocent protocol) is **not** reimplemented. To see the screen,
> use the screen preview; to type, use Serial Over LAN, the SSH shell / web UI of the OS itself (for example
> Proxmox, below), or the optional graphical console.

### Proxmox VE

- **Overview** of nodes, VMs, containers and storage with live CPU / RAM / disk usage (auto-refresh).
- **Create** containers (LXC) and VMs (QEMU) from a form: ID, name/hostname, template or ISO,
  storage, disk, CPU, memory, network (DHCP or static), unprivileged + nesting (for CI runners),
  password / SSH key, start on create.
- **Edit** any setting of a container, VM or template: typed fields for the common ones (name, CPU, memory,
  tags, protection, boot order, CT features and DNS, guest agent), add/remove/edit disks, mount points and network
  interfaces, grow a disk, and every other config key as raw text (read-only keys such as `unprivileged` are shown
  with a note).
- **Delete** a container or VM: a confirm dialog that needs the ID typed, with an optional purge
  (also remove it from backup jobs and replication).
- **VMs and containers**: start, shut down, reboot, stop, pause/resume, reset; current status and
  configuration.
- **Snapshots**: take, roll back, delete.
- **Backups**: start a snapshot-mode backup to any backup storage, and restore one (from the guest, the node or the
  storage screen) into a new ID or over the existing guest after typing its ID.
- **Consoles**: noVNC (VMs) and xterm.js (containers, node shell) open inside the app.
- **Tasks**: recent cluster tasks with live logs; action results are tracked until the task finishes.
- **Node**: status, storage, reboot / shut down.
- **GitHub runners**: if the host runs [pve-runners](pve-runners),
  its status, settings and actions (clean up, start a runner, images, updates, caches) in native screens,
  using the same login and certificate pin as the Proxmox API. Adding an org or account opens GitHub in
  the browser, where its private App is created.
- **SSH shell** to the Proxmox host, with shortcuts (`qm list`, `pct list`, `pvesm status`, `zpool status`, journal…).
- **Full Proxmox web interface built in**, already logged in, for everything else (creating VMs,
  uploading ISOs, firewall, users, …). Toggle between the desktop and mobile layout.

### Linux PC (Claude)

For PCs running the [Benchyard Agent](linux-agent) (no Proxmox needed), over [Tailscale](https://tailscale.com):

- **Folders** in `~/repos` with their Remote Control status: **Online**, **Input req** (waiting for an answer),
  **Offline**, and **Open session** to jump into the Claude app (**New session** once its conversations ended).
- **Host health**: CPU, RAM and disk meters, how long the PC has been up, and roughly how many more sessions fit;
  each running session's CPU, memory, process count and age on its card; each folder's disk use with its git
  worktrees (tap to list them), flagged when they pile up (agent 1.1.0+).
- **Start / Restart / Stop / Log** per folder; answer one-time questions (**Yes / No / 1 / 2 / Enter**) while
  reading the session's terminal; **Auto start on reboot**.
- **New node**: clone a GitHub `owner/repo` or create an empty git folder.
- The agent's version, and **Update** it to the newest release.
- Permission mode, model and effort stay in the Claude app, per session.

## Install

Download the latest APK from the [Releases](../../releases) page and open it on your phone
(allow "Install unknown apps" for your browser or file manager when Android asks). Requires Android 8.0+.

**Updates.** Every change merged to `main` is published as a new release. The app checks for one when it
starts (and from **About → Check for updates**) and shows an **Update** card; tapping it downloads and installs
the new version. Android asks you to confirm the first time; from then on (Android 12+) the app is its own
installer and updates install without a prompt. Android only installs an update signed with the same key
as the installed app. A debug build from your own PC installs beside it as **DST Debug**
(`com.lilayam.dellservertools.debug`) instead of replacing it. If you'd rather not have the app check, [Obtainium](https://github.com/ImranR98/Obtainium)
can track this repository's releases instead.

### Ubuntu desktop

The desktop app (in [`windows/`](windows)) also runs on Ubuntu, for a PC that stays on Tailscale instead of your
phone. Download `Benchyard-linux-<version>.tar.gz` from the newest `linux-v*` release, then:

```bash
tar -xzf Benchyard-linux-*.tar.gz
Benchyard-linux-*/install.sh
```

It installs for your user only (no sudo) into `~/.local/share/benchyard`, adds **Benchyard** to the
app menu, and updates itself from later `linux-v*` releases (checksum checked). For dictation in speak mode, install
whisper.cpp once: `sudo apt install whisper.cpp` (speech stays on the PC; the app downloads its English model, 148 MB,
the first time). To uninstall, see the top of `install.sh`.

## Setup

### iDRAC6

1. Make sure SSH is enabled on the iDRAC: web UI → **Remote Access → Network/Security → Services → SSH**.
2. In the app: **Add iDRAC6**, enter the iDRAC IP, username and password (Dell default: `root` / `calvin`).
   Or **Import iDRAC viewer.jnlp**. The `user=` / `passwd=` numbers in that file are one-time tokens for
   the Java viewer, not your login, so you still enter your real password.
3. The first connection shows the iDRAC's SSH key fingerprint; accept it once.

**Server console is blank?** "Server console" (`console com2`) connects you to the server's serial port COM2.
It stays blank, and what you type doesn't echo, until something on the server uses that port:

1. **Login prompt, no reboot**: SOL must be on (`racadm getconfig -g cfgIpmiSol` shows `cfgIpmiSolEnable=1`; if not,
   run `racadm config -g cfgIpmiSol -o cfgIpmiSolEnable 1` and `... -o cfgIpmiSolBaudRate 115200`). Then on the
   server's OS (e.g. the Proxmox SSH shell in this app → *Enable iDRAC console login*) run
   `systemctl enable --now serial-getty@ttyS1`. Open *Server console* again and press Enter: `login:` appears.
2. **Linux boot messages**: add `console=tty0 console=ttyS1,115200n8` to the kernel command line
   (`/etc/default/grub` → `GRUB_CMDLINE_LINUX_DEFAULT`, then `update-grub`; on systemd-boot / ZFS installs edit
   `/etc/kernel/cmdline` and run `proxmox-boot-tool refresh`) and reboot.
3. **BIOS / POST screens**: BIOS (F2) → **Serial Communication**: *On with Console Redirection via COM2*,
   *Redirection After Boot*: Enabled, *Failsafe Baud Rate*: 115200. This needs a monitor or the graphical console once.

### Graphical console (optional)

The interactive iDRAC6 console only exists as an old Java program. You can still use it from the phone by
running it in Docker on an always-on x86 computer **other than the server itself** (otherwise it disappears when
the server reboots), for example with the community image `domistyle/idrac6`:

```bash
docker run -d --name idrac6 -p 5800:5800 \
  -e IDRAC_HOST=<idrac ip> -e IDRAC_USER=<user> -e IDRAC_PASSWORD=<password> \
  domistyle/idrac6
```

Then edit the iDRAC in the app and set **Graphical console URL** to `http://<that computer>:5800`. A button on the
screen preview opens it inside the app (full keyboard and mouse, including the BIOS).

### Proxmox VE

1. **Add Proxmox VE server**: IP address, web port (8006), username (`root`), realm (*Linux PAM* for `root`),
   password, SSH port (22).
2. The first connection shows the fingerprint of Proxmox's self-signed certificate. Compare it with
   **Datacenter → node → System → Certificates** and accept it once.
3. If your account uses two-factor login, create an API token (**Datacenter → Permissions → API Tokens**,
   untick *Privilege Separation* for full access) and enter its ID (`root@pam!phone`) and secret.
   With a token, consoles and the built-in web UI ask you to log in once in the page.
4. For pve-runners, the server settings have its port (8765 unless its `web.listen` changed). The account or
   token needs `Sys.Modify` on the node, as for the service's settings.

### Linux PC (Claude)

1. On the PC, install the agent: `linux-agent/install.sh` (see [its README](linux-agent/README.md)). Tailscale must be
   on, on the PC and on the phone, signed in to the same account (the PC's owner).
2. On the PC, run `benchyard-agent pair`: it prints a 6-digit code, valid once for 5 minutes.
3. In the app: **Add Linux PC (Claude)**, enter the PC's Tailscale name (e.g. `mypc`), port `8787` and the code.

A lost phone: `benchyard-agent devices revoke <name>` on the PC (`benchyard-agent devices list` shows the names).

## Security

- Everything stays on the phone. There is no server, account or analytics.
- Passwords are only stored if you tick *Remember*, encrypted with a key held in the Android Keystore.
  API token secrets are stored the same way. App data is excluded from backups.
- SSH host keys and self-signed TLS certificates are pinned on first use. If one changes, the app warns
  you before connecting.
- Linux PCs: the agent listens on the PC's loopback only and is reached through `tailscale serve`. It answers
  only the PC owner's Tailscale identity, and only requests signed (HMAC-SHA256, with replay protection) by a phone
  that paired with a one-time code; the phone's pairing secret is stored like passwords. Optionally limit port 8787
  to your phone with a [Tailscale ACL](linux-agent/README.md#limit-port-8787-to-your-phone-optional).
- The iDRAC6 only supports old SSH algorithms (SHA-1 key exchange, `ssh-rsa`/`ssh-dss`, CBC ciphers).
  They are enabled for iDRAC6 connections only. Keep the iDRAC on a trusted management network.

## Stuck at a BIOS / F1 prompt? (PC console)

When the server is halted at a BIOS prompt (e.g. "Strike the F1 key to continue")
there is no OS or serial console yet, so the phone can't send the keystroke. Use
[`pc-console/`](pc-console) to run Dell's graphical Virtual Console from a PC once,
press F1/F2, and enable serial console redirection so the phone can take over from
then on.

## Build from source

Needs JDK 17 and the Android SDK (platform 35).

```bash
cd android
./gradlew testDebugUnitTest assembleDebug
# APK: android/app/build/outputs/apk/debug/app-debug.apk
```

`./gradlew` is a small bootstrap script that downloads Gradle 8.10.2 on first use.

### Tests

| Kind | Where | What it covers | Run |
| --- | --- | --- | --- |
| Unit | `app/src/test/.../core` | JNLP parsing, terminal emulator, profiles, Proxmox JSON, commands | `./gradlew testDebugUnitTest` |
| Integration | `app/src/test/.../integration` | iDRAC screen preview client against a fake iDRAC web interface (login, ST2 token, session expiry, too many sessions); Proxmox client against a fake HTTPS Proxmox API (self-signed cert pinning, login, CSRF, ticket renewal, API tokens, tasks, snapshots); SSH against an in-process server that only speaks the iDRAC6's legacy algorithms (trust on first use, racadm, `console com2` and Ctrl+\, bad password, changed host key); the Linux PC client against a fake claude-rc agent (pairing, signed requests, revoked phone, actions, update) | `./gradlew testDebugUnitTest` |
| End-to-end | `app/src/sharedTest/.../e2e` | The real app driven through its UI: add/edit/delete servers, `viewer.jnlp` import, password prompt and connection errors, the iDRAC screen preview (certificate approval, image, logout), and a full Proxmox flow (certificate approval, overview, starting a VM and following its task, tasks and node screens) against fake servers running in the test | On the JVM with Robolectric: `./gradlew testDebugUnitTest`. On a device or emulator: `./gradlew connectedDebugAndroidTest` |

The fakes (Proxmox API, iDRAC web interface) and the end-to-end tests live in `app/src/sharedTest`, which is part
of both the JVM tests and the on-device tests. GitHub Actions runs the unit, integration and end-to-end tests
(the end-to-end tests on the JVM via Robolectric) on every push ([android.yml](.github/workflows/android.yml)),
and attaches the debug APK to each run as an artifact. The on-device emulator run is a manual
(`workflow_dispatch`) job, as the GitHub-hosted emulator is unreliable to boot.

### Releases

Each component releases on its own; only the app's releases are ever marked "latest", because the app's updater
reads `releases/latest`.

- **App** ([release.yml](.github/workflows/release.yml)): every push to `main` that changes `android/` (or that
  workflow) is published as a release named `v<x.y.z>` (keeping the ten newest). Changes elsewhere (agent, docs)
  publish no APK.
- **Linux agent** ([linux-agent-release.yml](.github/workflows/linux-agent-release.yml)): every push
  to `main` that changes `linux-agent/` publishes `linux-agent-v<YYYY.MM.N>`, creating the tag itself. It
  publishes `benchyard-agent-<version>.tar.gz` (and the same files as `claude-control-<version>.tar.gz`, which agents installed before the rename look for) and `SHA256SUMS`, not marked latest. Agents update from it
  (`benchyard-agent update` or **Update** in the app); they read the releases list and pick the newest
  `linux-agent-v*` tag. Its tests run on changes to `linux-agent/` ([linux-agent.yml](.github/workflows/linux-agent.yml)).
- **Version numbers** ([next-version.sh](.github/scripts/next-version.sh)): every release of every component is
  `YYYY.MM.N`, the year and month it was published (UTC) and N counting that component's releases this month, from 1
  again each month (`v2027.01.1`, `v2027.01.2`, then `v2027.02.1`). Nobody edits a version. Every updater compares
  versions as numbers, so these are newer than the `1.x.y` releases before them. The `VERSION` files only name what a
  local build shows. The app's Android version code still comes from the workflow's run number, so it keeps growing;
  the Windows MSI's internal version is `YY.M.N` (`27.1.5`), because an MSI's major version can't pass 255.
- **pve-runners** ([pve-runners-release.yml](.github/workflows/pve-runners-release.yml)): every push to `main`
  that changes `pve-runners/` publishes `pve-runners-v<YYYY.MM.N>`, numbered automatically like the app and agent
  (releases up to `pve-runners-build-8` were numbered by run, then `pve-runners-v1.0.x` until 2027); [pve-runners-templates.yml](.github/workflows/pve-runners-templates.yml) publishes
  runner images as `pve-runners-template-<name>-<date>-<run>`. None is marked latest. Hosts update themselves from
  the signed releases. They are signed with the app's release key (the keystore secrets below), so pve-runners
  needs no secret of its own; a leak of that key would let someone sign both app updates and pve-runners
  updates and images (see [its README](pve-runners/README.md#releases-maintainers)).
  Its tests run on changes to `pve-runners/` ([pve-runners.yml](.github/workflows/pve-runners.yml)).
- **Desktop app** ([windows-release.yml](.github/workflows/windows-release.yml),
  [linux-release.yml](.github/workflows/linux-release.yml)): every push to `main` that changes `windows/` or the
  shared core publishes `windows-v<YYYY.MM.N>` (MSI) and `linux-v<YYYY.MM.N>` (`Benchyard-linux-<version>.tar.gz`), each
  with a `.sha256`, numbered like the others. Each copy updates only from its own
  prefix.
- A new component follows the same pattern: its own tag prefix, path-filtered CI, `--latest=false`.

App releases: the [Release workflow](.github/workflows/release.yml) publishes the APK. The APK asset is
`Benchyard-<versionCode>.apk` (and, for apps from before the rename, the same file as `DellServerTools-<versionCode>.apk`); the in-app updater reads the version code from that name. Nothing is
published until these repository secrets hold the signing key, since every release must be signed with the
same key for updates to install:

| Secret | Value |
| --- | --- |
| `ANDROID_KEYSTORE_BASE64` | `base64 -w0 release.jks` |
| `ANDROID_KEYSTORE_PASSWORD` | keystore password |
| `ANDROID_KEY_ALIAS` | key alias |
| `ANDROID_KEY_PASSWORD` | key password |

Create a key with `keytool -genkeypair -v -keystore release.jks -alias release -keyalg RSA -keysize 4096 -validity 10000`.
Never commit the keystore.

## Project layout

```
android/app/src/main/java/com/lilayam/dellservertools/
  core/            platform-independent logic (unit tested)
    JnlpParser.kt          reads iDRAC viewer.jnlp files
    SshShellSession.kt     SSH shell (JSch) with host key pinning
    TerminalEmulator.kt    small VT100 screen emulator
    QuickCommands.kt       racadm / Proxmox shell shortcuts and special keys
    ServerProfile.kt       saved server model
    proxmox/               Proxmox VE API client, models, TLS pinning
    claude/                Benchyard Agent client (Linux PCs), request signing
  ui/              Jetpack Compose screens and view models
linux-agent/       Benchyard Agent for Linux PCs (bash + Python stdlib); API.md is the app's contract
pve-runners/       GitHub Actions runners on Proxmox (Go module, its own CLAUDE.md and README)
pc-console/        Windows launcher for the iDRAC6 Java console
```

## Contributing

Contributions are welcome; see [CONTRIBUTING.md](CONTRIBUTING.md). This is a public repository: never put personal
data (real IPs, hostnames, emails, names, private org or repo names, tokens) in code, docs, commit messages or PR
text, whether you are a person or an AI agent. Use `192.0.2.x` and `example-org` placeholders.

## License

[Apache License 2.0](LICENSE). Uses [JSch](https://github.com/mwiede/jsch) (BSD).

Not affiliated with Dell Inc. or Proxmox Server Solutions GmbH. "iDRAC" and "PowerEdge" are trademarks of
Dell Inc.; "Proxmox" is a trademark of Proxmox Server Solutions GmbH.
