"""CLI entrypoint invoked by scripts/device-test.sh."""
from __future__ import annotations

import argparse
import datetime as dt
import json
import re
import sys
from pathlib import Path

from .adb_driver import AdbDeviceDriver, AUDIT_PACKAGE, PACKAGE_NAME, list_devices, resolve_adb
from .apk_guard import select_best_apk, verify_safe_overwrite
from .suites import REPO_ROOT, run_suite_workflow


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        prog="device-test.sh",
        description="HERRIN macOS + ADB black-box real-device test & diagnostic runner (R8 Release safe).",
    )
    parser.add_argument("--list-devices", action="store_true", help="List connected ADB devices and exit.")
    parser.add_argument("--serial", help="Target ADB device serial (e.g. 192.168.31.55:5555).")
    parser.add_argument(
        "--suite",
        choices=("smoke", "p0-media", "full", "soak"),
        default="smoke",
        help="Test suite to execute.",
    )
    parser.add_argument(
        "--apk",
        type=Path,
        help="Optional candidate APK file or directory for ABI auto-selection & signature pre-check.",
    )
    parser.add_argument(
        "--install",
        action="store_true",
        help="Perform verified `adb install -r` using --apk (aborts on signature mismatch; never clears data).",
    )
    parser.add_argument("--output", type=Path, help="Output directory (defaults under .local-test-artifacts/runs/).")
    parser.add_argument("--diag-zip", type=Path, help="Optional HERRIN-diagnostics.zip to analyze alongside live run.")
    parser.add_argument("--duration", type=int, default=60, help="Sampling window seconds (playback/soak).")
    parser.add_argument("--no-export", action="store_true", help="Skip automatic LanConfigServer ZIP export.")
    parser.add_argument("--preflight-only", action="store_true", help="Run 3.0 device/ABI/signature preflight only.")
    parser.add_argument("--vidda-build", action="store_true", help="Target the isolated ARM R8 audit app only.")
    parser.add_argument("--fixture", type=Path, help="Synthetic FLAC MKV, isolated audit package only.")
    parser.add_argument("--card", help="Exact visible movie or series card test ID (optional).")
    parser.add_argument("--title", help="Exact visible title for --card card-tmdb-tv-ID or card-tmdb-movie-ID (API 28 TV).")
    parser.add_argument("--provider", help="Unique provider label in the detail dropdown for --title.")
    parser.add_argument("--line", help="Exact playback line on the selected movie node.")
    parser.add_argument("--edition", help="Exact, bracketed movie version size, e.g. 19.47GB.")
    parser.add_argument("--library-title", help="Exact visible personal series title under My.")
    args = parser.parse_args(argv)
    if args.library_title and (args.fixture or args.suite not in ("full", "p0-media")):
        parser.error("--library-title requires a live business suite without fixtures")
    if args.provider and not args.title:
        parser.error("--provider requires --title")
    if (args.line is not None or args.edition is not None) and not (
            args.provider and args.line and args.line.isprintable() and args.edition and
            re.fullmatch(r"[0-9]{1,4}(?:\.[0-9]{1,3})?GB", args.edition) and
            (args.card or "").startswith("card-tmdb-movie-")):
        parser.error("--line and --edition require a movie card, --provider and a GB size")
    if args.title and (not re.fullmatch(r"card-tmdb-(?:tv|movie)-[0-9]+", args.card or "") or
            args.fixture or args.suite not in ("full", "p0-media") or
            not args.title.isprintable() or len(args.title) > 50):
        parser.error("--title requires a TMDB card ID and live business suite without fixtures")
    if args.install and (not args.apk or args.preflight_only):
        parser.error("--install requires --apk and cannot be combined with --preflight-only")
    if args.fixture and (not args.vidda_build or not args.fixture.is_file() or args.suite not in ("full","p0-media")):
        parser.error("A local fixture requires --vidda-build and a business suite")
    if args.duration <= 0:
        parser.error("Duration must be positive")

    adb_bin = resolve_adb()
    devices = list_devices(adb_bin)
    online = [d for d in devices if d.get("state") == "device"]

    if args.list_devices:
        print(json.dumps({"adb": adb_bin, "devices": devices}, ensure_ascii=False, indent=2))
        return 0

    serial = args.serial
    if not serial:
        if len(online) == 1:
            serial = online[0]["serial"]
        elif not online:
            print("ERROR: No online ADB device connected. Run `adb connect <ip>:5555`.", file=sys.stderr)
            return 2
        else:
            print(
                f"ERROR: Multiple ADB devices connected ({[d['serial'] for d in online]}). Specify --serial.",
                file=sys.stderr,
            )
            return 2

    package = AUDIT_PACKAGE if args.vidda_build else PACKAGE_NAME
    driver = AdbDeviceDriver(serial=serial, adb_bin=adb_bin, package=package)
    info = driver.collect_device_and_package_info(pull_apk_for_cert=True)
    pkg = info["installed_package"]

    install_guard_report = None
    if args.apk:
        best, all_candidates = select_best_apk(args.apk, info["abilist"])
        if pkg["installed"] and (not pkg["cert_sha256"] or pkg["version_code"] is None):
            parser.error("Cannot validate installed package identity")
        if args.suite in ("full", "p0-media") and (best.debuggable or best.variant_class != "arm-multi"):
            parser.error("Device business suites require the ARM R8 delivery APK")
        guard = verify_safe_overwrite(
            installed_cert_sha256=pkg.get("cert_sha256"),
            installed_version_code=pkg.get("version_code"),
            installed_package=package,
            candidate=best,
        )
        install_guard_report = {
            "selected_apk": best.path.name,
            "selected_abis": list(best.abis),
            "selected_variant": best.variant_class,
            "selected_sha256": best.sha256,
            "candidate_count": len(all_candidates),
            "guard": guard,
            "installed": False,
        }
        if args.install:
            res = driver.run("install", "-r", str(best.path), timeout=120, check=False)
            if res.returncode != 0 or "Success" not in res.stdout:
                print(
                    f"ERROR: adb install -r failed (rc={res.returncode}): {res.stdout} {res.stderr}",
                    file=sys.stderr,
                )
                return 3
            install_guard_report["installed"] = True

    if args.preflight_only:
        print(
            json.dumps(
                {
                    "device": info,
                    "install_guard": install_guard_report,
                    "unconnected_devices": [{"name": "TCL T7L Ultra (TCL 98T7L)", "status": "未连接/未测试"}],
                },
                ensure_ascii=False,
                indent=2,
            )
        )
        return 0

    stamp = dt.datetime.now().strftime("%Y%m%d-%H%M%S")
    out_dir = args.output or (REPO_ROOT / ".local-test-artifacts" / "runs" / f"{stamp}-{args.suite}")
    json_path, md_path = run_suite_workflow(
        driver=driver,
        suite=args.suite,
        out_dir=out_dir,
        duration_s=args.duration,
        no_export=args.no_export,
        diag_zip=args.diag_zip,
        install_guard_report=install_guard_report,
        fixture=args.fixture, card=args.card, title=args.title, provider=args.provider, library_title=args.library_title,
        line=args.line, edition=args.edition,
    )
    print(f"REPORT_JSON={json_path}")
    print(f"REPORT_MD={md_path}")
    return 0 if json.loads(json_path.read_text())["suite_result"]["passed"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
