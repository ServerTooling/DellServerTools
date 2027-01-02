"""Self-update: release selection, hash checks, safe unpacking, switching and rollback (no network)."""
import hashlib
import io
import json
import os
import subprocess
import tarfile
import tempfile
import unittest
from pathlib import Path

from helpers import AGENT
import agent_update as au


def release(tag, draft=False, prerelease=False, assets=("tar", "sums")):
    v = tag.removeprefix("linux-agent-v")
    names = {"tar": au.tarball_name(v), "oldtar": au.tarball_name(v, "claude-control"), "sums": "SHA256SUMS"}
    return {"tag_name": tag, "draft": draft, "prerelease": prerelease,
            "assets": [{"name": names[a], "browser_download_url": f"https://dl.example/{tag}/{names[a]}"} for a in assets]}


def build_tarball(version, extra=None, version_file=None, prefix="benchyard-agent"):
    buf = io.BytesIO()
    with tarfile.open(fileobj=buf, mode="w:gz") as tf:
        def add(name, data, kind=tarfile.REGTYPE, link=""):
            info = tarfile.TarInfo(name)
            info.type, info.linkname, info.size, info.mode = kind, link, len(data), 0o644
            tf.addfile(info, io.BytesIO(data))
        top = f"{prefix}-{version}"
        add(f"{top}/VERSION", (version_file or version).encode() + b"\n")
        add(f"{top}/claude-rc.sh", b"#!/bin/bash\n")
        add(f"{top}/install.sh", b"#!/bin/bash\n")
        add(f"{top}/rc-web/server.py", b"# server\n")
        for args in extra or []:
            add(*args)
    return buf.getvalue()


class Fetch:
    """Serves a releases listing and assets from memory, like api.github.com and its downloads."""

    def __init__(self, releases, files):
        self.releases, self.files, self.urls = releases, files, []

    def __call__(self, url, limit=0):
        self.urls.append(url)
        if url == au.RELEASES_URL:
            return json.dumps(self.releases).encode()
        if url in self.files:
            return self.files[url]
        raise au.UpdateError("404")


class NewestReleaseTest(unittest.TestCase):
    def test_picks_the_highest_linux_agent_tag_and_skips_everything_else(self):
        rels = [release("build-150"), release("v1.2.0"), release("pve-runners-v9.0.0"),
                release("linux-agent-v1.10.0"), release("linux-agent-v1.9.9"),
                release("linux-agent-v2.0.0", draft=True), release("linux-agent-v3.0.0", prerelease=True),
                release("linux-agent-v1.10.0-rc1")]
        rel = au.newest_release(rels)
        self.assertEqual("1.10.0", rel["version"])
        self.assertEqual("linux-agent-v1.10.0", rel["tag"])
        self.assertIsNone(au.newest_release([release("build-150")]))
        self.assertIsNone(au.newest_release({"message": "rate limited"}))

    def test_date_versions_are_newer_than_the_1_x_releases_before_them(self):
        rels = [release("linux-agent-v1.6.23"), release("linux-agent-v2027.01.9"), release("linux-agent-v2027.01.10")]
        rel = au.newest_release(rels)
        self.assertEqual("linux-agent-v2027.01.10", rel["tag"])
        self.assertGreater(au.parse_version("2027.01.1"), au.parse_version("1.6.23"))
        self.assertGreater(au.parse_version("2027.02.1"), au.parse_version("2027.01.10"))

    def test_never_asks_for_releases_latest(self):
        self.assertNotIn("/latest", au.RELEASES_URL)
        self.assertIn("ServerTooling/DellServerTools/releases", au.RELEASES_URL)

    def test_expected_hash(self):
        h = "a" * 64
        self.assertEqual(h, au.expected_hash(f"{h}  claude-control-1.0.0.tar.gz\n", "claude-control-1.0.0.tar.gz"))
        self.assertEqual(h, au.expected_hash(f"{h} *claude-control-1.0.0.tar.gz", "claude-control-1.0.0.tar.gz"))
        self.assertIsNone(au.expected_hash(f"{h}  other.tar.gz", "claude-control-1.0.0.tar.gz"))
        self.assertIsNone(au.expected_hash("nothex  claude-control-1.0.0.tar.gz", "claude-control-1.0.0.tar.gz"))


class InstallTest(unittest.TestCase):
    def setUp(self):
        self.base = Path(tempfile.mkdtemp()) / "claude-control"
        self.base.mkdir()
        (self.base / "1.0.0").mkdir()
        (self.base / "1.0.0" / "VERSION").write_text("1.0.0\n")
        (self.base / "current").symlink_to("1.0.0")

    def serve(self, version, data, sums=None):
        rel = release(f"linux-agent-v{version}")
        tar_url, sums_url = (a["browser_download_url"] for a in rel["assets"])
        sums = sums if sums is not None else f"{hashlib.sha256(data).hexdigest()}  {au.tarball_name(version)}\n"
        return au.newest_release([rel]), Fetch([rel], {tar_url: data, sums_url: sums.encode()})

    def test_verified_release_is_unpacked_switched_and_previous_kept(self):
        rel, fetch = self.serve("1.1.0", build_tarball("1.1.0"))
        self.assertEqual("1.1.0", au.install(rel, self.base, fetch))
        self.assertEqual("1.1.0", os.readlink(self.base / "current"))
        self.assertEqual("1.0.0", os.readlink(self.base / "previous"))
        self.assertTrue(os.access(self.base / "1.1.0" / "claude-rc.sh", os.X_OK))
        self.assertTrue((self.base / "1.0.0").is_dir())

        # A third version prunes the oldest; rollback goes back one.
        rel, fetch = self.serve("1.2.0", build_tarball("1.2.0"))
        au.install(rel, self.base, fetch)
        self.assertFalse((self.base / "1.0.0").exists())
        self.assertEqual("1.1.0", au.rollback(self.base))
        self.assertEqual("1.1.0", os.readlink(self.base / "current"))
        self.assertEqual("1.2.0", os.readlink(self.base / "previous"))

    def assertRefused(self, rel, fetch):
        with self.assertRaises(au.UpdateError):
            au.install(rel, self.base, fetch)
        self.assertEqual("1.0.0", os.readlink(self.base / "current"))
        self.assertFalse((self.base / "previous").exists())

    def test_hash_mismatch_is_refused(self):
        rel, fetch = self.serve("1.1.0", build_tarball("1.1.0"), sums=f"{'0' * 64}  benchyard-agent-1.1.0.tar.gz\n")
        self.assertRefused(rel, fetch)
        self.assertFalse((self.base / "1.1.0").exists())

    def test_missing_sums_line_or_asset_is_refused(self):
        rel, fetch = self.serve("1.1.0", build_tarball("1.1.0"), sums="")
        self.assertRefused(rel, fetch)
        bare = au.newest_release([release("linux-agent-v1.1.0", assets=("tar",))])
        self.assertRefused(bare, Fetch([], {}))

    def test_unsafe_tarball_entries_are_refused(self):
        top = "benchyard-agent-1.1.0"
        for extra in ([("../evil", b"x")], [(f"{top}/../../evil", b"x")], [("/etc/evil", b"x")],
                      [(f"{top}/link", b"", tarfile.SYMTYPE, "/etc/passwd")], [("other-top/x", b"x")]):
            rel, fetch = self.serve("1.1.0", build_tarball("1.1.0", extra=extra))
            self.assertRefused(rel, fetch)

    def test_version_file_must_match_the_tag(self):
        rel, fetch = self.serve("1.1.0", build_tarball("1.1.0", version_file="9.9.9"))
        self.assertRefused(rel, fetch)

    def serve_both(self, version, new_sums=True, old_sums=True, new_asset=True):
        """A release published under both names, as the workflow does; returns (rel, fetch, new_data, old_data)."""
        new, old = build_tarball(version), build_tarball(version, prefix="claude-control")
        assets = ("tar", "oldtar", "sums") if new_asset else ("oldtar", "sums")
        rel = release(f"linux-agent-v{version}", assets=assets)
        urls = {a["name"]: a["browser_download_url"] for a in rel["assets"]}
        lines = ""
        if new_sums:
            lines += f"{hashlib.sha256(new).hexdigest()}  {au.tarball_name(version)}\n"
        if old_sums:
            lines += f"{hashlib.sha256(old).hexdigest()}  {au.tarball_name(version, 'claude-control')}\n"
        files = {urls["SHA256SUMS"]: lines.encode(), urls.get(au.tarball_name(version), ""): new,
                 urls[au.tarball_name(version, "claude-control")]: old}
        return au.newest_release([rel]), Fetch([rel], files), urls

    def test_release_with_only_the_old_name_still_installs(self):
        data = build_tarball("1.1.0", prefix="claude-control")
        rel = release("linux-agent-v1.1.0", assets=("oldtar", "sums"))
        urls = {a["name"]: a["browser_download_url"] for a in rel["assets"]}
        sums = f"{hashlib.sha256(data).hexdigest()}  claude-control-1.1.0.tar.gz\n"
        fetch = Fetch([rel], {urls["claude-control-1.1.0.tar.gz"]: data, urls["SHA256SUMS"]: sums.encode()})
        self.assertEqual("1.1.0", au.install(au.newest_release([rel]), self.base, fetch))
        self.assertEqual("1.1.0", os.readlink(self.base / "current"))

    def test_with_both_names_the_new_tarball_is_downloaded(self):
        rel, fetch, urls = self.serve_both("1.1.0")
        self.assertEqual("1.1.0", au.install(rel, self.base, fetch))
        self.assertIn(urls["benchyard-agent-1.1.0.tar.gz"], fetch.urls)
        self.assertNotIn(urls["claude-control-1.1.0.tar.gz"], fetch.urls)

    def test_a_checksum_line_of_the_other_name_does_not_vouch_for_the_tarball(self):
        # Only the old name's line exists: the new tarball is not trusted, the old one (complete) is used.
        rel, fetch, urls = self.serve_both("1.1.0", new_sums=False)
        self.assertEqual("1.1.0", au.install(rel, self.base, fetch))
        self.assertNotIn(urls["benchyard-agent-1.1.0.tar.gz"], fetch.urls)
        # Only the new tarball is published and only the old name has a line: refused.
        rel, fetch, urls = self.serve_both("1.2.0", new_sums=False)
        rel["assets"].pop("claude-control-1.2.0.tar.gz")
        self.assertRefused2(rel, fetch)

    def assertRefused2(self, rel, fetch):
        with self.assertRaises(au.UpdateError):
            au.install(rel, self.base, fetch)

    def test_rollback_without_previous_is_refused(self):
        with self.assertRaises(au.UpdateError):
            au.rollback(self.base)


class BuildReleaseTest(unittest.TestCase):
    def test_build_release_output_installs_through_the_updater(self):
        out = Path(tempfile.mkdtemp())
        subprocess.run(["bash", str(AGENT / "build-release.sh"), str(out)], check=True, capture_output=True)
        version = (AGENT / "VERSION").read_text().strip()
        data = (out / au.tarball_name(version)).read_bytes()
        sums = (out / "SHA256SUMS").read_text()
        self.assertEqual(hashlib.sha256(data).hexdigest(), au.expected_hash(sums, au.tarball_name(version)))
        # Agents from before the rename look for claude-control-<version>/ with claude-rc.sh and install.sh in it.
        old_name = au.tarball_name(version, "claude-control")
        old = (out / old_name).read_bytes()
        self.assertEqual(hashlib.sha256(old).hexdigest(), au.expected_hash(sums, old_name))
        with tarfile.open(fileobj=io.BytesIO(old)) as tf:
            old_names = set(tf.getnames())
        for f in ("VERSION", "claude-rc.sh", "install.sh", "rc-web/server.py"):
            self.assertIn(f"claude-control-{version}/{f}", old_names)
        with tarfile.open(fileobj=io.BytesIO(data)) as tf:
            names = tf.getnames()
        self.assertFalse(any("tests" in n or "__pycache__" in n for n in names), names)
        base = Path(tempfile.mkdtemp())
        rel = release(f"linux-agent-v{version}")
        fetch = Fetch([rel], {rel["assets"][0]["browser_download_url"]: data,
                              rel["assets"][1]["browser_download_url"]: sums.encode()})
        au.install(au.newest_release([rel]), base, fetch)
        self.assertTrue((base / "current" / "rc-web" / "server.py").is_file())

    def test_date_version_release_installs_for_new_and_1_6_agents(self):
        # A copy of the agent whose VERSION is a date version, as the release workflow writes it.
        src = Path(tempfile.mkdtemp()) / "agent"
        subprocess.run(["cp", "-r", str(AGENT), str(src)], check=True)
        (src / "VERSION").write_text("2027.01.1\n")
        out = Path(tempfile.mkdtemp())
        subprocess.run(["bash", str(src / "build-release.sh"), str(out)], check=True, capture_output=True)
        sums = (out / "SHA256SUMS").read_text()
        for v in ("2027.01.1", "2027.1.1"):
            for prefix in au.TARBALL_PREFIXES:
                name = au.tarball_name(v, prefix)
                self.assertEqual(hashlib.sha256((out / name).read_bytes()).hexdigest(), au.expected_hash(sums, name))
        tag = "linux-agent-v2027.01.1"
        urls = {n: f"https://dl.example/{tag}/{n}" for n in [p.name for p in out.iterdir()]}
        rel = {"tag_name": tag, "assets": [{"name": n, "browser_download_url": u} for n, u in urls.items()]}
        fetch = Fetch([rel], {u: (out / n).read_bytes() for n, u in urls.items()})
        # This updater keeps the tag's spelling.
        newest = au.newest_release([rel])
        self.assertEqual("2027.01.1", newest["version"])
        base = Path(tempfile.mkdtemp())
        self.assertEqual("2027.01.1", au.install(newest, base, fetch))
        self.assertEqual("2027.01.1", (base / "current" / "VERSION").read_text().strip())
        # Agents up to 1.6.x spelled it from the numbers; the legacy copy installs for them.
        old_style = dict(newest, version="2027.1.1")
        base = Path(tempfile.mkdtemp())
        self.assertEqual("2027.1.1", au.install(old_style, base, fetch))
        self.assertEqual("2027.1.1", (base / "current" / "VERSION").read_text().strip())
        # Once on 2027.1.1, the same release is not offered again.
        self.assertEqual(au.parse_version("2027.1.1"), au.parse_version("2027.01.1"))


if __name__ == "__main__":
    unittest.main()
