"""CLI entrypoint invoked by scripts/device-test.sh."""
from __future__ import annotations

import argparse
import datetime as dt
import json
import sys
from pathlib import Path

from .adb_driver import AdbDeviceDriver, PACKAGE_NAME, list_devices, resolve_adb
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
    args = parser.parse_args(argv)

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

    driver = AdbDeviceDriver(serial=serial, adb_bin=adb_bin)
    info = driver.collect_device_and_package_info(pull_apk_for_cert=True)
    pkg = info["installed_package"]

    install_guard_report = None
    if args.apk:
        best, all_candidates = select_best_apk(args.apk, info["abilist"])
        guard = verify_safe_overwrite(
            installed_cert_sha256=pkg.get("cert_sha256"),
            installed_version_code=pkg.get("version_code"),
            installed_package=PACKAGE_NAME,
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
    )
    print(f"REPORT_JSON={json_path}")
    print(f"REPORT_MD={md_path}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
