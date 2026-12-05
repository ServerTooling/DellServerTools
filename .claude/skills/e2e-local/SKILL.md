---
name: e2e-local
description: Verify Android app + linux-agent changes end to end on this machine before merging - the real agent with the real Claude CLI, the app's client and speak mode against the real agent, the emulator (instrumented tests, a fake-audio voice loop through the device recognizer, and the real UI driving a chat), and human-style scenarios (spoken instructions that make real commits, helpers, reactions, permissions, interrupts, agent restarts, network loss). Use after changing core/claude, core/voice, the chat UI, or linux-agent/rc-web.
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

## Run: `./run_all.sh [--only agent,jvm,device,scenarios] [--model haiku] [--no-real-claude] [--keep-emulator]`

The layers run in parallel (background jobs), each logging to `$E2E_OUT/<layer>.log` (default
`/tmp/e2e-local`); a summary with each layer's exit code and its PASS/FAIL lines comes at the end. Exit 0 only if
all pass. Gradle gets `--parallel -Dorg.gradle.workers.max=$E2E_GRADLE_WORKERS` (default 16). Unit-test forks are
capped by `maxParallelForks = 2` in `android/app/build.gradle.kts`. Expect about 15 min, mostly the emulator.

| Layer | What runs | Pass looks like |
| --- | --- | --- |
| agent | `linux-agent` unittest; `real_claude_e2e.py`: this checkout's agent (throwaway HOME under `/tmp/e2e-local/tmp`) with the real `claude`, signed API calls | `OK`; `PASS (a)`…`(d)` background loop, `PASS (e1)`…`(e3)` helper permission; `LAYER1 PASS` |
| jvm | `./gradlew testDebugUnitTest`: unit, integration (`ClaudeChatContractTest`, `ClaudeVoiceBackgroundContractTest`: app client + VoiceController against the real agent + `fake_claude.py`), Robolectric E2E, `FakeVoiceAudioTest` | `BUILD SUCCESSFUL`, 0 skipped when the fake voice is set up |
| device | `emulator.sh boot`; `connectedDebugAndroidTest`; `voice_device.sh` (`VoiceLoopDeviceTest`); `ui_drive.py` (and `--real-claude`); then `scenarios.py` when `scenarios` is selected too | Gradle green; `UI PASS` |
| scenarios | `agent_scenarios.py` (no device), then `scenarios.py` on the emulator (unless the device layer runs it) | `SCENARIOS PASS` twice; known bugs show as `XFAIL` |

A layer that needs the emulator checks `/dev/kvm` first (`emulator.sh kvm`). Without access it ends at once with
`device layer BLOCKED: no KVM access (log in at the PC or add user to kvm group)` and exit 3, shown as `BLOCKED` in
the summary, instead of hanging in the boot loop. Seen after a reboot with the PC at its login screen: the
`/dev/kvm` ACL belonged to the greeter. The agent and jvm layers and `agent_scenarios.py` don't need KVM.

Single pieces: `python3 real_claude_e2e.py --model haiku --scenario background|permission`,
`./voice_device.sh`, `python3 ui_drive.py [--real-claude --model haiku]` (needs a booted emulator and
`./gradlew assembleDebug`). `E2E_KEEP=1` keeps layer 1's temp folder.

## Human-style scenarios (`--only scenarios`)

What a person does with the app, with real `claude --model haiku` and this checkout's agent. Each scenario starts a
new session and checks results a person could see: a commit in the repo, a file a helper made, the answer's number,
the reply on screen and said out loud. The project is a scratch git repo in the throwaway HOME
(`/tmp/e2e-local/tmp/claude-agent-test-*/home/repos/e2e-scratch`): no remote, commit identity `E2E Test
<e2e@example.com>`, a few tools pre-allowed in its `.claude/settings.json`. Other permission questions get "Allow
once", as the person would (each logged as `INFO … permissions allowed`), except in the permission scenario.
Per-scenario timeouts (`--timeout`, default 240 s per wait); `--only project,background,…` picks some.

| Scenario | Does | Checks |
| --- | --- | --- |
| project | says "write a file called hello dot text that says apple, then commit it" | a new commit holding a hello file with "apple", clean tree, reply said (device: SAID OUT LOUD on screen + audio focus) |
| background | says "start a helper in the background … wait twenty seconds … say banana"; then "six times seven?" | background 1 -> 0, 42 answered within 30 s while the helper runs, a woke turn with "banana", said out loud |
| interrupt | agent: stops a turn mid-command with a message queued; device: taps Cut in while Claude speaks and says a new question | turn ends `interrupted` at once, the next question answered; voice barge-in is SKIP by design (only the mic, a tap or play/pause interrupts) |
| reaction | asks for a yes/no question, then 👍 on it (device: long-press the reply) | reaction `answer: true`, the reaction turn, "👍 reacted" line, Claude creates approved.txt only after |
| permission | a helper must run an un-allowed `touch` | the question reaches the phone (device: the card), Allow once, the file exists, woke turn |
| resilience | resent message id; agent restarted mid-turn; runner killed mid-turn; device: agent down while sending, phone network off (`svc wifi/data`) | delivered once, turn finishes across the restart, next message answered, replay from 0 identical, no seq gaps |
| markdown | device only: a bold word in a bullet list | rendered (no `**`, no `- `); message times SKIP until that branch lands |

- `agent_scenarios.py`: the app's client protocol over the signed API (send with client ids, long-poll events with
  the partial reply, react, answer, interrupt). The voice is done on the host with `android/tools/fake-voice`:
  what the user says goes espeak-ng -> WAV -> Vosk, and the recognized words (imperfect, like a car: "please write
  the final called hello dog text that says apple then committed") are sent with `voice: true`; Claude's
  `<spoken>` part is synthesized and recognized again to show it is speakable. ~3-4 min, under a cent with haiku.
- `scenarios.py`: the real app UI (adb + uiautomator, like `ui_drive.py`). Speech goes through the debug build's
  fake mic (`android/app/src/debug/.../FakeMic.kt`, a provider that only acts when `files/fake-mic/` exists):
  the harness synthesizes the words on the host and pushes them with `run-as`; the device's real recognizer hears
  them and the real TTS says the reply. "Said out loud" comes from `dumpsys audio`'s focus log (the app takes audio
  focus for everything it says). A second paired device (the observer) times turns and checks seq order. Failure
  artifacts (screenshot, visible texts, events, logcat) go to `$E2E_OUT/scenarios/`.
- Run alone: `python3 agent_scenarios.py [--only …]`; `python3 scenarios.py [--only …]` (needs a booted emulator,
  `./gradlew assembleDebug`, the fake voice). To share the machine with another checkout's emulator use a second
  AVD and port, e.g. `E2E_AVD=e2e-scen-api35 E2E_EMU_PORT=5590 ANDROID_SERIAL=emulator-5590` (`emulator.sh` keeps
  its pid/log per AVD and port; `cleanup.sh` keeps the shared adb server while other devices are attached).
- Output: a line per check (`PASS`/`FAIL`/`SKIP`/`INFO`/`XFAIL`/`XPASS`), then a timing table (seconds from send, or
  from when the recognized words reached the PC: first partial, first block, spoken part complete / spoken on the
  device, turn end) and `SCENARIOS PASS|FAIL`. `XFAIL` marks a known product bug (the scenario still passes); an
  `XPASS` means it was fixed: turn that check into a normal one.

Expected (agent 1.6.x, haiku, Dec 2026): all pass; typical turns 1-7 s to the end, quick question during a helper
~1 s. Known: `XFAIL` interrupt (racy, 2 of 3 runs: a message queued when the stop lands leaves the runner's interrupted flag set: every
later turn ends `interrupted`, replies run one turn behind, the app never goes idle), `XFAIL` resilience (a runner
killed mid-turn never logs that turn's `turn_end`, so the app's "Claude is working…" never clears). The background
scenario takes 30 s to ~2 min: in 2 of 3 runs, when Claude used a background Bash shell (not an Agent helper), Claude
Code's own wake-up came ~100 s after the shell ended (`background count=0` at ~24 s, the woke turn at ~120-130 s).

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

- Not testable on this PC: car Bluetooth (audio routing, the wheel's play/pause button as cut-in), a real mic in a
  noisy car and the phone hearing its own voice, screen-off / Doze with the voice foreground service over a long
  drive, real Tailscale (the emulator uses loopback as the owner), Google's offline recognizer, a phone moving
  between Wi-Fi and mobile data (only off/on is simulated).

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

Stops the emulator (`emulator.sh stop`; set `E2E_AVD`/`E2E_EMU_PORT` for a second one) and adb (only when no other
device is attached: another checkout's emulator keeps its adb server), kills only this skill's processes (anything holding
`/tmp/e2e-local/tmp`, and `contract_agent.py` started from this repo's `linux-agent/tests`), removes that temp
root; `--all` also deletes the logs. It never touches the installed agent (`~/.local/share/claude-control`) or its
chats. Check: `pgrep -af 'qemu-system|/tmp/e2e-local/tmp'` prints nothing.
