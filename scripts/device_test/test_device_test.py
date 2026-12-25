"""Offline unit tests for scripts/device_test safety guards, ABI selection, and redaction."""
from __future__ import annotations

import hashlib
import unittest
from pathlib import Path

from scripts.device_test.adb_driver import AdbDeviceDriver, parse_gfxinfo
from scripts.device_test.apk_guard import ApkInfo, classify_variant, verify_safe_overwrite
from scripts.device_test.redact import redact_text, redact_value


class DeviceTestInfraUnitTest(unittest.TestCase):
    def test_redacts_tokens_cookies_webdav_and_private_urls(self) -> None:
        raw = (
            "GET https://admin:SuperSecretPass@192.168.31.10:5244/dav/Shows/Expanse.mkv "
            "Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NSJ9.abcdef123456 "
            "Cookie: BDUSS=secret_bduss_value; STOKEN=abc123 "
            "http://www.饭太硬.net/tv "
            "https://d1.baidupcs.com/file/abcdef?fin=movie.mkv&sign=xyz999"
        )
        out = redact_text(raw)
        self.assertNotIn("SuperSecretPass", out)
        self.assertNotIn("eyJhbGciOiJIUzI1NiJ9", out)
        self.assertNotIn("secret_bduss_value", out)
        self.assertNotIn("xyz999", out)
        self.assertNotIn("192.168.31.10", out)
        self.assertIn("http://www.饭太硬.net/tv", out)
        self.assertIn("*.baidupcs.com/<MEDIA_URL_REDACTED>", out)

    def test_redact_value_masks_sensitive_dict_keys(self) -> None:
        cleaned = redact_value({"password": "p1", "x-herrin-session": "s1", "safe": "ok"})
        self.assertEqual(cleaned["password"], "<REDACTED>")
        self.assertEqual(cleaned["safe"], "ok")

    def test_signature_mismatch_aborts_install(self) -> None:
        cand = ApkInfo(
            path=Path("/tmp/a.apk"),
            size_bytes=100,
            sha256="a" * 64,
            abis=("arm64-v8a",),
            so_count=5,
            cert_sha256="b" * 64,
            cert_subject="CN=Other",
            signature_scheme="v3",
            variant_class="arm64-v8a",
            package_name="tv.herrin.app",
            version_code=84,
            version_name="0.4.80-alpha",
            debuggable=False,
        )
        with self.assertRaises(ValueError) as ctx:
            verify_safe_overwrite("a" * 64, 83, "tv.herrin.app", cand)
        self.assertIn("SIGNATURE_MISMATCH_ABORT", str(ctx.exception))

    def test_version_downgrade_aborts_install(self) -> None:
        cand = ApkInfo(
            path=Path("/tmp/a.apk"),
            size_bytes=100,
            sha256="a" * 64,
            abis=("arm64-v8a",),
            so_count=5,
            cert_sha256="a" * 64,
            cert_subject="CN=Same",
            signature_scheme="v3",
            variant_class="arm64-v8a",
            package_name="tv.herrin.app",
            version_code=82,
            version_name="0.4.78-alpha",
            debuggable=False,
        )
        with self.assertRaises(ValueError) as ctx:
            verify_safe_overwrite("a" * 64, 83, "tv.herrin.app", cand)
        self.assertIn("VERSION_DOWNGRADE_ABORT", str(ctx.exception))

    def test_adb_driver_blocks_pm_clear_and_uninstall(self) -> None:
        drv = AdbDeviceDriver(serial="fake:5555", adb_bin="/bin/echo")
        for forbidden in ("pm clear tv.herrin.app", "pm uninstall tv.herrin.app"):
            with self.assertRaises(RuntimeError):
                drv.shell(forbidden)

    def test_classify_variant_and_gfxinfo_parser(self) -> None:
        self.assertEqual(classify_variant(["arm64-v8a", "armeabi-v7a"]), "arm-multi")
        self.assertEqual(classify_variant(["arm64-v8a", "x86", "x86_64"]), "universal")
        sample = (
            "Total frames rendered: 1200\n"
            "Janky frames: 48 (4.00%)\n"
            "50th percentile: 9ms\n"
            "90th percentile: 14ms\n"
            "95th percentile: 19ms\n"
            "99th percentile: 32ms\n"
            "Number Missed Vsync: 12\n"
            "Number Slow UI thread: 5\n"
            "Number Slow issue draw commands: 2\n"
        )
        parsed = parse_gfxinfo(sample)
        self.assertEqual(parsed["total_frames"], 1200)
        self.assertEqual(parsed["janky_frames"], 48)
        self.assertEqual(parsed["janky_pct"], 4.0)
        self.assertEqual(parsed["p95_ms"], 19)


if __name__ == "__main__":
    unittest.main()
