"""Gate regressions: old exports, unrelated sessions and smoke cannot grant a pass."""
from pathlib import Path
import unittest
from unittest.mock import Mock, patch

from scripts.device_test.adb_driver import AdbDeviceDriver
from scripts.device_test.business import evaluate, fresh_rows
from scripts.device_test.dav_fixture import LibraryAudit, serve_fixture
from scripts.device_test.redact import redact_text
from scripts.device_test.cli import main
from scripts.device_test.suites import matches_delivery


class BusinessTests(unittest.TestCase):
    def setUp(self):
        self.rows = {}
        self.journey = {"samples": [{"foreground": True, "pss_kib": 300000}],
                        "focus": True, "back": True, "season_sync": True}
        self.audit = LibraryAudit()

    def add(self, kind, session="one", file="playback", evidence=None, at=100, **fields):
        self.rows.setdefault(file + ".jsonl", []).append(
            {"event": kind, "session": session, "fields": fields, "evidence": evidence or {},
             "wallMs": at, "elapsedMs": at})

    def checks(self, suite="full", log=""):
        return evaluate(self.rows, self.journey, suite, self.audit, True, True, log, True)["checks"]

    @patch("scripts.device_test.suites.subprocess.run")
    @patch("scripts.device_test.suites.subprocess.check_output")
    def test_ancestor_allowed_for_host_changes_only(self, diff, _merge):
        diff.return_value = "scripts/device_test/business.py\nHANDOFF.md\n"
        self.assertTrue(matches_delivery("a"*40, "b"*40))
        diff.return_value = "android-tv/app/src/main/AndroidManifest.xml"
        self.assertFalse(matches_delivery("a"*40, "b"*40))
        self.assertFalse(matches_delivery("unknown", "unknown"))

    def test_old_and_empty_evidence_fails_both_suites(self):
        self.add("FIRST_VIDEO_FRAME")
        self.rows = fresh_rows({"jsonl": self.rows}, 101)
        for suite in ("full", "p0-media"):
            checks = self.checks(suite)
            self.assertFalse(checks["CAT-02"])
            self.assertFalse(checks["CAT-04"])
            self.assertFalse(checks["CAT-08"])
            self.assertFalse(checks["CAT-10"])

    def test_4k_requires_continuous_rendering_and_audio_for_each_session(self):
        self.add("MEDIA_FIRST_BYTE", file="personal")
        for session in ("one", "two", "three"):
            for event in ("PLAYBACK_INITIALIZING", "FIRST_VIDEO_FRAME", "SUSTAINED_PLAYBACK",
                          "VIDEO_DECODER_INPUT"):
                self.add(event, session)
            self.add("DECODED_VIDEO_SIZE", session, HEIGHT=2160)
            for track, name in (("AUDIO", "ffmpeg-flac"), ("VIDEO", "OMX.MS.avc")):
                self.add("DECODER_INITIALIZED", session, evidence={"track": track, "name": name})
            for tick in range(13):
                self.add("RENDER_PROGRESS", session, POSITION_MS=tick*5000, VIDEO_FRAMES=tick,
                         AUDIO_BUFFERS=tick)
        self.add("PLAYBACK_STATE", session="three", STATE=2)
        self.add("REMOTE_SEEK_TAP", session="three", DELTA_MS=10000)
        self.assertTrue(self.checks()["CAT-08"])
        playback = self.rows["playback.jsonl"]
        self.add("PLAYBACK_STATE", STATE=3)
        self.add("PLAYBACK_STATE", STATE=2)
        playback[1:1] = [playback.pop(-2), playback.pop()]
        self.assertFalse(self.checks()["CAT-08"])
        del playback[1:3]
        self.assertFalse(self.checks(log="InsufficientCapacityException")["CAT-08"])
        playback[-3]["fields"]["AUDIO_BUFFERS"] = 11
        self.assertFalse(self.checks()["CAT-08"])
        self.add("PLAYBACK_TERMINAL", evidence={"cancelled": False})
        self.assertFalse(self.checks()["CAT-04"])

    def test_qr_cannot_be_confirmed_by_another_playback_or_a_repeat(self):
        self.journey["attempts"] = 1
        self.add("LEGACY_AUTH_DIALOG_SHOWN", file="authorization", at=100)
        self.add("SUSTAINED_PLAYBACK", session="other", at=130)
        self.assertFalse(self.checks()["CAT-06"])
        self.add("LEGACY_AUTH_DIALOG_CLOSED", file="authorization", at=120)
        self.assertFalse(self.checks()["CAT-06"])
        self.add("SUSTAINED_PLAYBACK", at=135)
        self.assertTrue(self.checks()["CAT-06"])
        self.add("LEGACY_AUTH_DIALOG_SHOWN", file="authorization", at=201)
        self.assertFalse(self.checks()["CAT-06"])

    def test_hold_and_back_window_all_required(self):
        for dt in (-10000, 10000):
            self.add("REMOTE_SEEK_TAP", DELTA_MS=dt)
        self.add("SEEK_RELEASE", HELD_MS=2300, TICKS=40, TOTAL_SEEKS=1, PREVIEW_SEEKS=0, REVERSALS=0)
        self.add("PLAYER_BACK_PROMPT", file="focus")
        self.add("PLAYER_BACK_EXIT", file="focus", at=2200)
        self.assertFalse(self.checks()["CAT-07"])
        self.add("PLAYER_BACK_EXIT", file="focus", at=600)
        self.assertTrue(self.checks()["CAT-07"])

    def test_index_and_network_require_positive_evidence(self):
        self.assertFalse(self.checks()["CAT-09"])
        self.audit.incremental = True
        self.add("PERSONAL_WORK_PROJECTED", file="grouping", EPISODES=8, VERSIONS=8)
        self.assertFalse(self.checks()["CAT-09"])
        self.add("PERSONAL_WORK_PROJECTED", file="grouping", EPISODES=4, VERSIONS=8)
        self.assertTrue(self.checks()["CAT-09"])
        self.audit.recovered = True
        self.assertFalse(self.checks()["CAT-11"])
        self.audit.revoked = True
        self.assertTrue(self.checks()["CAT-11"])

    @patch("scripts.device_test.dav_fixture.time.sleep")
    def test_fixture_add_then_increment_preserves_coordinates(self, _sleep):
        server = Mock(files=["fixture"] * 6, title="HerrinAuditTest")
        audit = LibraryAudit(server)
        def post(route, data):
            if route == "/personal/save":
                self.assertEqual("", data["path"])
                return 200, {"ok": True, "folderId": "test"}
            rows = [{"id": str(i), "season": str(i//4 + 1), "episode": str(i//2%2 + 1)}
                    for i in range(len(server.files))]
            return 200, {"ok": True, "media": rows}
        audit.inspect_library(post)
        self.assertTrue(audit.incremental)
        self.assertEqual((6,8), (audit.before, audit.after))

    def test_fixture_cannot_write_to_real_package(self):
        with self.assertRaisesRegex(ValueError, "ISOLATED_PACKAGE"):
            with serve_fixture(AdbDeviceDriver("test", "/bin/echo"), Path("unused")):
                self.fail()

    def test_sensitive_headers_and_json_are_removed(self):
        text = redact_text('Cookie: first=x; private=other\n{"session":"do-not-retain"}')
        self.assertNotIn("private=other", text)
        self.assertNotIn("do-not-retain", text)

    @patch("scripts.device_test.cli.resolve_adb", return_value="/bin/echo")
    @patch("scripts.device_test.cli.list_devices", return_value=[{"serial": "test", "state": "device"}])
    @patch("scripts.device_test.cli.AdbDeviceDriver")
    @patch("scripts.device_test.cli.run_suite_workflow")
    def test_failed_reports_exit_nonzero(self, workflow, driver, *_):
        driver.return_value.collect_device_and_package_info.return_value = {"installed_package": {}}
        workflow.return_value = (Mock(read_text=lambda: '{"suite_result":{"passed":false}}'), "report.md")
        self.assertEqual(1, main(["--suite", "full"]))
