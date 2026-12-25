"""Gate regressions: old exports, unrelated sessions and smoke cannot grant a pass."""
from pathlib import Path
import unittest
from types import SimpleNamespace
from unittest.mock import Mock, patch

from scripts.device_test.adb_driver import AdbDeviceDriver
from scripts.device_test.business import evaluate, fresh_rows, title_search, choose_provider, observed_increment, library_card, choose_edition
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

    def test_movie_version_requires_line_and_focused_size(self):
        def button(tag, text, y, focus=False):
            return SimpleNamespace(short_id=tag, text=text, center=(50, y), focused=focus,
                                   bounds=(0, y-15, 100, y+15))
        menu = button("source-node-menu", "Node A", 20)
        line = button("source-line-3", "third", 60, True)
        other = button("episode-6", "[19.47GB]other", 100, True)
        target = button("episode-7", "[19.95GB]movie", 140, True)
        d = Mock()
        d.dump_ui.side_effect = [[menu, line], [line], [other], [target]]
        self.assertIs(choose_edition(d, "Node A", "third", "19.95GB"), target)
        d.dump_ui.side_effect = [[menu, line], [line], [other], [other], [other]]
        self.assertIsNone(choose_edition(d, "Node A", "third", "19.95GB"))
        d.dump_ui.side_effect = [[menu, line], [line], [target, button("episode-8", "[19.95GB]b", 180)]]
        self.assertIsNone(choose_edition(d, "Node A", "third", "19.95GB"))
        d.dump_ui.side_effect = [[menu, line]]
        self.assertIsNone(choose_edition(d, "Node B", "third", "19.95GB"))

    def test_target_cannot_be_fulfilled_by_later_library_sessions(self):
        self.journey.update(target_start_ms=10, target_end_ms=90)
        for session in ("one", "two"):
            for event in ("SELECTION_STARTED", "FIRST_VIDEO_FRAME", "SUSTAINED_PLAYBACK"):
                self.add(event, session, at=100)
        self.assertFalse(self.checks()["CAT-04"])
        for event in ("SELECTION_STARTED", "FIRST_VIDEO_FRAME", "SUSTAINED_PLAYBACK"):
            self.add(event, "target", at=20)
        self.assertTrue(self.checks()["CAT-04"])
        self.journey["require_target_window"] = True
        self.assertFalse(self.checks()["CAT-04"])
        for tick in range(13):
            self.add("RENDER_PROGRESS", "target", at=tick+25, POSITION_MS=tick*5000,
                     VIDEO_FRAMES=tick, AUDIO_BUFFERS=tick)
        self.assertTrue(self.checks()["CAT-04"])
        self.journey["target_episode_index"] = 6
        self.assertFalse(self.checks()["CAT-04"])
        next(r for r in self.rows["playback.jsonl"] if r["session"] == "target" and
             r["event"] == "SELECTION_STARTED")["fields"]["EPISODE_INDEX"] = 6
        self.assertTrue(self.checks()["CAT-04"])

    def test_query_timings_never_merge_unattributed_ipc_into_one_provider(self):
        from scripts.device_test.analyzers import analyze_search_coverage
        self.add("SEARCH_RETURNED", MS=11)
        self.add("SPIDER_PROCESS_EXITED", file="detail_nodes")
        for i, ms in enumerate((30, 20)):
            self.add("NODE_QUERY_RETURNED", file="node_search_coverage", MS=ms)
            self.rows["node_search_coverage.jsonl"][-1]["object"] = str(i)
        result = analyze_search_coverage({"jsonl": self.rows})
        self.assertEqual(1, result["worker_exits"])
        self.assertEqual([30, 20], [x["max_ms"] for x in result["top_10_slow_nodes"]])
        self.assertEqual(1, result["per_node_search_ms"]["samples"])

    def test_repeat_query_counts_exclude_aliases_and_new_sessions(self):
        from scripts.device_test.analyzers import analyze_search_coverage
        for sid, alias in (("a", 0), ("a", 0), ("a", 1), ("b", 0)):
            self.add("NODE_QUERY_RETURNED", sid, file="node_search_coverage", ALIAS=alias, MS=500)
            self.rows["node_search_coverage.jsonl"][-1]["object"] = "node"
        result = analyze_search_coverage({"jsonl": self.rows})
        self.assertEqual(1, result["repeat_primary_queries"])
        self.assertEqual(2, result["max_primary_queries_per_node_session"])

    def test_stuck_video_and_unselected_dv5_stay_on_their_own_sessions(self):
        from scripts.device_test.analyzers import analyze_playback_sessions
        self.add("FIRST_VIDEO_FRAME")
        self.add("STARTUP_PROGRESS", VIDEO_IN=77, AUDIO_IN=0, EXTRA="untrusted")
        self.add("MKV_TRACK_GAP", READS=512, VIDEO_US=123, AUDIO_US=5)
        self.add("STREAM_BUFFER_TARGET", HEAP=201326592, BYTES=50331648)
        self.add("MKV_VIDEO_DRAINED", BYTES=376488995)
        self.add("MKV_VIDEO_DRAINED", BYTES=128)
        self.add("SHORT_BUFFER_LOAD_STOP", ALLOCATED=144179200)
        self.add("PLAYER_STUCK", TYPE=0)
        self.add("SELECTION_STARTED", "two")
        self.add("VIDEO_TRACK", "two", SELECTED=0,
                 evidence={"mime":"video/dolby-vision", "codecProfileLevel":"dvhe.05.06"})
        first, second = analyze_playback_sessions({"jsonl": self.rows})["sessions"]
        self.assertTrue(first["first_frame"])
        self.assertFalse(first["sustained"] or first["unselected_dv5"])
        self.assertEqual(0, first["stuck_type"])
        self.assertEqual(144179200, first["short_buffer_load_stop_bytes"])
        self.assertEqual({"VIDEO_IN":77, "AUDIO_IN":0}, first["last_startup_progress"])
        self.assertEqual(512, first["last_mkv_gap"]["READS"])
        self.assertEqual(50331648, first["stream_buffer_target_bytes"])
        self.assertEqual(376488995, first["mkv_max_observed_queued_bytes"])
        self.assertIsNone(second["stream_buffer_target_bytes"])
        self.assertEqual(0, second["mkv_max_observed_queued_bytes"])
        self.assertTrue(second["unselected_dv5"])
        self.assertEqual({}, second["last_startup_progress"])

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
        self.add("SEEK_RELEASE", GESTURE=5, HELD_MS=2300, TICKS=40, TOTAL_SEEKS=1, PREVIEW_SEEKS=0, REVERSALS=0)
        self.add("PLAYER_BACK_PROMPT", file="focus")
        self.add("PLAYER_BACK_EXIT", file="focus", at=2200)
        self.assertFalse(self.checks()["CAT-07"])
        self.add("PLAYER_BACK_EXIT", file="focus", at=600)
        self.assertFalse(self.checks()["CAT-07"])
        self.add("SEEK_FIRST_FRAME", GESTURE=5, PLAY_WHEN_READY=1, MS=481, session="other")
        self.assertFalse(self.checks()["CAT-07"])
        self.add("SEEK_FIRST_FRAME", GESTURE=5, PLAY_WHEN_READY=1, MS=481)
        self.assertTrue(self.checks()["CAT-07"])

    def test_library_title_requires_a_unique_work(self):
        def item(key, label):
            return [Mock(short_id=key, text="", content_desc="", bounds=(1,2,10,20)),
                    Mock(short_id="label", text=label, content_desc="", center=(5,6))]
        group = item("my-history-personal-index:a", "同名剧")
        self.assertIsNone(library_card(group, "另一部"))
        self.assertIs(group[0], library_card(group, "同名剧"))
        self.assertIsNone(library_card(group + item("card-personal-index:b", "同名剧"), "同名剧"))

    def test_passive_scan_requires_growth_of_the_same_work_and_file_count(self):
        self.add("PROJECTION_FILES", file="personal", COUNT=28, at=100)
        self.add("PERSONAL_WORK_PROJECTED", file="grouping", EPISODES=3, VERSIONS=6, PARTS=2, at=110)
        self.add("SCAN_COMPLETE", file="personal", at=150)
        self.add("PERSONAL_WORK_PROJECTED", file="grouping", EPISODES=4, VERSIONS=8, PARTS=2, at=160)
        old, new = self.rows["grouping.jsonl"]
        old["object"], new["object"] = "a", "b"
        self.add("PROJECTION_FILES", file="personal", COUNT=30, at=162)
        self.assertFalse(observed_increment(self.rows))
        new["object"] = "a"
        self.assertTrue(observed_increment(self.rows))
        self.rows["personal.jsonl"][-1]["fields"]["COUNT"] = 28
        self.assertFalse(observed_increment(self.rows))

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

    def test_ambiguous_provider_is_never_selected(self):
        driver = Mock()
        menu = Mock(short_id="source-node-menu", center=(50,50))
        driver.wait_for.return_value = (True, [menu])
        driver.dump_ui.return_value = [Mock(text="A HD",bounds=(1,2,3,4)), Mock(text="A 4K",bounds=(2,3,4,5))]
        self.assertFalse(choose_provider(driver, "A"))
        driver.tap.assert_called_once_with(50,50)
        driver.key.assert_called_once_with("BACK")

    @patch("scripts.device_test.business.run_input_helper")
    def test_title_and_card_must_both_match(self, helper):
        card = "card-tmdb-tv-343700"
        driver = Mock()
        nodes = [Mock(short_id=tag, text=text, center=(10,10)) for tag, text in (
            ("search",""), ("search-input","穹顶之上"), ("search-filter-全部","全部"),
            (card, ""), ("poster-title-tmdb-tv-343700","穹顶之下"))]
        driver.wait_for.side_effect = lambda fn, **options: (bool(fn(nodes)), nodes)
        driver.shell.return_value = ""
        self.assertIsNone(title_search(driver,"穹顶之上",card))
        nodes[-1].text = "穹顶之上"
        self.assertIs(nodes[3], title_search(driver,"穹顶之上",card))
        helper.assert_called_with(driver,"穹顶之上")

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
