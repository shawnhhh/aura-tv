"""Multi-ABI APK selector and APK v1/v2/v3 signing certificate guard.

Pure Python + OpenSSL implementation so macOS hosts without JDK/apksigner can
still perform strict ABI matching and signature parity verification prior to any
overwrite installation. Never clears app data or uninstalls existing packages.
"""
from __future__ import annotations

import hashlib
import re
import struct
import subprocess
import zipfile
from dataclasses import dataclass
from pathlib import Path
from typing import Iterable, Optional

APK_SIG_BLOCK_MAGIC = b"APK Sig Block 42"
APK_SIG_SCHEME_V2_ID = 0x7109871A
APK_SIG_SCHEME_V3_ID = 0xF05368C0
APK_SIG_SCHEME_V31_ID = 0x1B93AD61


@dataclass(frozen=True)
class ApkInfo:
    path: Path
    size_bytes: int
    sha256: str
    abis: tuple[str, ...]
    so_count: int
    cert_sha256: str
    cert_subject: str
    signature_scheme: str
    variant_class: str
    package_name: Optional[str] = None
    version_code: Optional[int] = None
    version_name: Optional[str] = None
    debuggable: Optional[bool] = None


def _sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


def _extract_v2_v3_certs(apk_path: Path) -> tuple[list[bytes], str]:
    """Parse APK Signing Block (v2 / v3) per AOSP specification to extract X.509 DER certs."""
    data = apk_path.read_bytes()
    # Find End of Central Directory (EOCD) record (0x06054b50)
    search_start = max(0, len(data) - 65557)
    eocd_pos = data.rfind(b"PK\x05\x06", search_start)
    if eocd_pos < 0 or eocd_pos + 22 > len(data):
        return [], ""
    cd_offset = struct.unpack_from("<I", data, eocd_pos + 16)[0]
    if cd_offset < 32 or cd_offset > len(data):
        return [], ""
    if data[cd_offset - 16 : cd_offset] != APK_SIG_BLOCK_MAGIC:
        return [], ""
    block_size_footer = struct.unpack_from("<Q", data, cd_offset - 24)[0]
    block_start = cd_offset - block_size_footer - 8
    if block_start < 0:
        return [], ""
    block_size_header = struct.unpack_from("<Q", data, block_start)[0]
    if block_size_header != block_size_footer:
        return [], ""

    pairs_start = block_start + 8
    pairs_end = cd_offset - 24
    offset = pairs_start
    found: dict[int, bytes] = {}
    while offset + 12 <= pairs_end:
        pair_len = struct.unpack_from("<Q", data, offset)[0]
        pair_id = struct.unpack_from("<I", data, offset + 8)[0]
        val_start = offset + 12
        val_end = offset + 8 + pair_len
        if val_end > pairs_end:
            break
        if pair_id in (APK_SIG_SCHEME_V31_ID, APK_SIG_SCHEME_V3_ID, APK_SIG_SCHEME_V2_ID):
            found[pair_id] = data[val_start:val_end]
        offset = val_end

    def _read_len_prefixed(buf: bytes, pos: int) -> tuple[bytes, int]:
        length = struct.unpack_from("<I", buf, pos)[0]
        return buf[pos + 4 : pos + 4 + length], pos + 4 + length

    # Prefer v3 -> v2 (matching Android 9+ verification)
    for scheme_id, scheme_name in (
        (APK_SIG_SCHEME_V3_ID, "v3"),
        (APK_SIG_SCHEME_V2_ID, "v2"),
    ):
        payload = found.get(scheme_id)
        if not payload:
            continue
        try:
            signers_seq, _ = _read_len_prefixed(payload, 0)
            signer, _ = _read_len_prefixed(signers_seq, 0)
            signed_data, _ = _read_len_prefixed(signer, 0)
            pos = 0
            # signed_data: digests, certificates, ...
            _, pos = _read_len_prefixed(signed_data, pos)
            certs_seq, _ = _read_len_prefixed(signed_data, pos)
            certs: list[bytes] = []
            cpos = 0
            while cpos + 4 <= len(certs_seq):
                cert_der, cpos = _read_len_prefixed(certs_seq, cpos)
                certs.append(cert_der)
            if certs:
                return certs, scheme_name
        except Exception:
            continue
    return [], ""


def _extract_v1_cert_der(apk_path: Path) -> Optional[bytes]:
    with zipfile.ZipFile(apk_path, "r") as z:
        cert_entries = [
            n
            for n in z.namelist()
            if n.startswith("META-INF/") and n.upper().endswith((".RSA", ".DSA", ".EC"))
        ]
        if not cert_entries:
            return None
        pkcs7_der = z.read(cert_entries[0])
    p = subprocess.run(
        ["openssl", "pkcs7", "-inform", "DER", "-print_certs"],
        input=pkcs7_der,
        capture_output=True,
        check=True,
    )
    p_der = subprocess.run(
        ["openssl", "x509", "-outform", "DER"],
        input=p.stdout,
        capture_output=True,
        check=True,
    )
    return p_der.stdout


def _describe_cert_der(cert_der: bytes) -> tuple[str, str]:
    sha256 = hashlib.sha256(cert_der).hexdigest()
    subject = ""
    try:
        p = subprocess.run(
            ["openssl", "x509", "-inform", "DER", "-noout", "-subject"],
            input=cert_der,
            capture_output=True,
            check=True,
        )
        subject = p.stdout.decode("utf-8", errors="replace").strip()
    except Exception:
        subject = "unknown"
    return sha256, subject


def classify_variant(abis: Iterable[str]) -> str:
    abi_set = set(abis)
    if not abi_set:
        return "noarch"
    if abi_set == {"arm64-v8a"}:
        return "arm64-v8a"
    if abi_set == {"armeabi-v7a"}:
        return "armeabi-v7a"
    if abi_set.issubset({"arm64-v8a", "armeabi-v7a", "armeabi"}):
        return "arm-multi"
    if "arm64-v8a" in abi_set and ("x86" in abi_set or "x86_64" in abi_set):
        return "universal"
    return "+".join(sorted(abi_set))


def _parse_axml_manifest_attrs(apk_path: Path) -> tuple[Optional[str], Optional[int], Optional[str], Optional[bool]]:
    """Minimal Android Binary XML (AXML) reader for package/versionCode/versionName/debuggable."""
    try:
        with zipfile.ZipFile(apk_path, "r") as z:
            raw = z.read("AndroidManifest.xml")
    except Exception:
        return None, None, None, None

    if len(raw) < 8 or struct.unpack_from("<H", raw, 0)[0] != 0x0003:
        return None, None, None, None

    strings: list[str] = []
    pos = 8
    package_name = None
    version_code = None
    version_name = None
    debuggable = False

    def decode_str_pool(buf: bytes) -> list[str]:
        str_count = struct.unpack_from("<I", buf, 8)[0]
        flags = struct.unpack_from("<I", buf, 16)[0]
        strings_start = struct.unpack_from("<I", buf, 20)[0]
        is_utf8 = bool(flags & (1 << 8))
        offsets = [struct.unpack_from("<I", buf, 28 + 4 * i)[0] for i in range(str_count)]
        out = []
        for off in offsets:
            p = strings_start + off
            if p >= len(buf):
                out.append("")
                continue
            if is_utf8:
                # skip UTF-16 length (1-2 bytes)
                if buf[p] & 0x80:
                    p += 2
                else:
                    p += 1
                if buf[p] & 0x80:
                    b_len = ((buf[p] & 0x7F) << 8) | buf[p + 1]
                    p += 2
                else:
                    b_len = buf[p]
                    p += 1
                out.append(buf[p : p + b_len].decode("utf-8", errors="replace"))
            else:
                u16_len = struct.unpack_from("<H", buf, p)[0]
                p += 2
                if u16_len & 0x8000:
                    u16_len = ((u16_len & 0x7FFF) << 16) | struct.unpack_from("<H", buf, p)[0]
                    p += 2
                out.append(buf[p : p + u16_len * 2].decode("utf-16le", errors="replace"))
        return out

    while pos + 8 <= len(raw):
        ctype, hdr_size, csize = struct.unpack_from("<HHI", raw, pos)
        if csize < 8 or pos + csize > len(raw):
            break
        if ctype == 0x0001:  # RES_STRING_POOL_TYPE
            strings = decode_str_pool(raw[pos : pos + csize])
        elif ctype == 0x0102:  # RES_XML_START_ELEMENT_TYPE
            name_idx = struct.unpack_from("<I", raw, pos + 20)[0]
            attr_start = struct.unpack_from("<H", raw, pos + 24)[0]
            attr_size = struct.unpack_from("<H", raw, pos + 26)[0]
            attr_count = struct.unpack_from("<H", raw, pos + 28)[0]
            elem = strings[name_idx] if name_idx < len(strings) else ""
            if elem in ("manifest", "application"):
                # attributeStart is relative to ResXMLTree_attrExt, after the node header.
                base = pos + hdr_size + attr_start
                for i in range(attr_count):
                    aoff = base + i * attr_size
                    if aoff + 20 > pos + csize:
                        break
                    aname_idx = struct.unpack_from("<I", raw, aoff + 4)[0]
                    raw_val_idx = struct.unpack_from("<i", raw, aoff + 8)[0]
                    val_type = raw[aoff + 15]
                    val_data = struct.unpack_from("<I", raw, aoff + 16)[0]
                    aname = strings[aname_idx] if aname_idx < len(strings) else ""
                    if elem == "manifest":
                        if raw_val_idx < 0 and val_type == 3:
                            raw_val_idx = val_data
                        if aname == "package" and 0 <= raw_val_idx < len(strings):
                            package_name = strings[raw_val_idx]
                        elif aname == "versionCode" and val_type in (0x10, 0x11):
                            version_code = int(val_data)
                        elif aname == "versionName" and 0 <= raw_val_idx < len(strings):
                            version_name = strings[raw_val_idx]
                    elif elem == "application" and aname == "debuggable":
                        debuggable = bool(val_data != 0)
        pos += csize

    return package_name, version_code, version_name, debuggable


def inspect_apk(apk_path: Path) -> ApkInfo:
    apk_path = apk_path.resolve()
    if not apk_path.is_file():
        raise FileNotFoundError(f"APK not found: {apk_path}")

    with zipfile.ZipFile(apk_path, "r") as z:
        so_entries = [n for n in z.namelist() if n.startswith("lib/") and n.endswith(".so")]
        abis = tuple(sorted({n.split("/")[1] for n in so_entries if len(n.split("/")) == 3}))

    certs, scheme = _extract_v2_v3_certs(apk_path)
    if certs:
        cert_sha256, cert_subject = _describe_cert_der(certs[0])
    else:
        v1 = _extract_v1_cert_der(apk_path)
        if not v1:
            raise ValueError(f"UNSIGNED_OR_UNREADABLE_APK: {apk_path.name}")
        cert_sha256, cert_subject = _describe_cert_der(v1)
        scheme = "v1"

    pkg, vcode, vname, dbg = _parse_axml_manifest_attrs(apk_path)
    return ApkInfo(
        path=apk_path,
        size_bytes=apk_path.stat().st_size,
        sha256=_sha256_file(apk_path),
        abis=abis,
        so_count=len(so_entries),
        cert_sha256=cert_sha256,
        cert_subject=cert_subject,
        signature_scheme=scheme,
        variant_class=classify_variant(abis),
        package_name=pkg,
        version_code=vcode,
        version_name=vname,
        debuggable=dbg,
    )


def select_best_apk(candidate: Path, device_abilist: list[str]) -> tuple[ApkInfo, list[ApkInfo]]:
    """Select best ABI-matching APK from a single APK path or directory of APKs."""
    candidate = candidate.resolve()
    apk_paths = [candidate] if candidate.is_file() else sorted(candidate.rglob("*.apk"))
    if not apk_paths:
        raise FileNotFoundError(f"No .apk files found under {candidate}")

    inspected = [inspect_apk(p) for p in apk_paths]
    preferred_abi = device_abilist[0] if device_abilist else "arm64-v8a"
    device_set = set(device_abilist)

    def score(info: ApkInfo) -> tuple[int, int, int]:
        abi_set = set(info.abis)
        if not abi_set:
            return (1, 0, -info.size_bytes)  # noarch fallback
        compatible = abi_set & device_set
        if not compatible:
            return (-1, 0, 0)  # incompatible (e.g., x86-only on ARM TV)
        # Prefer exact primary ABI > compact ARM multi-ABI > universal > secondary ABI
        if abi_set == {preferred_abi}:
            tier = 5
        elif preferred_abi in abi_set and info.variant_class == "arm-multi":
            tier = 4
        elif preferred_abi in abi_set and info.variant_class == "universal":
            tier = 3
        elif preferred_abi in abi_set:
            tier = 3
        else:
            tier = 2
        # Prefer non-debuggable R8 release/perf over debug when both exist in a directory
        release_pref = 1 if info.debuggable is False else 0
        return (tier, release_pref, -info.size_bytes)

    compatible = [i for i in inspected if score(i)[0] > 0]
    if not compatible:
        raise ValueError(
            f"NO_COMPATIBLE_ABI_APK: device={device_abilist}, candidates={[(i.path.name, i.abis) for i in inspected]}"
        )
    best = max(compatible, key=score)
    return best, inspected


def verify_safe_overwrite(
    installed_cert_sha256: Optional[str],
    installed_version_code: Optional[int],
    installed_package: str,
    candidate: ApkInfo,
) -> dict[str, object]:
    """Enforce zero-data-loss install policy: abort on signature mismatch or downgrade."""
    if not candidate.package_name or candidate.version_code is None or candidate.debuggable is None:
        raise ValueError("APK_MANIFEST_UNREADABLE")
    if installed_version_code is not None and not installed_cert_sha256:
        raise ValueError("INSTALLED_CERT_UNREADABLE")
    if candidate.package_name != installed_package:
        raise ValueError(
            f"PACKAGE_MISMATCH: installed={installed_package} candidate={candidate.package_name}"
        )
    if installed_cert_sha256:
        if installed_cert_sha256.lower() != candidate.cert_sha256.lower():
            raise ValueError(
                "SIGNATURE_MISMATCH_ABORT: installed cert "
                f"{installed_cert_sha256[:16]}... != candidate cert {candidate.cert_sha256[:16]}... "
                "(refusing uninstall or pm clear to protect user data)"
            )
    if installed_version_code is not None and candidate.version_code is not None:
        if candidate.version_code < installed_version_code:
            raise ValueError(
                f"VERSION_DOWNGRADE_ABORT: installed={installed_version_code} > candidate={candidate.version_code}"
            )
    return {
        "safe_to_overwrite": True,
        "signature_matched": bool(installed_cert_sha256),
        "installed_cert_sha256": installed_cert_sha256,
        "candidate_cert_sha256": candidate.cert_sha256,
        "installed_version_code": installed_version_code,
        "candidate_version_code": candidate.version_code,
        "candidate_variant": candidate.variant_class,
        "candidate_debuggable": candidate.debuggable,
    }
