"""Pairing codes, the device store and request signatures (devices.py)."""
import stat
import tempfile
import unittest
from pathlib import Path

import helpers  # noqa: F401  (sets up the path)
import devices


class SignatureTest(unittest.TestCase):
    def test_known_vector(self):
        # The same vector is checked by the app's ClaudeSignerTest, so both sides agree byte for byte.
        sig = devices.signature("00" * 31 + "01", "POST", "/api/v1/action", "1700000000",
                                "0123456789abcdef0123456789abcdef", b'{"folder":"myproject","action":"start"}')
        self.assertEqual("59d84bc5e6b63c56a772659ea718757221fa5c88feead674d89645d9fb387f5d", sig)
        empty = devices.signature("00" * 31 + "01", "GET", "/api/v1/info", "1700000000",
                                  "0123456789abcdef0123456789abcdef", b"")
        self.assertEqual("6faa2cd1b0669e16284e2e914347f96ee5b49fed0d80e39e4dddd2034507c60e", empty)

    def test_method_is_uppercased_and_empty_body_is_hashed(self):
        a = devices.signature("11" * 32, "get", "/api/v1/info", "1", "n" * 16, b"")
        b = devices.signature("11" * 32, "GET", "/api/v1/info", "1", "n" * 16, b"")
        self.assertEqual(a, b)


class PairingCodesTest(unittest.TestCase):
    def setUp(self):
        self.dir = Path(tempfile.mkdtemp())
        self.now = 1000.0
        self.codes = devices.PairingCodes(self.dir / "pairing.json", clock=lambda: self.now)

    def test_code_is_six_digits_single_use_and_private(self):
        code = self.codes.issue()
        self.assertRegex(code, r"^\d{6}$")
        self.assertEqual(0o600, stat.S_IMODE((self.dir / "pairing.json").stat().st_mode))
        self.assertNotIn(code, (self.dir / "pairing.json").read_text())
        self.assertTrue(self.codes.redeem(code))
        self.assertFalse(self.codes.redeem(code))

    def test_code_expires_after_five_minutes(self):
        code = self.codes.issue()
        self.now += devices.CODE_TTL + 1
        self.assertFalse(self.codes.redeem(code))

    def test_code_is_burnt_after_five_wrong_guesses(self):
        code = self.codes.issue()
        wrong = "000000" if code != "000000" else "111111"
        for _ in range(devices.CODE_ATTEMPTS):
            self.assertFalse(self.codes.redeem(wrong))
        self.assertFalse(self.codes.redeem(code))

    def test_new_code_replaces_the_old(self):
        old = self.codes.issue()
        new = self.codes.issue()
        if old != new:
            self.assertFalse(self.codes.redeem(old))
        self.assertTrue(self.codes.redeem(new))


class DeviceStoreTest(unittest.TestCase):
    def test_add_replace_remove_and_file_mode(self):
        path = Path(tempfile.mkdtemp()) / "cc" / "devices.json"
        store = devices.DeviceStore(path)
        store.add("Pixel", "aa" * 32)
        self.assertEqual(0o600, stat.S_IMODE(path.stat().st_mode))
        self.assertEqual(0o700, stat.S_IMODE(path.parent.stat().st_mode))
        store.add("Pixel", "bb" * 32)
        self.assertEqual("bb" * 32, store.secret("Pixel"))
        self.assertTrue(store.remove("Pixel"))
        self.assertFalse(store.remove("Pixel"))
        self.assertIsNone(store.secret("Pixel"))


class VerifierTest(unittest.TestCase):
    def setUp(self):
        self.store = devices.DeviceStore(Path(tempfile.mkdtemp()) / "devices.json")
        self.store.add("Pixel", "cc" * 32)
        self.now = 1_700_000_000
        self.v = devices.Verifier(self.store, clock=lambda: self.now)

    def headers(self, ts=None, nonce="a" * 32, secret="cc" * 32, path="/api/v1/info"):
        ts = str(self.now if ts is None else ts)
        return {"X-CC-Device": "Pixel", "X-CC-Timestamp": ts, "X-CC-Nonce": nonce,
                "X-CC-Signature": devices.signature(secret, "GET", path, ts, nonce, b"")}

    def test_accepts_within_skew_and_rejects_outside(self):
        self.assertEqual("Pixel", self.v.verify("GET", "/api/v1/info", self.headers(ts=self.now - 59, nonce="b" * 32), b""))
        with self.assertRaises(devices.AuthError) as e:
            self.v.verify("GET", "/api/v1/info", self.headers(ts=self.now + 61), b"")
        self.assertEqual("skew", e.exception.code)

    def test_nonce_is_forgotten_after_the_window(self):
        self.v.verify("GET", "/api/v1/info", self.headers(), b"")
        with self.assertRaises(devices.AuthError):
            self.v.verify("GET", "/api/v1/info", self.headers(), b"")
        self.now += devices.NONCE_TTL + 1
        # Its timestamp is now stale anyway: a replay can't come back after the cache forgets it.
        with self.assertRaises(devices.AuthError) as e:
            self.v.verify("GET", "/api/v1/info", self.headers(ts=self.now - devices.NONCE_TTL - 1), b"")
        self.assertEqual("skew", e.exception.code)

    def test_malformed_headers(self):
        h = self.headers()
        h["X-CC-Signature"] = "zz"
        with self.assertRaises(devices.AuthError) as e:
            self.v.verify("GET", "/api/v1/info", h, b"")
        self.assertEqual("bad_signature", e.exception.code)


if __name__ == "__main__":
    unittest.main()
