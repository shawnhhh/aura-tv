"""Black-box macOS + ADB driver for HERRIN Android TV (works on R8 Release APKs).

Key design guarantees:
- Zero dependency on same-signature androidTest or `run-as` (works identically
  on non-debuggable R8 perf / signed release builds).
- Hard safety guard blocks `pm clear`, `pm uninstall`, and `adb uninstall` so
  user cloud-drive auth, favorites, history, and WebDAV config are never wiped.
- Non-`run-as` diagnostic ZIP retrieval uses HERRIN's official LanConfigServer
  HTTP flow with in-memory macOS CoreImage QR decoding (never logs or stores
  pairing tokens).
"""
from __future__ import annotations

import json
import socket
import urllib.parse
import os
import re
import shutil
import subprocess
import tempfile
import threading
import time
import urllib.error
import urllib.request
import xml.etree.ElementTree as ET
from dataclasses import dataclass
from pathlib import Path
from typing import Callable, Optional

from .apk_guard import ApkInfo, inspect_apk
from .redact import redact_text

PACKAGE_NAME = "tv.herrin.app"
AUDIT_PACKAGE = PACKAGE_NAME + ".vidda"

KEYCODES = {
    "HOME": 3,
    "BACK": 4,
    "DPAD_UP": 19,
    "DPAD_DOWN": 20,
    "DPAD_LEFT": 21,
    "DPAD_RIGHT": 22,
    "DPAD_CENTER": 23,
    "OK": 23,
    "ENTER": 66,
    "MENU": 82,
    "MEDIA_PLAY_PAUSE": 85,
    "MEDIA_PLAY": 126,
    "MEDIA_PAUSE": 127,
}

# Hard blocklist: destructive commands that violate red lines
_FORBIDDEN_PATTERNS = (
    re.compile(r"\bpm\s+clear\b", re.I),
    re.compile(r"\bpm\s+uninstall\b", re.I),
    re.compile(r"\buninstall\b", re.I),
    re.compile(r"\brm\s+-rf\s+/data/data\b", re.I),
)

_SWIFT_QR_DECODE = r"""
import Foundation
import CoreImage
import AppKit

let args = CommandLine.arguments
if args.count < 2 { exit(2) }
let url = URL(fileURLWithPath: args[1])
guard let image = CIImage(contentsOf: url) else { exit(3) }
let context = CIContext(options: nil)
guard let detector = CIDetector(ofType: CIDetectorTypeQRCode, context: context, options: [CIDetectorAccuracy: CIDetectorAccuracyHigh]) else { exit(4) }
let features = detector.features(in: image)
for f in features {
    if let qr = f as? CIQRCodeFeature, let msg = qr.messageString {
        print(msg)
        exit(0)
    }
}
exit(5)
"""


def resolve_adb() -> str:
    env_adb = os.environ.get("ADB")
    if env_adb and Path(env_adb).is_file():
        return env_adb
    which = shutil.which("adb")
    if which:
        return which
    for candidate in (
        "/opt/homebrew/bin/adb",
        "/usr/local/bin/adb",
        str(Path.home() / "Library/Android/sdk/platform-tools/adb"),
    ):
        if Path(candidate).is_file():
            return candidate
    raise FileNotFoundError("adb not found in PATH or standard macOS locations")


def list_devices(adb_bin: Optional[str] = None) -> list[dict[str, str]]:
    adb = adb_bin or resolve_adb()
    proc = subprocess.run([adb, "devices", "-l"], capture_output=True, text=True, timeout=15, check=True)
    devices = []
    for line in proc.stdout.splitlines()[1:]:
        line = line.strip()
        if not line:
            continue
        parts = line.split()
        if len(parts) < 2:
            continue
        serial, state = parts[0], parts[1]
        meta = {"serial": serial, "state": state}
        for tok in parts[2:]:
            if ":" in tok:
                k, v = tok.split(":", 1)
                meta[k] = v
        devices.append(meta)
    return devices


@dataclass(frozen=True)
class UiNode:
    text: str
    content_desc: str
    resource_id: str
    class_name: str
    focused: bool
    selected: bool
    clickable: bool
    bounds: tuple[int, int, int, int]

    @property
    def center(self) -> tuple[int, int]:
        x1, y1, x2, y2 = self.bounds
        return ((x1 + x2) // 2, (y1 + y2) // 2)

    @property
    def short_id(self) -> str:
        return self.resource_id.split("/")[-1] if "/" in self.resource_id else self.resource_id


class LogcatCapture:
    """Background redacted logcat recorder."""

    def __init__(self, adb_bin: str, serial: str, out_path: Path, clear_first: bool = False):
        self.adb_bin = adb_bin
        self.serial = serial
        self.out_path = out_path
        self.clear_first = clear_first
        self._proc: Optional[subprocess.Popen[str]] = None
        self._thread: Optional[threading.Thread] = None
        self._stop = threading.Event()
        self.line_count = 0
        self.error_lines: list[str] = []

    def start(self) -> None:
        self.out_path.parent.mkdir(parents=True, exist_ok=True)
        if self.clear_first:
            subprocess.run([self.adb_bin, "-s", self.serial, "logcat", "-c"], capture_output=True, timeout=10)
        self._proc = subprocess.Popen(
            [self.adb_bin, "-s", self.serial, "logcat", "-v", "threadtime", "-T", "1",
             "HerrinPlaybackDiag:I", "AndroidRuntime:E", "ActivityManager:I",
             "ExoPlayerImplInternal:W", "MediaCodecRenderer:W", "MediaCodec:W",
             "ACodec:W", "AudioTrack:W", "FLACDecoder:W", "art:I", "*:S"],
            stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL,
            text=True,
            encoding="utf-8",
            errors="replace",
        )
        self._thread = threading.Thread(target=self._pump, daemon=True)
        self._thread.start()

    def _pump(self) -> None:
        assert self._proc and self._proc.stdout
        with self.out_path.open("w", encoding="utf-8", buffering=1) as fh:
            for raw in self._proc.stdout:
                if self._stop.is_set():
                    break
                if "ActivityManager" in raw and PACKAGE_NAME not in raw:
                    continue
                clean = redact_text(raw)
                fh.write(clean)
                self.line_count += 1
                if (
                    "FATAL EXCEPTION" in clean
                    or "AndroidRuntime" in clean
                    or "HerrinPlaybackDiag" in clean
                    or "ExoPlayerImplInternal" in clean
                    or "MediaCodec" in clean
                    or "ACodec" in clean
                    or "CCodec" in clean
                    or "AudioTrack" in clean
                    or "ANR in tv.herrin.app" in clean
                ):
                    if len(self.error_lines) < 4000:
                        self.error_lines.append(clean.rstrip())

    def stop(self) -> None:
        self._stop.set()
        if self._proc:
            try:
                self._proc.terminate()
                self._proc.wait(timeout=3)
            except Exception:
                try:
                    self._proc.kill()
                except Exception:
                    pass
        if self._thread:
            self._thread.join(timeout=3)


class AdbDeviceDriver:
    """Safe black-box ADB driver for Android TV devices."""

    def __init__(self, serial: str, adb_bin: Optional[str] = None, package: str = PACKAGE_NAME):
        if package not in (PACKAGE_NAME, AUDIT_PACKAGE):
            raise ValueError("Unknown HERRIN package")
        self.package = package
        self.serial = serial
        self.adb_bin = adb_bin or resolve_adb()

    def _guard_args(self, args: list[str]) -> None:
        joined = " ".join(args)
        for pat in _FORBIDDEN_PATTERNS:
            if pat.search(joined):
                raise RuntimeError(f"SAFETY_ABORT: forbidden destructive ADB command blocked: {joined}")

    def run(self, *args: str, timeout: int = 30, check: bool = True) -> subprocess.CompletedProcess[str]:
        cmd = [self.adb_bin, "-s", self.serial, *args]
        self._guard_args(list(args))
        return subprocess.run(cmd, capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=timeout, check=check)

    def shell(self, command: str, timeout: int = 30, check: bool = False) -> str:
        self._guard_args(["shell", command])
        res = self.run("shell", command, timeout=timeout, check=check)
        return res.stdout

    def getprop(self, name: str) -> str:
        return self.shell(f"getprop {name}", timeout=10).strip()

    def collect_device_and_package_info(self, pull_apk_for_cert: bool = True) -> dict[str, object]:
        props = {}
        for k in (
            "ro.product.manufacturer",
            "ro.product.brand",
            "ro.product.model",
            "ro.product.device",
            "ro.build.version.release",
            "ro.build.version.sdk",
            "ro.product.cpu.abi",
            "ro.product.cpu.abilist",
            "ro.kernel.qemu",
        ):
            props[k] = self.getprop(k)

        abilist = [x for x in props["ro.product.cpu.abilist"].split(",") if x]
        ip_out = self.shell("ip -4 addr show wlan0 2>/dev/null || ip -4 addr show eth0 2>/dev/null", timeout=10)
        ip_match = re.search(r"inet\s+(\d+\.\d+\.\d+\.\d+)/", ip_out)
        ip_addr = ip_match.group(1) if ip_match else self.serial.split(":")[0]

        pm_path = self.shell(f"pm path {self.package}", timeout=10).strip()
        code_apk = ""
        for line in pm_path.splitlines():
            if line.startswith("package:"):
                code_apk = line[len("package:") :].strip()
                break

        pkg_dump = self.shell(f"dumpsys package {self.package}", timeout=15)
        vcode_m = re.search(r"versionCode=(\d+)", pkg_dump)
        vname_m = re.search(r"versionName=([^\s]+)", pkg_dump)
        pabi_m = re.search(r"primaryCpuAbi=([^\s]+)", pkg_dump)
        upd_m = re.search(r"lastUpdateTime=([^\r\n]+)", pkg_dump)
        flags_m = re.search(r"pkgFlags=\[\s*([^\]]+)\]", pkg_dump) or re.search(r"flags=\[\s*([^\]]+)\]", pkg_dump)
        flags_str = flags_m.group(1).strip() if flags_m else ""
        is_debuggable = "DEBUGGABLE" in flags_str.upper()

        apk_info: Optional[ApkInfo] = None
        if pull_apk_for_cert and code_apk:
            with tempfile.TemporaryDirectory(prefix="herrin-apk-check-") as tmpdir:
                local_apk = Path(tmpdir) / "installed-base.apk"
                self.run("pull", code_apk, str(local_apk), timeout=45, check=True)
                apk_info = inspect_apk(local_apk)

        run_as_check = self.shell(f"run-as {self.package} id 2>&1", timeout=10).strip()

        return {
            "serial": self.serial,
            "ip_address": ip_addr,
            "manufacturer": props["ro.product.manufacturer"],
            "brand": props["ro.product.brand"],
            "model": props["ro.product.model"],
            "device": props["ro.product.device"],
            "android_release": props["ro.build.version.release"],
            "sdk_int": int(props["ro.build.version.sdk"]) if props["ro.build.version.sdk"].isdigit() else None,
            "primary_abi": props["ro.product.cpu.abi"],
            "abilist": abilist,
            "is_emulator": props["ro.kernel.qemu"] == "1",
            "installed_package": {
                "package": self.package,
                "installed": bool(code_apk),
                "code_path": code_apk,
                "version_code": int(vcode_m.group(1)) if vcode_m else None,
                "version_name": vname_m.group(1) if vname_m else None,
                "primary_cpu_abi": pabi_m.group(1) if pabi_m else None,
                "last_update_time": upd_m.group(1).strip() if upd_m else None,
                "flags": flags_str,
                "is_debuggable": is_debuggable,
                "build_kind": "Debug" if is_debuggable else "R8 Release/Perf (non-debuggable)",
                "run_as_available": "uid=" in run_as_check,
                "apk_size_bytes": apk_info.size_bytes if apk_info else None,
                "apk_sha256": apk_info.sha256 if apk_info else None,
                "apk_abis": list(apk_info.abis) if apk_info else [],
                "apk_so_count": apk_info.so_count if apk_info else None,
                "cert_sha256": apk_info.cert_sha256 if apk_info else None,
                "cert_scheme": apk_info.signature_scheme if apk_info else None,
            },
        }

    def launch_app(self, wait: bool = True) -> str:
        flags = "-W" if wait else ""
        if self.package == AUDIT_PACKAGE:
            flags += " -S"  # Cold launch the isolated test app only.
        return self.shell(f"am start {flags} -n {self.package}/tv.herrin.app.MainActivity", timeout=20)

    def current_focus(self) -> str:
        out = self.shell("dumpsys window windows | grep -E 'mCurrentFocus|mFocusedApp'", timeout=10)
        return out.strip()

    def key(self, name_or_code: str | int, delay_s: float = 0.25) -> None:
        code = KEYCODES[name_or_code] if isinstance(name_or_code, str) else int(name_or_code)
        self.shell(f"input keyevent {code}", timeout=10)
        if delay_s > 0:
            time.sleep(delay_s)

    def keys(self, sequence: list[str | int], delay_s: float = 0.25) -> None:
        for k in sequence:
            self.key(k, delay_s=delay_s)

    def tap(self, x: int, y: int, delay_s: float = 0.35) -> None:
        self.shell(f"input tap {x} {y}", timeout=10)
        if delay_s > 0:
            time.sleep(delay_s)

    def exit_player_fast(self) -> None:
        """Send rapid double-BACK within 0.35s in one shell call to satisfy the 2s exit gate."""
        self.shell("input keyevent 4; sleep 0.35; input keyevent 4", timeout=10)
        time.sleep(1.0)

    def open_settings_and_export_diagnostics(self, out_zip: Path, include_media: bool = False, *, audit=None) -> dict[str, object]:
        """Navigate to Settings -> LanConfigDialog and pull HERRIN-diagnostics.zip without run-as."""
        for _ in range(5):
            dn = self.dump_ui(retries=1)
            if self.find_nodes(dn, resource_id="phone-config-main") or self.find_nodes(dn, resource_id="settings"):
                break
            if self.find_nodes(dn, resource_id="player-root-focus"):
                self.exit_player_fast()
                continue
            self.key("BACK", 0.5)
        dn = self.dump_ui(retries=1)
        if not self.find_nodes(dn, resource_id="phone-config-main") and not self.find_nodes(dn, resource_id="settings"):
            self.keys(["DPAD_UP", "DPAD_UP", "DPAD_UP"], delay_s=0.3)
            dn = self.dump_ui(retries=1)
        sb = self.find_nodes(dn, resource_id="settings")
        if sb:
            self.tap(*sb[0].center, delay_s=1.2)
            dn = self.dump_ui(retries=1)
        qr_btn = self.find_nodes(dn, resource_id="phone-config-main") or self.find_nodes(dn, text_contains="扫码")
        if not qr_btn:
            return {"ok": False, "error": "SETTINGS_PHONE_CONFIG_BUTTON_NOT_FOUND"}
        self.tap(*qr_btn[0].center, delay_s=1.8)
        ok_qr, _ = self.wait_for(
            lambda ns: bool(self.find_nodes(ns, resource_id="phone-config-qr")),
            timeout_s=10.0,
            poll_s=0.8,
        )
        if not ok_qr:
            self.key("BACK", 0.5)
            return {"ok": False, "error": "LAN_CONFIG_QR_DIALOG_TIMEOUT"}
        try:
            return self.export_diagnostics_via_lan_http(out_zip, include_media=include_media, audit=audit)
        finally:
            self.key("BACK", 0.5)
            self.key("BACK", 0.5)

    def screencap(self, out_path: Path, allow_secure_skip: bool = True) -> Optional[Path]:
        out_path.parent.mkdir(parents=True, exist_ok=True)
        cmd = [self.adb_bin, "-s", self.serial, "exec-out", "screencap", "-p"]
        res = subprocess.run(cmd, capture_output=True, timeout=20, check=False)
        raw = res.stdout or b""
        png_magic = b"\x89PNG\r\n\x1a\n"
        idx = raw.find(png_magic)
        if idx > 0:
            raw = raw[idx:]
        elif idx < 0:
            if allow_secure_skip and len(raw) == 0:
                return None
            raise RuntimeError(f"SCREENCAP_INVALID_PNG: magic header not found ({len(raw)} bytes)")
        out_path.write_bytes(raw)
        return out_path

    def dump_ui(self, retries: int = 2) -> list[UiNode]:
        # Never reuse an earlier hierarchy when UIAutomator times out.
        remote = f"/data/local/tmp/herrin-ui-{os.getpid()}.xml"
        xml_text = ""
        for attempt in range(retries + 1):
            xml_text = self.shell(f"uiautomator dump {remote} >/dev/null 2>&1 && cat {remote}; "
                                  f"rm -f {remote}", timeout=25)
            if "<hierarchy" in xml_text:
                break
            time.sleep(0.5)
        if "<hierarchy" not in xml_text:
            return []
        start = xml_text.find("<hierarchy")
        xml_text = xml_text[start:]
        nodes: list[UiNode] = []
        try:
            root = ET.fromstring(xml_text)
        except ET.ParseError:
            return []
        bounds_re = re.compile(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]")
        for elem in root.iter("node"):
            m = bounds_re.match(elem.attrib.get("bounds", ""))
            bounds = tuple(int(g) for g in m.groups()) if m else (0, 0, 0, 0)
            nodes.append(
                UiNode(
                    text=elem.attrib.get("text", ""),
                    content_desc=elem.attrib.get("content-desc", ""),
                    resource_id=elem.attrib.get("resource-id", ""),
                    class_name=elem.attrib.get("class", ""),
                    focused=elem.attrib.get("focused") == "true",
                    selected=elem.attrib.get("selected") == "true",
                    clickable=elem.attrib.get("clickable") == "true",
                    bounds=bounds,  # type: ignore[arg-type]
                )
            )
        return nodes

    @staticmethod
    def find_nodes(
        nodes: list[UiNode],
        *,
        resource_id: Optional[str] = None,
        text: Optional[str] = None,
        text_contains: Optional[str] = None,
        focused: Optional[bool] = None,
    ) -> list[UiNode]:
        out = []
        for n in nodes:
            if resource_id is not None and n.short_id != resource_id and n.resource_id != resource_id:
                continue
            if text is not None and n.text != text:
                continue
            if text_contains is not None and text_contains not in n.text and text_contains not in n.content_desc:
                continue
            if focused is not None and n.focused != focused:
                continue
            out.append(n)
        return out

    def wait_for(
        self,
        predicate: Callable[[list[UiNode]], bool],
        timeout_s: float = 15.0,
        poll_s: float = 0.8,
    ) -> tuple[bool, list[UiNode]]:
        deadline = time.monotonic() + timeout_s
        last: list[UiNode] = []
        while time.monotonic() < deadline:
            last = self.dump_ui(retries=1)
            if predicate(last):
                return True, last
            time.sleep(poll_s)
        return False, last

    def detect_cloud_qr_provider(self, nodes: list[UiNode], focus_text: str = "") -> Optional[str]:
        """Detect cloud-drive QR authorization dialogs (e.g. Baidu/Quark/UC/Ali/115)."""
        combined = " ".join(n.text + " " + n.content_desc + " " + n.resource_id for n in nodes) + " " + focus_text
        # Ignore HERRIN's own phone-config QR dialog
        if "phone-config-dialog" in combined or "手机扫码配置" in combined:
            return None
        if "SpiderRuntimeActivity" in focus_text or any(
            kw in combined for kw in ("扫码登录", "二维码", "请扫码", "扫码授权")
        ):
            if "夸克" in combined or "quark" in combined.lower():
                return "quark"
            if "百度" in combined or "baidu" in combined.lower():
                return "baidu"
            if "阿里" in combined or "ali" in combined.lower():
                return "aliyun"
            if "uc" in combined.lower():
                return "uc"
            if "115" in combined:
                return "pan115"
            return "cloud_drive"
        return None

    def capture_gfxinfo_window(self, duration_s: int = 60, sample_interval_s: int = 5) -> dict[str, object]:
        """Collect real frame timing & jank metrics over a live playback window."""
        self.shell(f"dumpsys gfxinfo {self.package} reset >/dev/null 2>&1 || true", timeout=10)
        samples = []
        started = time.monotonic()
        while time.monotonic() - started < duration_s:
            time.sleep(min(sample_interval_s, max(1.0, duration_s - (time.monotonic() - started))))
            out = self.shell(f"dumpsys gfxinfo {self.package}", timeout=15)
            parsed = parse_gfxinfo(out)
            parsed["elapsed_s"] = round(time.monotonic() - started, 1)
            samples.append(parsed)
        final_out = self.shell(f"dumpsys gfxinfo {self.package}", timeout=15)
        final_summary = parse_gfxinfo(final_out)
        return {
            "duration_s": round(time.monotonic() - started, 1),
            "summary": final_summary,
            "samples": samples,
        }

    def capture_system_snapshots(self) -> dict[str, str]:
        mem = redact_text(self.shell(f"dumpsys meminfo {self.package}", timeout=15))
        codecs = redact_text(self.shell("dumpsys media.player 2>/dev/null | head -n 120; echo '---MEDIA_CODEC---'; dumpsys media.codec 2>/dev/null | head -n 160", timeout=15))
        audio = redact_text(self.shell("dumpsys audio 2>/dev/null | grep -E 'stream|AudioTrack|format|sampleRate|channel|mode|output|active' -i | head -n 120", timeout=15))
        return {"meminfo": mem, "media_codec": codecs, "audio": audio}

    def decode_qr_from_png_macos(self, png_path: Path) -> Optional[str]:
        """Decode QR payload using built-in macOS CoreImage via Swift (no pip deps)."""
        if not shutil.which("swift"):
            return None
        with tempfile.TemporaryDirectory(prefix="herrin-qr-") as td:
            script = Path(td) / "decode_qr.swift"
            script.write_text(_SWIFT_QR_DECODE, encoding="utf-8")
            proc = subprocess.run(["swift", str(script), str(png_path)], capture_output=True, text=True, timeout=25)
            if proc.returncode == 0 and proc.stdout.strip():
                return proc.stdout.strip()
        return None

    def export_diagnostics_via_lan_http(self, out_zip: Path, include_media: bool = False, *, audit=None) -> dict[str, object]:
        """Pull official HERRIN-diagnostics.zip from non-debuggable R8 APK via LanConfigServer.

        Assumes the TV is currently displaying LanConfigDialog (`phone-config-dialog`).
        Ephemeral QR image and pairing token are never retained on disk or written to logs.
        """
        out_zip.parent.mkdir(parents=True, exist_ok=True)
        qr_url: Optional[str] = None
        with tempfile.TemporaryDirectory(prefix="herrin-ephemeral-qr-") as td:
            ephemeral_png = Path(td) / "screen.png"
            self.screencap(ephemeral_png)
            qr_url = self.decode_qr_from_png_macos(ephemeral_png)
            # File deleted immediately on exiting TemporaryDirectory

        if not qr_url or "#" not in qr_url or not qr_url.startswith("http://"):
            return {"ok": False, "error": "QR_NOT_DECODED_FROM_LAN_DIALOG"}

        origin, pairing_token = qr_url.split("#", 1)
        origin = origin.rstrip("/")
        # Pair only with the selected TV. Never relay a QR capability to a redirect.
        target = urllib.parse.urlsplit(origin)
        if (target.hostname != self.serial.split(":")[0] or target.username or target.password or
                target.path or target.query or not target.port):
            return {"ok": False, "error": "UNEXPECTED_QR_ORIGIN"}

        class NoRedirect(urllib.request.HTTPRedirectHandler):
            def redirect_request(self, *args, **kwargs):
                return None

        http = urllib.request.build_opener(urllib.request.ProxyHandler({}), NoRedirect)

        def post_json(path: str, payload: dict[str, object], session_key: str = "") -> tuple[int, dict[str, object]]:
            body = json.dumps(payload).encode("utf-8")
            headers = {
                "Content-Type": "application/json",
                "Origin": origin,
            }
            if session_key:
                headers["X-Herrin-Session"] = session_key
            req = urllib.request.Request(f"{origin}{path}", data=body, headers=headers, method="POST")
            try:
                with http.open(req, timeout=15) as resp:
                    raw = resp.read().decode("utf-8", errors="replace")
                    return resp.status, json.loads(raw) if raw.strip() else {}
            except urllib.error.HTTPError as err:
                raw = err.read().decode("utf-8", errors="replace")
                return err.code, json.loads(raw) if raw.strip().startswith("{") else {"raw": redact_text(raw)}

        # Step 1: initiate pairing request
        status, resp = post_json("/pair", {"pairing": pairing_token})
        if status != 200:
            return {"ok": False, "error": f"PAIR_REQUEST_HTTP_{status}"}

        session_key = str(resp.get("session") or "")
        if not session_key:
            # Step 2: wait for TV approve button and click it
            ok, nodes = self.wait_for(
                lambda ns: bool(self.find_nodes(ns, resource_id="phone-config-approve") or self.find_nodes(ns, text_contains="确认此手机配对")),
                timeout_s=10.0,
                poll_s=0.6,
            )
            if ok:
                approve_nodes = self.find_nodes(nodes, resource_id="phone-config-approve") or self.find_nodes(nodes, text_contains="确认此手机配对")
                if approve_nodes:
                    cx, cy = approve_nodes[0].center
                    self.tap(cx, cy, delay_s=0.4)
                    # Also ensure via DPAD_CENTER if tap ignored on TV
                    time.sleep(0.5)
                    st2, r2 = post_json("/pair", {"pairing": pairing_token})
                    if st2 == 200 and r2.get("session"):
                        session_key = str(r2["session"])
                    else:
                        self.key("DPAD_LEFT", 0.2)
                        self.key("OK", 0.5)
                        st3, r3 = post_json("/pair", {"pairing": pairing_token})
                        if st3 == 200 and r3.get("session"):
                            session_key = str(r3["session"])

        if not session_key:
            return {"ok": False, "error": "PAIR_APPROVAL_NOT_GRANTED"}

        try:
            if audit is not None:
                # Abort a request *before* sending credentials or a complete body.
                # Then check recovery using the original paired session.
                with socket.create_connection((target.hostname, target.port), timeout=3) as sock:
                    sock.sendall((f"POST /session/resume HTTP/1.1\r\nHost: {target.netloc}\r\n"
                                  f"Origin: {origin}\r\nContent-Type: application/json\r\n"
                                  "Content-Length: 8\r\n\r\n{").encode("ascii"))
                audit.recovered = post_json("/session/resume", {}, session_key)[0] == 200
                audit.inspect_library(lambda path, payload: post_json(path, payload, session_key))
            # Step 3: trigger export
            st_exp, exp_resp = post_json("/diagnostics/export", {"operation": "", "includeMedia": include_media}, session_key)
            if st_exp not in (200, 202):
                return {"ok": False, "error": f"EXPORT_START_HTTP_{st_exp}"}
            job_id = str(exp_resp.get("job") or "")

            # Step 4: poll status
            phase = ""
            for _ in range(90):
                st_s, s_resp = post_json("/diagnostics/export/status", {"job": job_id}, session_key)
                if st_s != 200:
                    return {"ok": False, "error": f"EXPORT_STATUS_HTTP_{st_s}"}
                phase = str(s_resp.get("phase") or "")
                if phase == "READY":
                    break
                if phase in ("FAILED", "CANCELLED"):
                    return {"ok": False, "error": f"EXPORT_PHASE_{phase}"}
                time.sleep(0.5)
            if phase != "READY":
                return {"ok": False, "error": "EXPORT_POLL_TIMEOUT"}

            # Step 5: obtain one-shot ticket & download ZIP
            st_t, t_resp = post_json("/diagnostics/export/ticket", {"job": job_id}, session_key)
            if st_t != 200 or not t_resp.get("download"):
                return {"ok": False, "error": f"EXPORT_TICKET_HTTP_{st_t}"}
            dl_path = str(t_resp["download"])
            if not dl_path.startswith("/diagnostics/download?"):
                return {"ok": False, "error": "UNEXPECTED_DOWNLOAD_ROUTE"}
            dl_req = urllib.request.Request(f"{origin}{dl_path}", method="GET")
            with http.open(dl_req, timeout=60) as resp:
                data = resp.read()
            out_zip.write_bytes(data)
            return {"ok": True, "bytes": len(data), "zip_path": str(out_zip)}
        finally:
            # Step 6: immediately revoke LAN pairing session
            try:
                ended = post_json("/end", {}, session_key)[0] == 200
                if audit is not None and ended:
                    try:
                        status, _ = post_json("/session/resume", {}, session_key)
                        audit.revoked = status in (401, 403, 410)
                    except (ConnectionRefusedError, ConnectionResetError, urllib.error.URLError) as error:
                        audit.revoked = isinstance(getattr(error, "reason", error),
                                                   (ConnectionRefusedError, ConnectionResetError))
            except (OSError, ValueError):
                pass


def parse_gfxinfo(text: str) -> dict[str, object]:
    def find_int(pat: str) -> Optional[int]:
        m = re.search(pat, text)
        return int(m.group(1)) if m else None

    def find_float(pat: str) -> Optional[float]:
        m = re.search(pat, text)
        return float(m.group(1)) if m else None

    total = find_int(r"Total frames rendered:\s*(\d+)")
    janky = find_int(r"Janky frames:\s*(\d+)")
    janky_pct = find_float(r"Janky frames:\s*\d+\s*\(([0-9.]+)%\)")
    p50 = find_int(r"50th percentile:\s*(\d+)ms")
    p90 = find_int(r"90th percentile:\s*(\d+)ms")
    p95 = find_int(r"95th percentile:\s*(\d+)ms")
    p99 = find_int(r"99th percentile:\s*(\d+)ms")
    missed_vsync = find_int(r"Number Missed Vsync:\s*(\d+)")
    slow_ui = find_int(r"Number Slow UI thread:\s*(\d+)")
    slow_draw = find_int(r"Number Slow issue draw commands:\s*(\d+)")
    return {
        "total_frames": total,
        "janky_frames": janky,
        "janky_pct": janky_pct,
        "p50_ms": p50,
        "p90_ms": p90,
        "p95_ms": p95,
        "p99_ms": p99,
        "missed_vsync": missed_vsync,
        "slow_ui_thread": slow_ui,
        "slow_draw": slow_draw,
    }
