"""Black-box media journeys and fail-closed, per-run device assertions."""
from __future__ import annotations

import collections
import os
from pathlib import Path
import re
import subprocess
import shlex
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


def run_input_helper(driver, title=None):
    # Older Android 'input keyevent --longpress' issues an immediate UP
    # after the first repeat. Real acceleration needs elapsed preview time.
    home = Path(os.environ.get("ANDROID_HOME", ""))
    api = home / "platforms/android-35/android.jar"
    d8 = home / "build-tools/35.0.0/d8"
    if not api.is_file() or not d8.is_file():
        if title is not None:
            raise ValueError("ANDROID_SDK_REQUIRED")
        driver.shell("input keyevent --longpress 22", check=True)
        return
    helper = "SearchTitle" if title is not None else "HoldRight"
    libs = [api]
    if title is not None:
        libs.extend((api.parent/"uiautomator.jar", api.parent/"optional/android.test.base.jar"))
    with tempfile.TemporaryDirectory() as tmp:
        subprocess.run(["javac", "--release", "8", "-cp", os.pathsep.join(map(str, libs)), "-d", tmp,
                        Path(__file__).with_name(helper+".java")], check=True, timeout=20)
        jar = Path(tmp) / "input.jar"
        subprocess.run([d8, "--min-api", "26", *(x for lib in libs for x in ("--lib", lib)),
                        "--output", jar, *Path(tmp).rglob("*.class")], check=True, timeout=30)
        remote = f"/data/local/tmp/herrin-{helper}-{os.getpid()}.jar"
        driver.run("push", str(jar), remote)
        try:
            if driver.package + "/" not in driver.current_focus():
                raise ValueError("APP_NOT_FOCUSED")
            if title is None:
                driver.shell(f"CLASSPATH={remote} app_process / HoldRight", check=True)
            else:
                response = driver.shell(f"uiautomator runtest {remote} -c tv.herrin.audit.SearchTitle "
                                        f"-e target {driver.package} -e title {shlex.quote(title)}", timeout=35)
                if "OK (1 test)" not in response:
                    raise ValueError("SEARCH_INPUT_FAILED")
        finally:
            driver.shell(f"rm -f {remote}")


def hold_right(driver):
    run_input_helper(driver)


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


def title_search(driver, title, card):
    search = wait_tag(driver, "search")
    if not search:
        return None
    driver.tap(*search.center)
    field = wait_tag(driver, "search-input")
    if not field:
        return None
    driver.tap(*field.center)
    def keyboard():
        return "mInputShown=true" in driver.shell("dumpsys input_method | grep mInputShown")
    if not keyboard():
        driver.key("OK", 0.9)
    try:
        run_input_helper(driver, title)
    finally:
        if keyboard():
            driver.key("BACK", 0.8)
    all_types = wait_tag(driver, "search-filter-全部")
    if all_types:
        driver.tap(*all_types.center)
    def exact(ns):
        entry = find(ns, "search-input")
        label = find(ns, "poster-title-" + card.removeprefix("card-"))
        return entry and entry.text == title and label and label.text == title and find(ns, card)
    # Film results can occupy the entire first row. A series must still
    # match the requested card and title after each category change.
    categories = ("全部", "电影") if card.startswith("card-tmdb-movie-") else ("全部", "剧集", "动漫")
    for category in categories:
        if category != "全部":
            button = wait_tag(driver, "search-filter-" + category, 4)
            if not button:
                continue
            driver.tap(*button.center)
        ok, ns = driver.wait_for(exact, timeout_s=10 if category == "全部" else 5)
        if ok:
            return find(ns, card)
    return None


def choose_provider(driver, name):
    menu = wait_tag(driver, "source-node-menu", 10)
    if not menu:
        return False
    driver.tap(*menu.center)
    options = [n for n in driver.dump_ui() if name in n.text and n.bounds[3] > n.bounds[1]]
    if len(options) != 1:
        driver.key("BACK")
        return False
    driver.tap(*options[0].center)
    def selected(ns):
        button = find(ns, "source-node-menu")
        return button and any(name in n.text and abs(n.center[1]-button.center[1]) < 48 for n in ns)
    return driver.wait_for(selected, timeout_s=9)[0]


def labelled_controls(nodes, prefix, match):
    for control in nodes:
        if not control.short_id.startswith(prefix):
            continue
        left, top, right, bottom = control.bounds
        if any(left <= child.center[0] < right and top <= child.center[1] < bottom
               and match(child.text) for child in nodes):
            yield control


def choose_edition(driver, provider, line, edition):
    # The line and edition rails may start below the fold. Follow actual
    # focus until the selected line is visible, then check the file label.
    for _ in range(7):
        ns = driver.dump_ui()
        options = list(labelled_controls(ns, "source-line-", lambda text: text == line))
        if options:
            if len(options) != 1 or not any(labelled_controls(
                    ns, "source-node-menu", lambda text: provider in text)):
                return None
            driver.tap(*options[0].center)
            break
        driver.key("DPAD_DOWN", .55)
    else:
        return None
    seen = set()
    confirmed = False
    rewinding = True
    for _ in range(60):
        ns = driver.dump_ui()
        focused = next((n for n in ns if n.focused), None)
        if not focused:
            if seen:
                return None
            # Compose clears focus in touch mode. Switch back to D-pad before
            # requiring the active line and focused edition.
            driver.key("DPAD_DOWN", .6)
            continue
        if focused.short_id.startswith("source-line-"):
            confirmed = focused in labelled_controls(ns, "source-line-", lambda text: text == line)
            if not confirmed:
                return None
            # Select via OK so the touch focus alone cannot identify the active line.
            driver.key("OK", .6)
        if focused.short_id.startswith("episode-"):
            if not confirmed:
                return None
            versions = list(labelled_controls(ns, "episode-", lambda text: text.startswith("["+edition+"]")))
            if len(versions) > 1:
                return None
            if focused in versions:
                return focused
            # Focus may have been restored past the target after a failed
            # playback. Start from the left edge before sweeping the rail.
            if rewinding and (find(ns, "episode-1") or focused.short_id in seen):
                rewinding = False
                seen.clear()
            if focused.short_id in seen:
                return None
            seen.add(focused.short_id)
            if versions:
                rewinding = versions[0].center[0] < focused.center[0]
            driver.key("DPAD_LEFT" if rewinding else "DPAD_RIGHT", .32)
        else:
            driver.key("DPAD_DOWN", .6)
    return None


def library_card(ns, title):
    # Both the history and library rails may reference the same work. Refuse
    # distinct same-title works rather than opening an unrelated edition.
    matches = {}
    for node in ns:
        key = node.short_id.removeprefix("my-history-").removeprefix("my-favorites-").removeprefix("card-")
        if not key.startswith("personal-index:"):
            continue
        x, y, right, bottom = node.bounds
        if any((child.text == title or child.content_desc == title)
               and x <= child.center[0] <= right and y <= child.center[1] <= bottom for child in ns):
            matches.setdefault(key, node)
    return next(iter(matches.values())) if len(matches) == 1 else None


def run_journey(driver: AdbDeviceDriver, duration, full, fixture, card=None, title=None, provider=None,
                library_title=None, line=None, edition=None):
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
    if title:
        online = title_search(driver, title, card)
        if not online:
            result["errors"].append("TITLE_OR_CARD_NOT_FOUND")
    if online and not fixture:
        driver.tap(*online.center)
        _, detail = driver.wait_for(lambda ns: find(ns, "source-node-menu") and
                                    not find(ns, "source-spinner"), timeout_s=90)
        if provider:
            confirmed = choose_provider(driver, provider)
            if not confirmed:
                result["errors"].append("PROVIDER_NOT_FOUND")
            options = [None] if confirmed else []
        else:
            options = [n for n in detail if n.short_id.startswith("source-line-")][:3]
        for option in options:
            if option is not None:
                option = find(driver.dump_ui(), option.short_id)
                if not option:
                    continue
                driver.tap(*option.center)
            cta = (choose_edition(driver, provider, line, edition) if edition
                   else wait_tag(driver, "detail-play-cta"))
            if not cta:
                result["errors"].append("LINE_OR_EDITION_NOT_FOUND" if edition else "PLAY_CTA_NOT_FOUND")
                continue
            if provider:
                # Android 9 reports whole seconds. Include this second so OK
                # events acknowledged immediately stay in the measured window.
                result["target_start_ms"] = device_start_ms(driver) - 1000
                result["require_target_window"] = bool(edition and duration >= 60)
                if edition and cta.short_id.removeprefix("episode-").isdigit():
                    result["target_episode_index"] = int(cta.short_id.removeprefix("episode-"))
            result["attempts"] += 1
            if edition:
                driver.key("OK")
            else:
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
                if edition:
                    end = time.monotonic() + duration + 15
                    while time.monotonic() < end:
                        if not find(driver.dump_ui(), "player-root-focus"):
                            break
                        time.sleep(min(5, max(0, end - time.monotonic())))
                else:
                    time.sleep(20 if provider else 9)
                if find(driver.dump_ui(), "player-root-focus"):
                    driver.exit_player_fast()
            elif provider:
                result["errors"].append("TARGET_PLAYER_NOT_REACHED")
            if provider:
                result["target_end_ms"] = device_start_ms(driver)
            if not wait_tag(driver, "film-detail-list", 8):
                break
        if find(driver.dump_ui(), "film-detail-list"):
            driver.key("BACK")
    if title and find(driver.dump_ui(), "search-input"):
        driver.key("BACK", 0.8)
    mine = wait_tag(driver, "nav-我的", 8)
    if mine:
        driver.tap(*mine.center)
    def personal(ns):
        if library_title:
            return library_card(ns, library_title)
        if card and not card.startswith("card-tmdb-"):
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
            except (OSError, ValueError, subprocess.SubprocessError):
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


def observed_increment(rows):
    """Observe an ordinary scan without modifying a configured personal library."""
    counts = [r for r in rows.get("personal.jsonl", ()) if r["event"] == "PROJECTION_FILES"]
    scans = [r for r in rows.get("personal.jsonl", ()) if r["event"] == "SCAN_COMPLETE"]
    works = collections.defaultdict(list)
    for row in rows.get("grouping.jsonl", ()):
        if (row["event"] == "PERSONAL_WORK_PROJECTED" and row.get("object") and
                not row.get("evidence", {}).get("conflictingLocalIdentities", False)):
            works[row["object"]].append(row)
    for versions in works.values():
        if len(versions) < 2:
            continue
        old, new = min(versions, key=lambda r: r["wallMs"]), max(versions, key=lambda r: r["wallMs"])
        before, after = old["fields"], new["fields"]
        episodes = after.get("EPISODES", 0) - before.get("EPISODES", 0)
        added = after.get("VERSIONS", 0) - before.get("VERSIONS", 0)
        if not (episodes > 0 and added >= episodes and after.get("PARTS", 0) >= 2 and
                after["EPISODES"] >= 4 and after["VERSIONS"] >= 8 and
                after["VERSIONS"] > after["EPISODES"] and before.get("EPISODES", 0) > 0):
            continue
        for scan in scans:
            if not old["wallMs"] < scan["wallMs"] <= new["wallMs"]:
                continue
            previous = [r["fields"]["COUNT"] for r in counts if r["wallMs"] < scan["wallMs"]]
            current = [r["fields"]["COUNT"] for r in counts if r["wallMs"] >= scan["wallMs"]]
            if previous and current and current[-1] - previous[-1] >= added:
                return True
    return False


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
    stable_sessions = set()
    for session_id, records in sessions.items():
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
        if boot and stable:
            stable_sessions.add(session_id)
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
    # A successful WebDAV session cannot satisfy the requested online edition.
    if journey.get("target_start_ms"):
        start = journey["target_start_ms"]
        end = journey.get("target_end_ms", 0)
        episode_index = journey.get("target_episode_index")
        targets = {r.get("session") for r in events("playback", "SELECTION_STARTED")
                   if r.get("session") and start <= r["wallMs"] < end and
                   (episode_index is None or r["fields"].get("EPISODE_INDEX") == episode_index)}
        if journey.get("require_target_window"):
            targets &= stable_sessions
        target_ok = any({"FIRST_VIDEO_FRAME", "SUSTAINED_PLAYBACK"} <= {
            r["event"] for r in sessions[sid] if start <= r["wallMs"] < end} for sid in targets)
    else:
        target_ok = True
    checks = {
        "delivery": verified and export_ok,
        "CAT-02": confirms >= 2 and len(pids) == 1 and bool(fields("playback", "SEARCH_RETURNED")),
        "CAT-03": journey.get("season_sync", False),
        "CAT-04": target_ok and len(outcomes) >= 2 and all(s["started"] for s in outcomes) and not malformed and not blocked,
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
        rendered = {(r.get("session"), r["fields"].get("GESTURE"))
                    for r in events("playback", "SEEK_FIRST_FRAME")
                    if r["fields"].get("PLAY_WHEN_READY") == 1 and 0 <= r["fields"].get("MS", -1) < 5000}
        holds = [r["fields"] for r in events("playback", "SEEK_RELEASE")
                 if r["fields"].get("GESTURE") is not None and
                 (r.get("session"), r["fields"]["GESTURE"]) in rendered]
        backs = any(0 < b["elapsedMs"]-a["elapsedMs"] <= 2000
                    for a in events("focus", "PLAYER_BACK_PROMPT") for b in events("focus", "PLAYER_BACK_EXIT"))
        checks.update({
            "CAT-07": journey.get("focus", False) and journey.get("back", False) and backs
                      and {-10000, 10000} <= taps and any(
                          h.get("HELD_MS", 0) >= 1500 and h.get("TICKS", 0) > 5 and
                          h.get("PREVIEW_SEEKS") == 0 and h.get("TOTAL_SEEKS") == 1 and
                          h.get("REVERSALS") == 0 for h in holds),
            "CAT-09": (audit.incremental and any(g.get("EPISODES") == 4 and g.get("VERSIONS") == 8
                      for g in fields("grouping", "PERSONAL_WORK_PROJECTED"))) if fixture else observed_increment(rows),
            "CAT-11": audit.recovered and audit.revoked and export_ok,
        })
    return {"checks": checks, "metrics": {"sessions": outcomes, "confirmed_nodes": confirms,
            "spider_pids": len(pids), "capacity_log_lines": overflow, "audio_errors": faults,
            "code_1004": malformed, "listener_denied": blocked,
            "index_before": audit.before, "index_after": audit.after,
            "network_recovered": audit.recovered, "session_revoked": audit.revoked}}
