"""Automatic privacy redaction for real-device logs, diagnostics, and reports.

Never persists tokens, cookies, cloud-drive credentials, WebDAV credentials,
pairing tokens, or private media URLs in logs or generated reports.
"""
from __future__ import annotations

import re
from typing import Any
from urllib.parse import urlsplit

SAFE_PUBLIC_HOSTS = {
    "www.饭太硬.net",
    "www.xn--sss604efuw.net",
    "饭太硬.net",
    "xn--sss604efuw.net",
    "github.com",
    "api.themoviedb.org",
    "image.tmdb.org",
}

_SENSITIVE_KV = re.compile(
    r"(?i)(\b(?:authorization|cookie|set-cookie|x-herrin-session|x-api-key|api[_-]?key|"
    r"access[_-]?token|refresh[_-]?token|id[_-]?token|token|password|passwd|pwd|secret|"
    r"bduss|stoken|ptoken|pan_token|__pus|session[_-]?id|pairing|ticket|signature|sign|"
    r"credential|username|user)\b\s*[:=]\s*)(\"[^\"]*\"|'[^']*'|[^\s,;}\]]+)"
)
_BEARER_OR_BASIC = re.compile(r"(?i)\b(Bearer|Basic)\s+[A-Za-z0-9._~+/=-]{6,}")
_JWT = re.compile(r"\beyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}\b")
_URL_RE = re.compile(r"(?i)\b(https?|webdavs?|smb|davs?)://[^\s\"'<>)\]]+")
_PRIVATE_IP_PORT_PATH = re.compile(
    r"\b(?:10\.\d{1,3}\.\d{1,3}\.\d{1,3}|192\.168\.\d{1,3}\.\d{1,3}|"
    r"172\.(?:1[6-9]|2\d|3[0-1])\.\d{1,3}\.\d{1,3})(?::\d{2,5})?(/[^\s\"'<>)\]]+)"
)
_PAIRING_FRAGMENT = re.compile(r"#([A-Za-z0-9_-]{12,})")


def _redact_url(match: re.Match[str]) -> str:
    raw = match.group(0)
    try:
        parsed = urlsplit(raw)
    except Exception:
        return "<URL_REDACTED>"
    host = (parsed.hostname or "").lower()
    scheme = parsed.scheme.lower()
    if host in SAFE_PUBLIC_HOSTS and not parsed.username and not parsed.password:
        clean_path = parsed.path or ""
        if parsed.query or parsed.fragment:
            return f"{scheme}://{parsed.netloc}{clean_path}?<QUERY_REDACTED>"
        return f"{scheme}://{parsed.netloc}{clean_path}"
    if host in ("127.0.0.1", "localhost"):
        port = f":{parsed.port}" if parsed.port else ""
        return f"{scheme}://{host}{port}/<LOCAL_PROXY_REDACTED>"
    if host.startswith(("192.168.", "10.", "172.")):
        return f"{scheme}://<LAN_HOST_REDACTED>/<PATH_REDACTED>"
    # Public or private third-party media/cloud URL: strip credentials, path, query, fragment
    host_label = "<PRIVATE_HOST_REDACTED>"
    if host and any(
        host.endswith(suffix)
        for suffix in (
            ".baidupcs.com",
            ".baidu.com",
            ".quark.cn",
            ".uc.cn",
            ".aliyundrive.com",
            ".alipan.com",
            ".115.com",
            ".189.cn",
        )
    ):
        parts = host.split(".")
        host_label = "*." + ".".join(parts[-2:])
    return f"{scheme}://{host_label}/<MEDIA_URL_REDACTED>"


def redact_text(text: str) -> str:
    if not text:
        return text
    out = _URL_RE.sub(_redact_url, text)
    out = re.sub(r'(?i)(\b(?:set-cookie|cookie)\s*:\s*)[^\r\n]*?(?=\s+https?://|[\r\n]|$)', r'\1<REDACTED>', out)
    out = re.sub(r'(?i)("(?:cookie|token|pairing|session|password|authorization|ticket)"\s*:\s*)"[^"]*"', r'\1"<REDACTED>"', out)
    out = _BEARER_OR_BASIC.sub(r"\1 <REDACTED>", out)
    out = _JWT.sub("<JWT_REDACTED>", out)
    out = _SENSITIVE_KV.sub(r"\1<REDACTED>", out)
    out = _PRIVATE_IP_PORT_PATH.sub(r"<LAN_HOST_REDACTED>/<PATH_REDACTED>", out)
    out = _PAIRING_FRAGMENT.sub("#<PAIRING_REDACTED>", out)
    return out


def redact_value(value: Any) -> Any:
    if isinstance(value, str):
        return redact_text(value)
    if isinstance(value, dict):
        result = {}
        for k, v in value.items():
            key_lower = str(k).lower()
            if key_lower not in ("authorization_event_count", "authorization_events") and any(
                tok in key_lower
                for tok in (
                    "password",
                    "passwd",
                    "token",
                    "cookie",
                    "secret",
                    "credential",
                    "pairing",
                    "ticket",
                    "authorization",
                    "x-herrin-session",
                )
            ):
                result[k] = "<REDACTED>"
            else:
                result[k] = redact_value(v)
        return result
    if isinstance(value, list):
        return [redact_value(item) for item in value]
    return value
