"""The environment every `claude` the agent starts is given, written once so no spawner is missed.

The Claude CLI silently prefers an inherited `ANTHROPIC_API_KEY` over the user's Claude login (`claude auth status`
still says logged in), so a key in the agent's environment would move every session onto paid API billing. The
base URL and model variables redirect a child just as well, and `CLAUDE_CODE_*`/`CLAUDECODE` carry a parent Claude
session's settings. claude-rc.sh applies the same rule in bash (`scrub_claude_env`).

A spawner that wants a `CLAUDE_CODE_*` setting of its own sets it after scrubbing (chat_runner.clean_env).
"""
import os

SCRUBBED_PREFIXES = ("ANTHROPIC_", "CLAUDE_CODE_")
SCRUBBED_KEYS = frozenset({"CLAUDECODE"})
# Variables that hold an API credential the CLI would use instead of the login.
API_KEY_VARS = ("ANTHROPIC_API_KEY", "ANTHROPIC_AUTH_TOKEN")


def scrubbed(env=None):
    """A copy of `env` (default: os.environ) without anything that would redirect or re-bill a Claude child."""
    source = os.environ if env is None else env
    return {k: v for k, v in source.items() if not k.startswith(SCRUBBED_PREFIXES) and k not in SCRUBBED_KEYS}


def api_key_present(env=None):
    """Is an Anthropic API key set in `env` (default: os.environ)? Only ever reported as a flag, never its value."""
    source = os.environ if env is None else env
    return any(source.get(k) for k in API_KEY_VARS)
