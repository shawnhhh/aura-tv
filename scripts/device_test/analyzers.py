"""Structured analyzers for HERRIN-diagnostics.zip, redacted logcat, and gfxinfo.

Produces quantitative metrics & root-cause attributions for P0 items 3.1-3.6.
All returned structures are passed through redact_value before serialization.
"""
from __future__ import annotations

import collections
import json
import math
import re
import zipfile
from pathlib import Path
from typing import Any, Optional

from .redact import redact_value


def percentile(values: list[float], pct: float) -> Optional[float]:
    if not values:
        return None
    s = sorted(values)
    idx = min(len(s) - 1, max(0, int(math.ceil((pct / 100.0) * len(s))) - 1))
    return round(s[idx], 2)


def load_diagnostics_zip(zip_path: Path) -> dict[str, Any]:
    """Load JSONL & JSON artifacts from HERRIN-diagnostics.zip in memory."""
    out: dict[str, Any] = {"files": {}, "jsonl": {}, "json": {}, "text": {}}
    with zipfile.ZipFile(zip_path, "r") as z:
        for info in z.infolist():
            out["files"][info.filename] = info.file_size
            raw = z.read(info.filename).decode("utf-8", errors="replace")
            if info.filename.endswith(".jsonl"):
                rows = []
                for line in raw.splitlines():
                    line = line.strip()
                    if not line:
                        continue
                    try:
                        rows.append(json.loads(line))
                    except Exception:
                        pass
                out["jsonl"][info.filename] = rows
            elif info.filename.endswith(".json"):
                try:
                    out["json"][info.filename] = json.loads(raw)
                except Exception:
                    out["text"][info.filename] = raw
            elif info.filename.endswith(".txt"):
                out["text"][info.filename] = raw
    return out


def analyze_search_coverage(diag: dict[str, Any]) -> dict[str, Any]:
    """Analyze 3.1 (Fantaiying search latency/coverage) & 3.2 (detail_nodes vs node_search_coverage)."""
    detail = diag["jsonl"].get("detail_nodes.jsonl", [])
    coverage = diag["jsonl"].get("node_search_coverage.jsonl", [])
    playback = diag["jsonl"].get("playback.jsonl", [])

    detail_events = collections.Counter(e.get("event") for e in detail)
    cov_events = collections.Counter(e.get("event") for e in coverage)

    init_ms = []
    search_ms_by_obj: dict[str, list[float]] = collections.defaultdict(list)
    all_search_ms: list[float] = []
    init_started = 0
    init_reused = 0
    for e in playback:
        ev = e.get("event")
        fields = e.get("fields") or {}
        if ev == "INITIALIZE_STARTED":
            init_started += 1
        elif ev == "INITIALIZE_REUSED":
            init_reused += 1
        elif ev == "INITIALIZE_RETURNED" and "MS" in fields:
            init_ms.append(float(fields["MS"]))
        elif ev == "SEARCH_RETURNED" and "MS" in fields:
            ms = float(fields["MS"])
            all_search_ms.append(ms)
            if e.get("object"):
                search_ms_by_obj[str(e["object"])].append(ms)

    node_outcomes: dict[str, collections.Counter] = collections.defaultdict(collections.Counter)
    timed_queries: dict[str, list[float]] = collections.defaultdict(list)
    primary_queries = collections.Counter()
    for e in coverage:
        ev = e.get("event")
        obj = str(e.get("object") or "unknown")
        fields = e.get("fields") or {}
        if ev in (
            "NODE_COMPLETED_FOUND",
            "NODE_COMPLETED_EMPTY",
            "NODE_COMPLETED_FAILED",
            "NODE_COMPLETED_TIMEOUT",
            "NODE_SEARCH_DEADLINE",
            "NODE_LAYOUT_FAILED",
            "NODE_LAYOUT_TIMEOUT",
            "NODE_ACTIVATE_ACTIVATE_FAILED",
            "NODE_BACKGROUND_YIELDED",
            "PLAN_SITE_SEARCH_DISABLED",
            "PLAN_SITE_PINNED_JAVA",
            "PLAN_SITE_INACTIVE_SCRIPT",
        ):
            node_outcomes[obj][ev] += 1
        if ev == "NODE_QUERY_RETURNED" and obj != "unknown" and "MS" in fields:
            timed_queries[obj].append(float(fields["MS"]))
            if fields.get("ALIAS") == 0 and e.get("session"):
                primary_queries[(e["session"], obj)] += 1
    # The IPC journal lacks node identities on older builds. Keep its
    # distribution separate and never collapse unrelated nodes into one.
    if timed_queries:
        search_ms_by_obj = timed_queries

    slow_nodes = []
    for obj, samples in search_ms_by_obj.items():
        slow_nodes.append(
            {
                "node_id_hash": obj,
                "calls": len(samples),
                "max_ms": round(max(samples), 1),
                "p95_ms": percentile(samples, 95),
                "avg_ms": round(sum(samples) / len(samples), 1),
                "outcomes": dict(node_outcomes.get(obj, {})),
            }
        )
    slow_nodes.sort(key=lambda x: (x["max_ms"], x["avg_ms"]), reverse=True)

    return redact_value(
        {
            "detail_nodes_total": len(detail),
            "node_search_coverage_total": len(coverage),
            "detail_event_counts": dict(detail_events.most_common(30)),
            "coverage_event_counts": dict(cov_events.most_common(30)),
            "spider_init": {
                "started": init_started,
                "reused": init_reused,
                "p50_ms": percentile(init_ms, 50),
                "p95_ms": percentile(init_ms, 95),
                "max_ms": round(max(init_ms), 1) if init_ms else None,
            },
            "per_node_search_ms": {
                "samples": len(all_search_ms),
                "p50_ms": percentile(all_search_ms, 50),
                "p95_ms": percentile(all_search_ms, 95),
                "max_ms": round(max(all_search_ms), 1) if all_search_ms else None,
            },
            "top_10_slow_nodes": slow_nodes[:10],
            "repeat_primary_queries": sum(n - 1 for n in primary_queries.values()),
            "max_primary_queries_per_node_session": max(primary_queries.values(), default=0),
            "timeout_events": cov_events.get("NODE_SEARCH_DEADLINE", 0) + cov_events.get("NODE_LAYOUT_TIMEOUT", 0),
            "search_disabled_skipped": cov_events.get("PLAN_SITE_SEARCH_DISABLED", 0),
            "spider_search_false": detail_events.get("SPIDER_SEARCH_FALSE", 0),
            "layout_failed": cov_events.get("NODE_LAYOUT_FAILED", 0),
            "worker_exits": detail_events.get("SPIDER_PROCESS_EXITED", 0),
            "warmup_cooldown": detail_events.get("SPIDER_WARMUP_COOLDOWN", 0),
            "exit_stages": dict(collections.Counter(
                r.get("evidence", {}).get("stage", "unknown") for r in detail if r["event"] == "SPIDER_EXIT_DIAGNOSIS")),
            "coverage_passes": [e.get("fields", {}) for e in detail if e["event"] == "LOOKUP_COVERAGE"],
        }
    )


def analyze_playback_sessions(diag: dict[str, Any]) -> dict[str, Any]:
    """Analyze 3.3 (multi-node playback matrix) & 3.6 (decoder/audio/WebDAV metrics)."""
    playback = diag["jsonl"].get("playback.jsonl", [])
    by_session: dict[str, list[dict[str, Any]]] = collections.defaultdict(list)
    for row in playback:
        sid = row.get("session") or "none"
        by_session[sid].append(row)

    sessions = []
    failure_reasons = collections.Counter()
    first_frame_count = 0
    terminal_fail_count = 0

    for sid, evs in by_session.items():
        ev_names = [e.get("event") for e in evs]
        if "SELECTION_STARTED" not in ev_names and "PLAYBACK_INITIALIZING" not in ev_names and "FIRST_VIDEO_FRAME" not in ev_names:
            continue
        first_frame = "FIRST_VIDEO_FRAME" in ev_names
        if first_frame:
            first_frame_count += 1
        video_dec = None
        audio_dec = None
        video_fmt = None
        audio_fmt = None
        audio_mode = None
        decoded_size = None
        click_to_first = None
        click_to_ui = None
        errors = []
        terminal = None
        rebuffer_states = 0
        range_requests = 0
        startup = {}
        gap = {}
        target_bytes = None
        drained_bytes = []
        load_stop_bytes = 0
        stuck_type = None
        unselected_dv5 = False
        http_statuses = []

        for e in evs:
            ev = e.get("event")
            fields = e.get("fields") or {}
            evid = e.get("evidence") or {}
            if ev == "DECODER_INITIALIZED":
                if evid.get("track") == "VIDEO":
                    video_dec = evid.get("name")
                elif evid.get("track") == "AUDIO":
                    audio_dec = evid.get("name")
            elif ev == "VIDEO_TRACK_FORMAT":
                video_fmt = {**fields, **evid}
            elif ev == "AUDIO_TRACK_FORMAT":
                audio_fmt = {**fields, **evid}
            elif ev == "AUDIO_OUTPUT_MODE":
                audio_mode = {**fields, **evid}
            elif ev == "DECODED_VIDEO_SIZE":
                decoded_size = fields
            elif ev == "CLICK_TO_FIRST_FRAME_MS":
                click_to_first = fields.get("MS")
            elif ev == "CLICK_TO_PLAYER_UI_MS":
                click_to_ui = fields.get("MS")
            elif ev == "STARTUP_PROGRESS":
                startup = {k: fields[k] for k in ("VIDEO_IN", "VIDEO_OUT", "AUDIO_IN", "AUDIO_OUT",
                           "POSITION_MS", "LOADING", "BUFFERED_MS") if isinstance(fields.get(k), int)}
            elif ev == "STREAM_BUFFER_TARGET" and isinstance(fields.get("BYTES"), int):
                target_bytes = fields["BYTES"]
            elif ev == "MKV_VIDEO_DRAINED" and isinstance(fields.get("BYTES"), int):
                drained_bytes.append(fields["BYTES"])
            elif ev == "MKV_TRACK_GAP":
                gap = {k: fields[k] for k in ("READS", "OFFSET", "VIDEO_US", "AUDIO_US", "SKIPPED",
                       "SKIPPED_BYTES") if isinstance(fields.get(k), int)}
            elif ev == "SHORT_BUFFER_LOAD_STOP" and isinstance(fields.get("ALLOCATED"), int):
                load_stop_bytes = max(load_stop_bytes, fields["ALLOCATED"])
            elif ev == "PLAYER_STUCK":
                stuck_type = fields.get("TYPE")
            elif ev == "VIDEO_TRACK" and fields.get("SELECTED") == 0:
                unselected_dv5 |= (evid.get("mime") == "video/dolby-vision" and
                    str(evid.get("codecProfileLevel", "")).lower().startswith(("dvh1.05.", "dvhe.05.", "dvh1.5.", "dvhe.5.")))
            elif ev == "PLAYBACK_ERROR":
                errors.append(fields)
            elif ev == "PLAYBACK_TERMINAL":
                terminal = evid or fields
            elif ev == "PLAYBACK_STATE" and fields.get("STATE") == 2:
                rebuffer_states += 1
            elif ev == "RANGE_REQUEST":
                range_requests += 1
            elif ev == "HTTP_RESPONSE" and "STATUS" in fields:
                http_statuses.append(fields["STATUS"])

        if terminal and not terminal.get("cancelled"):
            terminal_fail_count += 1
            code = str(terminal.get("code") or (errors[-1].get("CODE") if errors else "UNKNOWN"))
            stage = str(terminal.get("stage") or "UNKNOWN")
            failure_reasons[f"{stage}:{code}"] += 1
        elif "PLAYER_CONTENT_REJECTED" in ev_names:
            failure_reasons["SPIDER:PLAYER_CONTENT_REJECTED"] += 1

        sessions.append(
            {
                "session": sid[:8],
                "first_frame": first_frame,
                "sustained": "SUSTAINED_PLAYBACK" in ev_names,
                "last_startup_progress": startup,
                "last_mkv_gap": gap,
                "stream_buffer_target_bytes": target_bytes,
                "mkv_max_observed_queued_bytes": max(drained_bytes, default=0),
                "short_buffer_load_stop_bytes": load_stop_bytes,
                "stuck_type": stuck_type,
                "unselected_dv5": unselected_dv5,
                "click_to_ui_ms": click_to_ui,
                "click_to_first_frame_ms": click_to_first,
                "video_decoder": video_dec,
                "audio_decoder": audio_dec,
                "video_format": video_fmt,
                "audio_format": audio_fmt,
                "audio_output_mode": audio_mode,
                "decoded_size": decoded_size,
                "buffering_transitions": rebuffer_states,
                "range_requests": range_requests,
                "http_statuses": http_statuses[:12],
                "errors": errors,
                "terminal": terminal,
            }
        )

    return redact_value(
        {
            "total_playback_sessions": len(sessions),
            "first_frame_sessions": first_frame_count,
            "terminal_failure_sessions": terminal_fail_count,
            "failure_taxonomy": dict(failure_reasons.most_common()),
            "sessions": sessions,
        }
    )


def analyze_subtitles_and_exceptions(diag: dict[str, Any], logcat_path: Optional[Path] = None) -> dict[str, Any]:
    """Analyze 3.5 (online subtitles + crash/exception call chains)."""
    subs = diag["jsonl"].get("subtitles.jsonl", [])
    excs = diag["jsonl"].get("exceptions.jsonl", [])
    auth = diag["jsonl"].get("authorization.jsonl", [])

    exc_groups = collections.Counter()
    samples = []
    for e in excs:
        cc = e.get("causeChain") or []
        top_type = cc[0].get("type") if cc else "none"
        top_frame = (cc[0].get("frames") or [""])[0] if cc else ""
        key = f"{e.get('module')}|{e.get('event')}|{top_type}|{top_frame}"
        exc_groups[key] += 1
        if len(samples) < 20:
            samples.append(
                {
                    "module": e.get("module"),
                    "event": e.get("event"),
                    "fields": e.get("fields"),
                    "cause_types": [c.get("type") for c in cc[:3]],
                    "top_frames": (cc[0].get("frames") or [])[:6] if cc else [],
                }
            )

    fatal_logcat: list[str] = []
    if logcat_path and logcat_path.is_file():
        lines = logcat_path.read_text(encoding="utf-8", errors="replace").splitlines()
        capture = 0
        for line in lines:
            if "FATAL EXCEPTION" in line or "ANR in tv.herrin.app" in line or "Process tv.herrin.app" in line:
                capture = 25
            if capture > 0:
                fatal_logcat.append(line)
                capture -= 1

    return redact_value(
        {
            "subtitles_event_count": len(subs),
            "subtitles_events": [
                {
                    "wallMs": s.get("wallMs"),
                    "event": s.get("event"),
                    "level": s.get("level"),
                    "fields": s.get("fields"),
                    "evidence": s.get("evidence"),
                }
                for s in subs[-40:]
            ],
            "exceptions_total": len(excs),
            "exception_groups": dict(exc_groups.most_common(20)),
            "exception_samples": samples,
            "authorization_event_count": len(auth),
            "authorization_events": dict(collections.Counter(a.get("event") for a in auth)),
            "fatal_logcat_excerpt": fatal_logcat[:100],
        }
    )


def analyze_logcat_media_telemetry(logcat_path: Path) -> dict[str, Any]:
    """Extract Media3/MediaCodec/AudioTrack/GC/HerrinPlaybackDiag signals from redacted logcat."""
    if not logcat_path.is_file():
        return {}
    text = logcat_path.read_text(encoding="utf-8", errors="replace")
    lines = text.splitlines()
    diag_lines = [l for l in lines if "HerrinPlaybackDiag" in l]
    dropped = [l for l in lines if re.search(r"drop|dropped|late|skipped\s+\d+\s+frames|Choreographer", l, re.I)]
    codec_lines = [
        l
        for l in lines
        if re.search(r"c2\.|OMX\.|ffmpeg|MediaCodec|AudioTrack|passthrough|offload|hevc|dvhe|eac3|dts|truehd", l, re.I)
    ]
    gc_lines = [l for l in lines if re.search(r"GC\s+freed|Background\s+.*GC|Blocking\s+.*GC|WaitForGcToComplete", l)]
    http_redirect = [l for l in lines if re.search(r"\b302\b|\b206\b|\b403\b|\b404\b|\b502\b|Range:", l)]
    return redact_value(
        {
            "total_logcat_lines": len(lines),
            "herrin_playback_diag_count": len(diag_lines),
            "herrin_playback_diag_tail": diag_lines[-60:],
            "dropped_or_choreographer_count": len(dropped),
            "dropped_or_choreographer_sample": dropped[:30],
            "codec_audio_lines_count": len(codec_lines),
            "codec_audio_sample": codec_lines[:40],
            "gc_pause_count": len(gc_lines),
            "gc_pause_sample": gc_lines[:20],
            "http_status_sample": http_redirect[:30],
        }
    )
