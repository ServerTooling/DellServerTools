"""Every `claude` the agent starts gets no API key, base URL, model override or parent-session settings, and the
agent reports (never prints) an API key in its own environment: rc-web/claude_env.py and claude-rc.sh."""
import json
import os
import subprocess
import tempfile
import threading
import unittest
from pathlib import Path
from unittest import mock

from helpers import AGENT, Running

import chat_runner
import claude_env

SECRET = "cd" * 32
FAKE_KEY = "sk-ant-test-not-a-real-key"
# What a developer's shell, or a Claude session the agent was started from, may hand down.
INHERITED = {
    "ANTHROPIC_API_KEY": FAKE_KEY,
    "ANTHROPIC_AUTH_TOKEN": "test-token",
    "ANTHROPIC_BASE_URL": "https://proxy.example.com",
    "ANTHROPIC_MODEL": "some-model",
    "CLAUDE_CODE_USE_BEDROCK": "1",
    "CLAUDE_CODE_ENTRYPOINT": "cli",
    "CLAUDECODE": "1",
}
KEPT = {"PATH": "/usr/bin:/bin", "HOME": "/home/me", "LANG": "C.UTF-8", "MY_OWN_VAR": "x"}


class ScrubTest(unittest.TestCase):
    def test_scrubbed_drops_every_anthropic_and_claude_code_variable_and_keeps_the_rest(self):
        self.assertEqual(KEPT, claude_env.scrubbed({**INHERITED, **KEPT}))

    def test_scrubbed_defaults_to_the_process_environment_and_does_not_change_it(self):
        with mock.patch.dict(os.environ, INHERITED):
            env = claude_env.scrubbed()
            self.assertEqual(FAKE_KEY, os.environ["ANTHROPIC_API_KEY"])
        self.assertFalse(set(INHERITED) & set(env))

    def test_api_key_present(self):
        self.assertTrue(claude_env.api_key_present({"ANTHROPIC_API_KEY": FAKE_KEY}))
        self.assertTrue(claude_env.api_key_present({"ANTHROPIC_AUTH_TOKEN": "t"}))
        self.assertFalse(claude_env.api_key_present({"ANTHROPIC_API_KEY": ""}))
        self.assertFalse(claude_env.api_key_present({"ANTHROPIC_BASE_URL": "https://proxy.example.com", **KEPT}))

    def test_in_app_chat_claude_gets_a_scrubbed_env_with_its_own_settings_set_after(self):
        parent = {**INHERITED, "CLAUDE_RC_MODE": "plan", "CLAUDE_CODE_EMIT_SESSION_STATE_EVENTS": "0"}
        with mock.patch.dict(os.environ, parent):
            env = chat_runner.clean_env()
        self.assertFalse(set(INHERITED) & set(env))
        self.assertNotIn("CLAUDE_BIN", env)
        self.assertNotIn("CLAUDE_RC_MODE", env)
        self.assertNotIn(FAKE_KEY, env.values())
        # The one CLAUDE_CODE_* the runner wants is its own value, set after scrubbing.
        self.assertEqual("1", env["CLAUDE_CODE_EMIT_SESSION_STATE_EVENTS"])
        self.assertEqual(os.environ["HOME"], env["HOME"])

    def test_the_runner_starts_claude_with_clean_env(self):
        runner = chat_runner.Runner.__new__(chat_runner.Runner)
        with mock.patch.object(chat_runner, "clean_env", return_value={"MARK": "1"}), \
                mock.patch.object(chat_runner.subprocess, "Popen", side_effect=RuntimeError("stop")) as popen:
            runner.proc = None
            runner.lock = threading.Lock()
            runner.dir = Path(tempfile.mkdtemp())
            runner.folder = runner.dir
            runner.argv = lambda: ["claude"]
            with self.assertRaises(RuntimeError):
                runner.ensure_claude()
        self.assertEqual({"MARK": "1"}, popen.call_args.kwargs["env"])


class ShellTest(unittest.TestCase):
    """claude-rc.sh: Remote Control sessions are started without the variables, and `check` reports a key."""

    def setUp(self):
        self.home = Path(tempfile.mkdtemp())
        self.bin = self.home / "bin"
        self.bin.mkdir()
        self.dump = self.home / "claude-env"
        # A screen that runs its command in the foreground, and a claude that writes down its environment.
        (self.bin / "screen").write_text('#!/bin/bash\n[ "$1" = -dmS ] || exit 1\nshift 5\nexec "$@"\n')
        (self.bin / "claude").write_text(f'#!/bin/sh\nenv > "{self.dump}"\n')
        for f in ("screen", "claude"):
            (self.bin / f).chmod(0o755)
        self.project = self.home / "repos" / "myproject"
        self.project.mkdir(parents=True)
        self.env = {"HOME": str(self.home), "PATH": f"{self.bin}:/usr/bin:/bin",
                    "XDG_CONFIG_HOME": str(self.home / ".config"), "XDG_CACHE_HOME": str(self.home / ".cache"),
                    "CLAUDE_BIN": str(self.bin / "claude"), "MY_OWN_VAR": "x", **INHERITED}

    def test_remote_control_is_launched_with_a_scrubbed_environment(self):
        # launch() and its helpers from the real script, without systemd-run (detach is skipped without it).
        script = ('source <(sed -n "/^die()/,/^note()/p;/^scrub_claude_env()/,/^}/p;/^launch()/,/^}/p" "$1"); '
                  'command() { [ "$2" = systemd-run ] && return 1; builtin command "$@"; }; '
                  'CLAUDE="$CLAUDE_BIN"; STATE_DIR="$2"; MODE=; mkdir -p "$STATE_DIR"; '
                  'launch "$3" claude-rc-myproject "$STATE_DIR/log" 1 ""')
        r = subprocess.run(["bash", "-c", script, "x", str(AGENT / "claude-rc.sh"), str(self.home / "state"),
                            str(self.project)], env=self.env, capture_output=True, text=True, timeout=30)
        self.assertEqual(0, r.returncode, r.stderr)
        seen = dict(line.split("=", 1) for line in self.dump.read_text().splitlines() if "=" in line)
        self.assertFalse(set(INHERITED) & set(seen), seen)
        self.assertNotIn(FAKE_KEY, self.dump.read_text())
        self.assertEqual("x", seen["MY_OWN_VAR"])

    def check(self, env):
        r = subprocess.run(["bash", str(AGENT / "claude-rc.sh"), "check", str(self.project)], env=env,
                           capture_output=True, text=True, timeout=30)
        return r

    def test_check_reports_an_api_key_on_stderr_without_its_value(self):
        r = self.check(self.env)
        self.assertEqual("down\n", r.stdout)  # the health word stays alone on stdout
        self.assertIn("apiKeyPresent: true", r.stderr)
        self.assertNotIn(FAKE_KEY, r.stdout + r.stderr)

    def test_check_says_nothing_without_a_key(self):
        env = {k: v for k, v in self.env.items() if k not in ("ANTHROPIC_API_KEY", "ANTHROPIC_AUTH_TOKEN")}
        r = self.check(env)
        self.assertEqual("down\n", r.stdout)
        self.assertNotIn("apiKeyPresent", r.stderr)


class InfoTest(unittest.TestCase):
    def setUp(self):
        self.agent = Running()
        self.agent.store.add("Pixel-test", SECRET)

    def tearDown(self):
        self.agent.close()

    def info(self):
        code, body = self.agent.signed("GET", "/api/v1/info", secret=SECRET)
        self.assertEqual(200, code)
        return body

    def test_info_reports_an_api_key_in_the_agents_environment_but_never_its_value(self):
        with mock.patch.dict(os.environ, {"ANTHROPIC_API_KEY": FAKE_KEY}):
            body = self.info()
        self.assertIs(True, body["apiKeyPresent"])
        self.assertNotIn(FAKE_KEY, json.dumps(body))

    def test_info_reports_no_api_key(self):
        env = {k: v for k, v in os.environ.items() if k not in claude_env.API_KEY_VARS}
        with mock.patch.dict(os.environ, env, clear=True):
            self.assertIs(False, self.info()["apiKeyPresent"])


if __name__ == "__main__":
    unittest.main()
