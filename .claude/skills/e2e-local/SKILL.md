---
name: e2e-local
description: Verify Android app + linux-agent changes end to end on this machine before merging - the real agent with the real Claude CLI, the app's client and speak mode against the real agent, the emulator (instrumented tests, a fake-audio voice loop through the device recognizer, and the real UI driving a chat). Use after changing core/claude, core/voice, the chat UI, or linux-agent/rc-web.
---

# e2e-local

Everything is user-local: no sudo, nothing outside `$HOME` and `/tmp`. The scripts create no worktree or checkout;
if you need one (e.g. to compare with `main`), put it under the repo's git-ignored `.claude/worktrees/<name>` or a
temp dir, never as a new folder in `~/repos` (the agent lists those as projects). Scripts are in this folder, idempotent,
take env vars instead of machine specifics, and never print secrets (pairing codes and device secrets are made
per run and only typed or passed to the test).

## Prerequisites (once): `./setup.sh`

- JDK 17 into `$JAVA_HOME` (default `~/.local/share/jdk-17`), Temurin, sha256 from the Adoptium API.
- Android SDK with `cmdline-tools/latest` at `$ANDROID_HOME` (default `~/Android/Sdk`); this script won't install
  that one. It adds platform 35 / build-tools 35 if missing.
- Emulator + `system-images;android-35;google_apis;x86_64` + AVD `e2e-api35` via sdkmanager (`emulator.sh setup`).
  google_apis matters: it has Google's TTS and speech recognizer. `/dev/kvm` must be writable.
- Fake voice: `android/tools/fake-voice/setup.sh` (espeak-ng + mbrola us2 from `apt-get download` + `dpkg -x`,
  static ffmpeg checked against its release checksums, Vosk wheels checked against PyPI sha256, model hashes).
  Prints the model path; `run_all.sh` picks it up from `~/.cache/fake-voice`.
- `claude` on PATH, logged in (layer agent and the real-Claude UI run only; skipped otherwise).

## Run: `./run_all.sh [--only agent,jvm,device] [--model haiku] [--no-real-claude] [--keep-emulator]`

The three layers run in parallel (background jobs), each logging to `$E2E_OUT/<layer>.log` (default
`/tmp/e2e-local`); a summary with each layer's exit code and its PASS/FAIL lines comes at the end. Exit 0 only if
all pass. Gradle gets `--parallel -Dorg.gradle.workers.max=$E2E_GRADLE_WORKERS` (default 16). Unit-test forks are
capped by `maxParallelForks = 2` in `android/app/build.gradle.kts`. Expect about 15 min, mostly the emulator.

| Layer | What runs | Pass looks like |
| --- | --- | --- |
| agent | `linux-agent` unittest; `real_claude_e2e.py`: this checkout's agent (throwaway HOME under `/tmp/e2e-local/tmp`) with the real `claude`, signed API calls | `OK`; `PASS (a)`…`(d)` background loop, `PASS (e1)`…`(e3)` helper permission; `LAYER1 PASS` |
| jvm | `./gradlew testDebugUnitTest`: unit, integration (`ClaudeChatContractTest`, `ClaudeVoiceBackgroundContractTest`: app client + VoiceController against the real agent + `fake_claude.py`), Robolectric E2E, `FakeVoiceAudioTest` | `BUILD SUCCESSFUL`, 0 skipped when the fake voice is set up |
| device | `emulator.sh boot`; `connectedDebugAndroidTest`; `voice_device.sh` (`VoiceLoopDeviceTest`); `ui_drive.py` (and `--real-claude`) | Gradle green; `UI PASS` |

Single pieces: `python3 real_claude_e2e.py --model haiku --scenario background|permission`,
`./voice_device.sh`, `python3 ui_drive.py [--real-claude --model haiku]` (needs a booted emulator and
`./gradlew assembleDebug`). `E2E_KEEP=1` keeps layer 1's temp folder.

How the harnesses reach the agent without weakening it: they run `server.py` on 127.0.0.1 and, like
`linux-agent/tests/contract_agent.py`, treat loopback callers as the Tailscale owner (test-only monkeypatch);
the emulator's `10.0.2.2` is the host's loopback. Signatures and pairing stay real. The real `claude` gets the real
HOME only through a `CLAUDE_BIN` wrapper (`--model` goes there; the product has no model control), so it uses the
real login and leaves transcripts under `~/.claude/projects/-tmp-e2e-local-…`.

## Reading results

- Layer agent prints every event as `+seconds type fields`. Real Claude (haiku) on agent 1.6.0: first `turn_end`
  ~3.5 s, `background count=1`, the second message answered ~1 s later, `background count=0` and a
  `turn_end woke=true` with the helper's output ~35 s in. A helper's Bash permission arrives as a `permission`
  event after the main turn ended; Allow works and the woke turn reports the result.
- `VoiceLoopDeviceTest` failure messages carry the voice state, what the recognizer reported, and the chat's events.
- `ui_drive.py` saves a screenshot under `$E2E_OUT` and lists visible texts on failure.

## Known limits

- The device recognizer is Google's online one (the offline language pack isn't downloaded on the image), so the
  voice loop needs internet. Google's TTS synthesizes the user's words on the device.
- On API 35 nine Proxmox E2E tests (Graphs, NodeDisks, NodeSystem, ProxmoxNavigation, ProxmoxShell, Storage) fail
  with "Failed to inject touch input"; CI's emulator job uses API 31. The Claude and voice ones pass. The voice loop
  needs API 33+ (`EXTRA_AUDIO_SOURCE`), so keep API 35 for it, or set `E2E_IMAGE`/`E2E_AVD` for a second AVD.
- Claude Code refuses long foreground `sleep` in Bash; layer 1's helper uses a `python3 -c` sleep instead.
- Real-Claude layer costs tokens; `--model haiku` keeps it cheap.
- Gradle builds failing in ~300 ms with `NoSuchFileException …/<other checkout>/android/.gradle/bootstrap/…`: an
  idle daemon started from a checkout that was since deleted gets reused. Run with `E2E_GRADLE_ARGS=--no-daemon`
  (or stop that daemon once you know it's nobody's live build).

## Cleanup: `./cleanup.sh [--all]`

Stops the emulator (`emulator.sh stop`) and adb, kills only this skill's processes (anything holding
`/tmp/e2e-local/tmp`, and `contract_agent.py` started from this repo's `linux-agent/tests`), removes that temp
root; `--all` also deletes the logs. It never touches the installed agent (`~/.local/share/claude-control`) or its
chats. Check: `pgrep -af 'qemu-system|/tmp/e2e-local/tmp'` prints nothing.
