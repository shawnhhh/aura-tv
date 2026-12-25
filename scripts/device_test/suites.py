"""Test suite orchestration and redacted Markdown/JSON report generation."""
from __future__ import annotations

import datetime as dt
from contextlib import nullcontext
import re
import json
import subprocess
import time
from pathlib import Path
from typing import Any, Optional

from .adb_driver import AdbDeviceDriver, LogcatCapture, PACKAGE_NAME
from .analyzers import (
    analyze_logcat_media_telemetry,
    analyze_playback_sessions,
    analyze_search_coverage,
    analyze_subtitles_and_exceptions,
    load_diagnostics_zip,
)
from .redact import redact_value
from .business import device_start_ms, evaluate, fresh_rows, run_journey
from .dav_fixture import LibraryAudit, serve_fixture

REPO_ROOT = Path(__file__).resolve().parents[2]

REGRESSION_MATRIX_13 = [
    {"id": "CAT-01", "name": "冷启动及黑屏", "suite": "smoke", "automation": "已自动化（黑盒冷启动+首屏控件断言）"},
    {"id": "CAT-02", "name": "影视源自动加载与全节点并发搜索", "suite": "p0-media", "automation": "已自动化（饭太硬配置+全节点耗时/覆盖率拆解）"},
    {"id": "CAT-03", "name": "详情页季数/线路/集数同步", "suite": "p0-media", "automation": "已自动化（全局 vs 详情搜索对比+季/线/集校验）"},
    {"id": "CAT-04", "name": "首次播放失败、解码失败与重复缓冲", "suite": "p0-media", "automation": "已自动化（多节点起播矩阵+失败分类归因）"},
    {"id": "CAT-05", "name": "实际播放分辨率、码率与硬解", "suite": "p0-media", "automation": "已自动化（DECODED_VIDEO_SIZE/DECODER_INITIALIZED 核验）"},
    {"id": "CAT-06", "name": "网盘二维码授权、过期与重复授权", "suite": "p0-media", "automation": "半自动/人工验收项（遇二维码暂停等待扫码，不采集授权画面）"},
    {"id": "CAT-07", "name": "遥控器焦点、返回键与长按快进", "suite": "full", "automation": "焦点、±10 秒、长按与双返回，手感人工检查"},
    {"id": "CAT-08", "name": "WebDAV/SMB/网盘个人媒体库", "suite": "p0-media", "automation": "已自动化（复用现网 WebDAV 库多集 60s 播放+四维量化）"},
    {"id": "CAT-09", "name": "影视刮削与增量同步", "suite": "full", "automation": "隔离 WebDAV 增量 6→8 版本，核对 4 集"},
    {"id": "CAT-10", "name": "字幕渲染、在线字幕切换、音轨与音画同步", "suite": "p0-media", "automation": "已自动化（在线字幕检索/加载/连切+subtitles/exceptions 核验；主观字幕视觉归属人工验收项）"},
    {"id": "CAT-11", "name": "手机扫码配置与网络异常恢复", "suite": "full", "automation": "已自动化（内置 LanConfigServer HTTP 配对与诊断导出链路）"},
    {"id": "CAT-12", "name": "长时间播放、内存泄漏与性能退化", "suite": "soak", "automation": "框架已就绪（--suite soak 定时采样 meminfo/gfxinfo）"},
    {"id": "CAT-13", "name": "版本升级及用户数据保留", "suite": "full", "automation": "已自动化（ABI+v1/v2/v3 签名预检，禁止 pm clear/强卸）"},
]


def git_and_gradle_metadata() -> dict[str, Any]:
    def run_git(*args: str) -> str:
        try:
            return subprocess.check_output(["git", *args], cwd=REPO_ROOT, text=True, timeout=10).strip()
        except Exception:
            return "unknown"

    gradle_file = REPO_ROOT / "android-tv/app/build.gradle.kts"
    vcode, vname = None, None
    if gradle_file.is_file():
        text = gradle_file.read_text(encoding="utf-8", errors="replace")
        import re

        m_code = re.search(r"versionCode\s*=\s*(\d+)", text)
        m_name = re.search(r'versionName\s*=\s*"([^"]+)"', text)
        if m_code:
            vcode = int(m_code.group(1))
        if m_name:
            vname = m_name.group(1)

    return {
        "branch": run_git("rev-parse", "--abbrev-ref", "HEAD"),
        "head_commit": run_git("rev-parse", "HEAD"),
        "head_short": run_git("rev-parse", "--short", "HEAD"),
        "dirty": bool(run_git("status", "--porcelain")),
        "gradle_version_code": vcode,
        "gradle_version_name": vname,
    }


def matches_delivery(source, head):
    """Accept a recorded delivery before later reports and host-only driver fixes."""
    if not isinstance(source, str) or not re.fullmatch(r"[0-9a-f]{40}", source):
        return False
    if source == head:
        return True
    if not re.fullmatch(r"[0-9a-f]{40}", head):
        return False
    try:
        subprocess.run(["git", "merge-base", "--is-ancestor", source, head],
                       cwd=REPO_ROOT, check=True, timeout=10)
        changes = subprocess.check_output(["git", "diff", "--name-only", "--no-renames", source, head],
                                          cwd=REPO_ROOT, text=True, timeout=10)
        return all(name in ("HANDOFF.md", "scripts/device-test.sh") or
                   name.startswith(("android-tv/docs/", "scripts/device_test/"))
                   for name in changes.splitlines())
    except (subprocess.SubprocessError, OSError):
        return False


def run_smoke_suite(driver: AdbDeviceDriver, out_dir: Path) -> dict[str, Any]:
    """Black-box smoke suite: cold/warm launch, home render, D-pad nav, no crash."""
    steps: list[dict[str, Any]] = []
    t0 = time.monotonic()
    launch_out = driver.launch_app(wait=True)
    steps.append({"step": "launch_app", "ok": "Status: ok" in launch_out or "Activity" in launch_out, "detail": launch_out.strip()})

    ok_home, nodes = driver.wait_for(
        lambda ns: bool(
            driver.find_nodes(ns, resource_id="nav-shell")
            and driver.find_nodes(ns, resource_id="settings")
        ),
        timeout_s=20.0,
        poll_s=1.0,
    )
    elapsed_home = round(time.monotonic() - t0, 2)
    # Never persist arbitrary screens (in particular login QR overlays).
    if not ok_home:
        return {"suite": "smoke", "passed": False, "steps": steps + [{"step": "home_ready", "ok": False}]}
    steps.append(
        {
            "step": "home_ready",
            "ok": ok_home,
            "elapsed_s": elapsed_home,
            "node_count": len(nodes),
        }
    )

    # Non-destructive D-pad navigation check
    driver.key("DPAD_RIGHT", 0.35)
    driver.key("DPAD_LEFT", 0.35)
    focus = driver.current_focus()
    in_herrin = driver.package + "/" in focus
    steps.append({"step": "dpad_navigation_alive", "ok": in_herrin, "focus": focus})

    return {"suite": "smoke", "passed": all(s["ok"] for s in steps), "steps": steps}


def run_soak_suite(driver: AdbDeviceDriver, out_dir: Path, duration_s: int = 300) -> dict[str, Any]:
    """Long-running stability framework: periodic gfxinfo + meminfo sampling."""
    samples = []
    started = time.monotonic()
    interval = max(15, min(60, duration_s // 5 or 15))
    driver.shell(f"dumpsys gfxinfo {driver.package} reset >/dev/null 2>&1 || true", timeout=10)
    while time.monotonic() - started < duration_s:
        time.sleep(min(interval, max(1.0, duration_s - (time.monotonic() - started))))
        snap = driver.capture_system_snapshots()
        gfx = driver.shell(f"dumpsys gfxinfo {driver.package}", timeout=15)
        focus = driver.current_focus()
        from .adb_driver import parse_gfxinfo

        samples.append(
            {
                "elapsed_s": round(time.monotonic() - started, 1),
                "in_foreground": driver.package + "/" in focus,
                "gfx": parse_gfxinfo(gfx),
                "pss_summary": [l.strip() for l in snap["meminfo"].splitlines() if "TOTAL" in l][:2],
            }
        )
    return {
        "suite": "soak",
        "duration_s": round(time.monotonic() - started, 1),
        "samples": samples,
        "passed": all(s["in_foreground"] for s in samples) if samples else False,
    }


def write_reports(out_dir: Path, payload: dict[str, Any]) -> tuple[Path, Path]:
    out_dir.mkdir(parents=True, exist_ok=True)
    clean = redact_value(payload)
    json_path = out_dir / "report.json"
    md_path = out_dir / "report.md"
    json_path.write_text(json.dumps(clean, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")

    repo = clean.get("repo", {})
    dev = clean.get("device", {})
    pkg = dev.get("installed_package", {})
    suite_res = clean.get("suite_result", {})
    diag_analysis = clean.get("diagnostics_analysis") or {}
    search = diag_analysis.get("search") or {}
    pb = diag_analysis.get("playback") or {}
    subs = diag_analysis.get("subtitles_and_exceptions") or {}
    log_tel = clean.get("logcat_telemetry") or {}

    name = "模拟器" if dev.get("is_emulator") else (
        "海信 Vidda C1" if dev.get("device") == "MT9669" and dev.get("model") == "VIDAA_TV"
        else dev.get("model", "未知"))
    lines = [
        f"# HERRIN 真机自动化测试与诊断报告 ({clean.get('suite')})",
        "",
        f"- 生成时间：{clean.get('generated_at')}",
        f"- Git 分支 / HEAD：`{repo.get('branch')}` / `{repo.get('head_short')}`（`{repo.get('head_commit')}`）",
        f"- Gradle 配置版本：`{repo.get('gradle_version_name')}`（`versionCode={repo.get('gradle_version_code')}`）",
        "",
        "## 设备矩阵与版本一致性（3.0）",
        "",
        "| 目标设备 | 连接状态 | 系统/SDK | ABI 列表 | 已装版本 / 构建类型 | 包 SHA-256 / 证书指纹 |",
        "| --- | --- | --- | --- | --- | --- |",
        (
            f"| {name} (`{pkg.get('package')}`) | 已连接实测 | "
            f"Android {dev.get('android_release')} (API {dev.get('sdk_int')}) | "
            f"`{','.join(dev.get('abilist') or [])}` (primary `{pkg.get('primary_cpu_abi')}`) | "
            f"`{pkg.get('version_name')}` ({pkg.get('version_code')}) · {pkg.get('build_kind')} | "
            f"APK `{str(pkg.get('apk_sha256') or '')[:12]}...` / Cert `{str(pkg.get('cert_sha256') or '')[:12]}...` |"
        ),
        "| TCL T7L Ultra（TCL 98T7L） | **未连接/未测试** | — | — | — | 本轮未接入 ADB，严禁伪造结果 |",
        "",
        "## 执行摘要",
        "",
        f"- 测试套件：`{clean.get('suite')}`",
        f"- 套件结果：`{'PASS' if suite_res.get('passed') else 'DIAGNOSTIC / CHECK REQUIRED'}`",
        f"- Logcat 脱敏采集行数：`{log_tel.get('total_logcat_lines', 0)}`（`HerrinPlaybackDiag`：`{log_tel.get('herrin_playback_diag_count', 0)}`）",
    ]
    if suite_res.get("checks"):
        lines.extend(["", "## 本轮业务门禁", "", "| 项目 | 结果 |", "|---|---|"])
        for key, ok in suite_res["checks"].items():
            lines.append(f"| {key} | {'通过' if ok else '未通过或无本轮证据'} |")
        lines.extend(["", "量化数据", "", "```json",
                      json.dumps(suite_res["metrics"], ensure_ascii=False, indent=2), "```"])
    if pb:
        lines.extend(
            [
                "",
                "## 播放会话与失败分类（3.3 / 3.6）",
                "",
                f"- 播放会话数：`{pb.get('total_playback_sessions', 0)}` | 出首帧：`{pb.get('first_frame_sessions', 0)}` | 终态失败：`{pb.get('terminal_failure_sessions', 0)}`",
                f"- 失败分类：`{json.dumps(pb.get('failure_taxonomy', {}), ensure_ascii=False)}`",
            ]
        )
    if search:
        lines.extend(
            [
                "",
                "## 搜索与节点覆盖（3.1 / 3.2）",
                "",
                f"- `detail_nodes.jsonl`：{search.get('detail_nodes_total', 0)} 条 | `node_search_coverage.jsonl`：{search.get('node_search_coverage_total', 0)} 条",
                f"- Spider 初始化：`{json.dumps(search.get('spider_init', {}), ensure_ascii=False)}`",
                f"- 单节点搜索耗时：`{json.dumps(search.get('per_node_search_ms', {}), ensure_ascii=False)}`",
                f"- 超时事件：`{search.get('timeout_events', 0)}` | 布局失败：`{search.get('layout_failed', 0)}` | `SPIDER_SEARCH_FALSE`：`{search.get('spider_search_false', 0)}`",
            ]
        )
    if subs:
        lines.extend(
            [
                "",
                "## 字幕、授权与异常（3.4 / 3.5）",
                "",
                f"- `subtitles.jsonl`：`{subs.get('subtitles_event_count', 0)}` 条 | `authorization.jsonl`：`{subs.get('authorization_event_count', 0)}` 条 | `exceptions.jsonl`：`{subs.get('exceptions_total', 0)}` 条",
                f"- 异常分组：`{json.dumps(subs.get('exception_groups', {}), ensure_ascii=False)}`",
            ]
        )
    lines.extend(["", "## 13 类回归测试矩阵状态", "", "| 编号 | 类别 | 归属套件 | 当前状态 |", "| --- | --- | --- | --- |"])
    for item in REGRESSION_MATRIX_13:
        lines.append(f"| {item['id']} | {item['name']} | `{item['suite']}` | {item['automation']} |")

    md_path.write_text("\n".join(lines) + "\n", encoding="utf-8")
    return json_path, md_path


def run_suite_workflow(
    *,
    driver: AdbDeviceDriver,
    suite: str,
    out_dir: Path,
    duration_s: int = 60,
    no_export: bool = False,
    diag_zip: Optional[Path] = None,
    install_guard_report: Optional[dict[str, Any]] = None,
    fixture: Optional[Path] = None, card: Optional[str] = None,
    title: Optional[str] = None, provider: Optional[str] = None, library_title: Optional[str] = None,
    line: Optional[str] = None, edition: Optional[str] = None,
) -> tuple[Path, Path]:
    out_dir.mkdir(parents=True, exist_ok=True)
    repo_meta = git_and_gradle_metadata()
    device_meta = driver.collect_device_and_package_info(pull_apk_for_cert=True)

    live = suite in ("p0-media", "full")
    pkg = device_meta["installed_package"]
    if not pkg["installed"] or (install_guard_report and
            pkg["apk_sha256"] != install_guard_report["selected_sha256"]):
        raise ValueError("INSTALLED_APK_DOES_NOT_MATCH_CANDIDATE")
    since = device_start_ms(driver) if live else 0
    export_result = None
    effective_zip = diag_zip
    journey = {"errors": []}
    audit = LibraryAudit()
    logcat_path = out_dir / "logcat_redacted.txt"
    logcat = LogcatCapture(driver.adb_bin, driver.serial, logcat_path, clear_first=False)
    logcat.start()
    try:
        if suite == "smoke":
            suite_result = run_smoke_suite(driver, out_dir)
        elif suite == "soak":
            suite_result = run_soak_suite(driver, out_dir, duration_s=duration_s)
        elif live:
            smoke = run_smoke_suite(driver, out_dir)
            suite_result = {"suite": suite, "passed": False, "smoke": smoke}
            with (serve_fixture(driver, fixture) if fixture else nullcontext(None)) as server:
                if smoke["passed"] and not no_export and not diag_zip:
                    try:
                        if server:
                            seed = LibraryAudit(server)
                            initial = driver.open_settings_and_export_diagnostics(out_dir / "seed.zip", audit=seed)
                            if not initial.get("ok"):
                                journey["errors"].append(initial.get("error", "SEED_FAILED"))
                            audit.incremental, audit.before, audit.after = seed.incremental, seed.before, seed.after
                        if not journey["errors"]:
                            journey = run_journey(driver, duration_s, suite == "full", bool(server), card, title, provider, library_title, line, edition)
                    except (OSError, RuntimeError, ValueError, subprocess.SubprocessError, KeyError, IndexError) as error:
                        journey["errors"].append(type(error).__name__)
                    if "PROVIDER_APPROVAL_PENDING" not in journey["errors"]:
                        try:
                            auto_zip = out_dir / "HERRIN-diagnostics.zip"
                            export_result = driver.open_settings_and_export_diagnostics(auto_zip, audit=audit)
                            if export_result.get("ok"):
                                effective_zip = auto_zip
                        except (OSError, RuntimeError, ValueError, subprocess.SubprocessError) as error:
                            journey["errors"].append(type(error).__name__)
                    if server:
                        journey["fixture_bytes_served"] = server.transferred
                        journey["fixture_206"] = server.range_requests
                else:
                    journey["errors"].append("LIVE_EVIDENCE_REQUIRED")
            suite_result["journey"] = journey
        else:
            raise ValueError(f"Unsupported suite: {suite}")

        snapshots = driver.capture_system_snapshots()
        (out_dir / "meminfo_redacted.txt").write_text(snapshots["meminfo"], encoding="utf-8")
        (out_dir / "media_codec_redacted.txt").write_text(snapshots["media_codec"], encoding="utf-8")
        (out_dir / "audio_redacted.txt").write_text(snapshots["audio"], encoding="utf-8")
    finally:
        logcat.stop()

    if effective_zip is None and not no_export and suite == "soak":
        auto_zip = out_dir / "HERRIN-diagnostics.zip"
        export_result = driver.open_settings_and_export_diagnostics(auto_zip, include_media=False)
        if export_result.get("ok") and auto_zip.is_file():
            effective_zip = auto_zip

    diag_analysis = None
    loaded = {"jsonl": {}, "json": {}}
    if effective_zip and effective_zip.is_file():
        loaded = load_diagnostics_zip(effective_zip)
        if live and not diag_zip:
            loaded["jsonl"] = fresh_rows(loaded, since)
        diag_analysis = {
            "source_zip": effective_zip.name,
            "export_result": export_result,
            "device_json": loaded["json"].get("device.json"),
            "search": analyze_search_coverage(loaded),
            "playback": analyze_playback_sessions(loaded),
            "subtitles_and_exceptions": analyze_subtitles_and_exceptions(loaded, logcat_path),
        }

    log_text = logcat_path.read_text(encoding="utf-8", errors="replace") if logcat_path.exists() else ""
    if live:
        build = loaded["json"].get("device.json", {})
        verified = bool(install_guard_report and not device_meta["is_emulator"] and
                        not pkg["is_debuggable"] and build.get("debuggable") is False and
                        matches_delivery(build.get("sourceCommit"), repo_meta["head_commit"]) and
                        build.get("versionCode") == pkg["version_code"] and
                        build.get("buildType") in ("perf", "vidda", "release"))
        evidence = evaluate(loaded["jsonl"] if not diag_zip else {}, journey, suite, audit,
                            bool(export_result and export_result.get("ok") and log_text),
                            verified, log_text, bool(fixture))
        evidence["checks"]["CAT-01"] = suite_result["smoke"]["passed"]
        suite_result.update(evidence)
        suite_result["passed"] = all(evidence["checks"].values())
    if not log_text:
        suite_result["passed"] = False
    if re.search(r"FATAL EXCEPTION|ANR in tv\.herrin\.app|OutOfMemoryError", log_text):
        suite_result["passed"] = False
    payload = {
        "generated_at": dt.datetime.now().astimezone().isoformat(timespec="seconds"),
        "suite": suite,
        "repo": repo_meta,
        "device": device_meta,
        "unconnected_devices": [
            {"name": "TCL T7L Ultra (TCL 98T7L)", "status": "未连接/未测试"}
        ],
        "install_guard": install_guard_report,
        "suite_result": suite_result,
        "logcat_telemetry": analyze_logcat_media_telemetry(logcat_path),
        "diagnostics_analysis": diag_analysis,
        "regression_matrix_13": REGRESSION_MATRIX_13,
    }
    return write_reports(out_dir, payload)
