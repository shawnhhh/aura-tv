"""Black-box media journeys and fail-closed, per-run device assertions."""
from __future__ import annotations

import collections
import os
from pathlib import Path
import re
import subprocess
import tempfile
import time

from .adb_driver import AdbDeviceDriver, parse_gfxinfo


def device_start_ms(driver):
    # Use the TV clock. Android and the host may have different wall clocks.
    second = int(driver.shell("date +%s", check=True).strip())
    time.sleep(1.05)
    return (second + 1) * 1000


def fresh_rows(diag, since):
    return {name: [r for r in rows if r.get("wallMs", 0) >= since]
            for name, rows in diag["jsonl"].items()}


def hold_right(driver):
    # Older Android 'input keyevent --longpress' issues an immediate UP
    # after the first repeat. Real acceleration needs elapsed preview time.
    home = Path(os.environ.get("ANDROID_HOME", ""))
    api = home / "platforms/android-35/android.jar"
    d8 = home / "build-tools/35.0.0/d8"
    if not api.is_file() or not d8.is_file():
        driver.shell("input keyevent --longpress 22", check=True)
        return
    with tempfile.TemporaryDirectory() as tmp:
        subprocess.run(["javac", "--release", "8", "-cp", api, "-d", tmp,
                        Path(__file__).with_name("HoldRight.java")], check=True, timeout=20)
        jar = Path(tmp) / "hold.jar"
        subprocess.run([d8, "--min-api", "26", "--lib", api, "--output", jar,
                        Path(tmp) / "HoldRight.class"], check=True, timeout=30)
        remote = f"/data/local/tmp/herrin-hold-{os.getpid()}.jar"
        driver.run("push", str(jar), remote)
        try:
            if driver.package + "/" in driver.current_focus():
                driver.shell(f"CLASSPATH={remote} app_process / HoldRight", check=True)
        finally:
            driver.shell(f"rm -f {remote}")


def find(nodes, tag):
    return next((n for n in nodes if n.short_id == tag), None)


def wait_tag(driver, tag, timeout=14):
    _, nodes = driver.wait_for(lambda ns: find(ns, tag), timeout_s=timeout)
    return find(nodes, tag)


def sample(driver):
    mem = driver.shell("dumpsys meminfo " + driver.package)
    total = re.search(r"TOTAL(?: PSS:)?\s+(\d+)", mem)
    return {"pss_kib": int(total[1]) if total else None,
            "gfx": parse_gfxinfo(driver.shell("dumpsys gfxinfo " + driver.package)),
            "foreground": driver.package + "/" in driver.current_focus()}


def select_season(driver, nodes, number):
    tab = find(nodes, f"season-tab-{number}")
    if not tab:
        return False
    driver.tap(*tab.center)
    def synced(ns):
        label = " ".join(n.text + n.content_desc for n in ns)
        return (find(ns, "detail-play-cta") and find(ns, f"season-card-{number}-0")
                and re.search(rf"播放\s*第\s*{number}\s*季\s*第\s*\d+\s*集", label))
    return driver.wait_for(synced, timeout_s=8)[0]


def run_journey(driver: AdbDeviceDriver, duration, full, fixture, card=None):
    result = {"samples": [], "errors": [], "season_sync": False, "back": False,
              "focus": False, "attempts": 0, "subtitle_switches": 0}
    nodes = driver.dump_ui()
    if full:
        def focused():
            return next(((n.short_id, n.bounds) for n in driver.dump_ui()
                         if n.focused and n.bounds[2] > n.bounds[0]), None)
        before = focused()
        # After a LAN export, focus returns to the rightmost Settings icon.
        go, back = ("DPAD_LEFT", "DPAD_RIGHT") if before and before[0] == "settings" else (
            "DPAD_RIGHT", "DPAD_LEFT")
        driver.key(go)
        middle = focused()
        driver.key(back)
        result["focus"] = bool(before and middle and before != middle and focused() == before)
        nodes = driver.dump_ui()

    # Probe a real configured TVBox node independently from the personal library.
    online = next((n for n in nodes if n.short_id.startswith("card-tmdb-tv-")
                   and (not card or not card.startswith("card-tmdb-tv-") or card == n.short_id)), None)
    if online and not fixture:
        driver.tap(*online.center)
        _, detail = driver.wait_for(lambda ns: find(ns, "source-node-menu") and
                                    not find(ns, "source-spinner"), timeout_s=90)
        for option in [n for n in detail if n.short_id.startswith("source-line-")][:3]:
            option = find(driver.dump_ui(), option.short_id)
            if not option:
                continue
            driver.tap(*option.center)
            cta = wait_tag(driver, "detail-play-cta")
            if not cta:
                continue
            result["attempts"] += 1
            driver.tap(*cta.center)
            ok, ns = driver.wait_for(lambda ns: find(ns, "player-root-focus") or
                                     find(ns, "player-error") or driver.detect_cloud_qr_provider(ns),
                                     timeout_s=30)
            if driver.detect_cloud_qr_provider(ns):
                # Let the person at the TV complete provider authorization. No captures.
                ok, ns = driver.wait_for(lambda ns: find(ns, "player-root-focus") and
                                         not driver.detect_cloud_qr_provider(ns), timeout_s=90)
                if not ok:
                    result["errors"].append("PROVIDER_APPROVAL_PENDING")
                    return result
            if ok and find(ns, "player-root-focus"):
                time.sleep(9)
                driver.exit_player_fast()
            if not wait_tag(driver, "film-detail-list", 8):
                break
        if find(driver.dump_ui(), "film-detail-list"):
            driver.key("BACK")
    mine = wait_tag(driver, "nav-我的", 8)
    if mine:
        driver.tap(*mine.center)
    def personal(ns):
        if card and not card.startswith("card-tmdb-tv-"):
            return find(ns, card)
        return next((n for n in ns if n.short_id.startswith("card-personal-index:")), None)
    _, nodes = driver.wait_for(personal, timeout_s=20)
    series = personal(nodes)
    if not series:
        result["errors"].append("PERSONAL_SERIES_NOT_VISIBLE")
        return result
    driver.tap(*series.center)
    _, nodes = driver.wait_for(lambda ns: find(ns, "season-tab-2"), timeout_s=15)
    second = select_season(driver, nodes, 2)
    first = select_season(driver, driver.dump_ui(), 1)
    result["season_sync"] = second and first
    for i, (season, index) in enumerate(((1, 1), (1, 0), (1, 2), (2, 0))):
        if fixture and index == 2:
            continue
        if season == 2:
            select_season(driver, driver.dump_ui(), 2)
        episode = wait_tag(driver, f"season-card-{season}-{index}", 7)
        if not episode:
            result["errors"].append(f"S{season}E{index+1}_NOT_FOUND")
            continue
        driver.tap(*episode.center)
        if not wait_tag(driver, "player-root-focus", 25):
            result["errors"].append(f"S{season}E{index+1}_NO_PLAYER")
            if not find(driver.dump_ui(), "film-detail-list"):
                break
            continue
        # Sample before remote input. A seek cannot stand in for elapsed playback.
        start = time.monotonic()
        while time.monotonic() - start < duration + 14:
            snap = sample(driver)
            result["samples"].append(snap)
            if not snap["foreground"]:
                break
            time.sleep(min(10, max(0, duration + 14 - (time.monotonic()-start))))
        if full and i == 0:
            driver.keys(["DPAD_RIGHT", "DPAD_LEFT"], delay_s=1.5)
            try:
                hold_right(driver)
            except (OSError, subprocess.SubprocessError):
                result["errors"].append("HOLD_FAILED")
            time.sleep(3)
        if not fixture:
            for row in range(2):
                driver.key("DPAD_DOWN")
                button = wait_tag(driver, "transport-subtitle", 5)
                if not button:
                    break
                driver.tap(*button.center)
                search = wait_tag(driver, "subtitle-online-search", 5)
                if search and not row:
                    driver.tap(*search.center)
                candidate = wait_tag(driver, f"online-subtitle-{row}", 12)
                if not candidate:
                    driver.key("BACK")
                    break
                driver.tap(*candidate.center)
                result["subtitle_switches"] += 1
                time.sleep(2)
        driver.exit_player_fast()
        restored = bool(wait_tag(driver, "film-detail-list", 10))
        if i == 0:
            result["back"] = restored
        if not restored:
            result["errors"].append("DETAIL_FOCUS_NOT_RESTORED")
            break
    return result


def evaluate(rows, journey, suite, audit, export_ok, verified, log_text, fixture=False):
    def events(file, name):
        return [r for r in rows.get(file + ".jsonl", []) if r["event"] == name]
    def fields(file, name):
        return [r["fields"] for r in events(file, name)]
    sessions = collections.defaultdict(list)
    for row in rows.get("playback.jsonl", []):
        if row.get("session"):
            sessions[row["session"]].append(row)
    outcomes = []
    for records in sessions.values():
        kinds = {r["event"] for r in records}
        if not kinds.intersection({"SELECTION_STARTED", "PLAYBACK_INITIALIZING"}):
            continue
        def data(name):
            return [r["fields"] for r in records if r["event"] == name]
        def evidence(name):
            return [r.get("evidence", {}) for r in records if r["event"] == name]
        progress = data("RENDER_PROGRESS")
        boot = {"FIRST_VIDEO_FRAME", "SUSTAINED_PLAYBACK"} <= kinds and not any(
            not e.get("cancelled") for e in evidence("PLAYBACK_TERMINAL"))
        video = [e.get("name", "") for e in evidence("DECODER_INITIALIZED") if e.get("track") == "VIDEO"]
        audio = [e.get("name", "") for e in evidence("DECODER_INITIALIZED") if e.get("track") == "AUDIO"]
        height = max((v.get("HEIGHT", 0) for v in data("DECODED_VIDEO_SIZE")), default=0)
        span = progress[-1]["POSITION_MS"]-progress[0]["POSITION_MS"] if progress else 0
        window = progress[:13]
        growth = {key: window[-1][key] - window[0][key] for key in
                  ("POSITION_MS", "VIDEO_FRAMES", "AUDIO_BUFFERS")} if window else {}
        # Count every stall through the measured window. Media3 dispatches
        # BUFFERING synchronously inside seekTo, before REMOTE_SEEK_TAP.
        # Do not include later D-pad exercises in the uninterrupted window.
        states = []
        measured = 0
        for row in records:
            if row["event"] in ("REMOTE_SEEK_TAP", "SEEK_RELEASE"):
                break
            if row["event"] == "RENDER_PROGRESS":
                measured += 1
                if measured == 13:
                    break
            if row["event"] == "PLAYBACK_STATE":
                states.append(row["fields"]["STATE"])
        rebuffer = states[states.index(3):].count(2) if 3 in states else 0
        stable = (measured == 13 and progress[12]["POSITION_MS"] - progress[0]["POSITION_MS"] >= 59000
                  and rebuffer == 0 and
                  all(b["VIDEO_FRAMES"] > a["VIDEO_FRAMES"] and b["AUDIO_BUFFERS"] > a["AUDIO_BUFFERS"]
                      and 2500 <= b["POSITION_MS"] - a["POSITION_MS"] <= 8000
                      for a, b in zip(progress[:12], progress[1:13])))
        outcomes.append({"started": boot, "video": video, "audio": audio, "height": height,
                         "input": bool(data("VIDEO_DECODER_INPUT")), "span_ms": span,
                         "first_window": growth, "progress_samples": len(progress), "rebuffers": rebuffer, "stable": stable})
    good = [s for s in outcomes if s["started"] and s["height"] >= 2160 and s["input"] and s["video"]]
    found = events("node_search_coverage", "NODE_COMPLETED_FOUND")
    confirms = len({r["object"] for r in found if r.get("object") and
                    r["fields"].get("READY", 0) > 0 and r["fields"].get("CONFIRMED", 0) > 0})
    pids = {r["pid"] for segment in rows.values() for r in segment if r.get("component") == "spider"}
    overflow = log_text.count("InsufficientCapacityException") + log_text.count("Buffer too small")
    faults = len(fields("playback", "AUDIO_CODEC_ERROR")) + len(fields("playback", "AUDIO_SINK_ERROR"))
    malformed = sum(f.get("CODE") == 1004 for f in fields("playback", "PLAYBACK_ERROR"))
    blocked = len(events("playback", "ADDRESS_LISTENER_UNATTRIBUTED"))
    # A different WebDAV or TVBox playback after a cancelled QR must never
    # count as authorization success. Require the provider's own close event
    # and sustained rendering on this attempt or its explicit retry.
    auth = rows.get("authorization.jsonl", [])
    dialogs = {"LEGACY_AUTH_DIALOG_SHOWN": "LEGACY_AUTH_DIALOG_CLOSED",
               "AUTH_WINDOW_SHOWN": "AUTH_PROVIDER_RESPONSE_RECEIVED"}
    shown = [r for r in auth if r["event"] in dialogs]
    linked = False
    if len(shown) == 1 and shown[0].get("session"):
        prompt = shown[0]
        sid = prompt["session"]
        closes = [r["wallMs"] for r in auth if r["event"] == dialogs[prompt["event"]] and
                  r.get("session") == sid and r["wallMs"] >= prompt["wallMs"]]
        if closes:
            children = {r.get("session") for r in events("playback", "SELECTION_STARTED")
                        if r.get("parentSession") == sid and r["wallMs"] >= min(closes)}
            linked = any(r.get("session") and r["session"] in children | {sid} and
                         r["wallMs"] > min(closes) for r in events("playback", "SUSTAINED_PLAYBACK"))
    checks = {
        "delivery": verified and export_ok,
        "CAT-02": confirms >= 2 and len(pids) == 1 and bool(fields("playback", "SEARCH_RETURNED")),
        "CAT-03": journey.get("season_sync", False),
        "CAT-04": len(outcomes) >= 2 and all(s["started"] for s in outcomes) and not malformed and not blocked,
        "CAT-05": bool(good) and all(s["height"] >= 480 and s["input"] and any(
            re.match(r"^(?:omx|c2)\.(?!google\.|android\.|ffmpeg\.)", n, re.I) for n in s["video"])
            for s in outcomes),
        "CAT-06": journey.get("attempts", 0) > 0 and not blocked and
                  len(shown) == 1 and linked,
        "CAT-08": len([s for s in good if s["stable"]]) >= (3 if fixture else 4)
                  and bool(events("personal", "MEDIA_FIRST_BYTE")) and not overflow and not faults
                  and any("flac" in n.lower() and "ffmpeg" in n.lower() for s in good for n in s["audio"]),
        "CAT-10": journey.get("subtitle_switches", 0) >= 2 and
                  len({r["session"] for r in events("subtitles", "ONLINE_SUBTITLE_ATTACHED")
                       if r["fields"].get("RELOAD") == 0}) >= 2 and
                  bool(events("subtitles", "RESTORE_MATCH")) and "exceptions.jsonl" in rows
                  and not events("subtitles", "ONLINE_SUBTITLE_APPLY_FAILED"),
        "stability": bool(journey.get("samples")) and all(s["foreground"] and s["pss_kib"]
                    for s in journey["samples"]) and not journey.get("errors")
                    and not re.search(r"FATAL EXCEPTION|ANR in tv\.herrin\.app|OutOfMemoryError", log_text),
    }
    if suite == "full":
        taps = {f.get("DELTA_MS") for f in fields("playback", "REMOTE_SEEK_TAP")}
        holds = fields("playback", "SEEK_RELEASE")
        backs = any(0 < b["elapsedMs"]-a["elapsedMs"] <= 2000
                    for a in events("focus", "PLAYER_BACK_PROMPT") for b in events("focus", "PLAYER_BACK_EXIT"))
        checks.update({
            "CAT-07": journey.get("focus", False) and journey.get("back", False) and backs
                      and {-10000, 10000} <= taps and any(
                          h.get("HELD_MS", 0) >= 1500 and h.get("TICKS", 0) > 5 and
                          h.get("PREVIEW_SEEKS") == 0 and h.get("TOTAL_SEEKS") == 1 and
                          h.get("REVERSALS") == 0 for h in holds),
            "CAT-09": audit.incremental and any(g.get("EPISODES") == 4 and g.get("VERSIONS") == 8
                      for g in fields("grouping", "PERSONAL_WORK_PROJECTED")),
            "CAT-11": audit.recovered and audit.revoked and export_ok,
        })
    return {"checks": checks, "metrics": {"sessions": outcomes, "confirmed_nodes": confirms,
            "spider_pids": len(pids), "capacity_log_lines": overflow, "audio_errors": faults,
            "code_1004": malformed, "listener_denied": blocked,
            "index_before": audit.before, "index_after": audit.after,
            "network_recovered": audit.recovered, "session_revoked": audit.revoked}}
