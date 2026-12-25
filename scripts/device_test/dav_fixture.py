"""Read-only WebDAV fixture. Only an isolated test install may import it."""
from __future__ import annotations

from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
import re
import secrets
from threading import Thread
import time

from .adb_driver import AUDIT_PACKAGE


class DavHandler(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_PROPFIND(self):
        self.rfile.read(int(self.headers.get("Content-Length", "0")))
        files = self.server.files
        if self.path.rstrip("/") == "/audit":
            paths = ["/audit/"] + ([] if self.headers.get("Depth") == "0" else files)
        elif self.path in files:
            paths = [self.path]
        else:
            return self.send_error(404)
        rows = []
        for path in paths:
            directory = path.endswith("/")
            kind = "<d:collection/>" if directory else ""
            size = 0 if directory else self.server.asset.stat().st_size
            rows.append(f"""<d:response><d:href>{path}</d:href><d:propstat><d:prop>
                <d:resourcetype>{kind}</d:resourcetype><d:getcontentlength>{size}</d:getcontentlength>
                <d:getlastmodified>Mon, 14 Dec 2026 08:00:00 GMT</d:getlastmodified>
                </d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>""")
        body = ('<?xml version="1.0"?><d:multistatus xmlns:d="DAV:">' +
                ''.join(rows) + '</d:multistatus>').encode()
        self.send_response(207)
        self.send_header("Content-Type", "application/xml")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_HEAD(self):
        self.do_GET()

    def do_GET(self):
        if self.path not in self.server.files:
            return self.send_error(404)
        size = self.server.asset.stat().st_size
        start, end = 0, size - 1
        header = self.headers.get("Range")
        if header:
            match = re.fullmatch(r"bytes=(\d+)-(\d*)", header)
            if not match:
                return self.send_error(416)
            start, end = int(match[1]), min(int(match[2] or end), end)
            if end < start:
                return self.send_error(416)
        if header and self.command == "GET":
            self.server.range_requests += 1
        self.send_response(206 if header else 200)
        self.send_header("Content-Type", "video/x-matroska")
        self.send_header("Accept-Ranges", "bytes")
        self.send_header("Content-Length", str(end-start+1))
        if header:
            self.send_header("Content-Range", f"bytes {start}-{end}/{size}")
        self.end_headers()
        if self.command == "HEAD":
            return
        try:
            with self.server.asset.open("rb") as src:
                src.seek(start)
                while src.tell() <= end:
                    chunk = src.read(min(65536, end+1-src.tell()))
                    if not chunk:
                        break
                    self.wfile.write(chunk)
                    self.server.transferred += len(chunk)
        except (ConnectionResetError, BrokenPipeError):
            pass


@contextmanager
def serve_fixture(driver, asset: Path):
    if driver.package != AUDIT_PACKAGE:
        raise ValueError("ISOLATED_PACKAGE_REQUIRED")
    with ThreadingHTTPServer(("127.0.0.1", 0), DavHandler) as server:
        server.asset = asset
        # Each test is a different synthetic work. Never resume a previous
        # episode at the end or clear the user's watch positions.
        server.title = "HerrinAudit" + "".join(secrets.choice("abcdefghijklmnpqrstuvwxyz") for _ in range(8))
        server.files = [f"/audit/{server.title}.S0{s}E0{e}.{tag}.mkv"
                        for s, e in ((1, 1), (1, 2), (2, 1)) for tag in ("BluRay", "Remux")]
        server.transferred = server.range_requests = 0
        port = server.server_port
        driver.run("reverse", "--no-rebind", "tcp:17673", f"tcp:{port}")
        thread = Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            yield server
        finally:
            server.shutdown()
            thread.join()
            driver.run("reverse", "--remove", "tcp:17673", check=False)


class LibraryAudit:
    """Store only counts and pass flags. No file paths, account data or titles."""
    def __init__(self, server=None):
        self.server = server
        self.recovered = self.revoked = self.incremental = False
        self.before = self.after = 0

    def inspect_library(self, post):
        if self.server is None:
            return

        def read(route, **data):
            status, obj = post("/personal" + route, data)
            if status != 200 or not obj.get("ok"):
                raise ValueError("FIXTURE_LIBRARY_UNAVAILABLE")
            return obj

        state = read("")
        existing = state.get("connections", [])
        if existing:
            # Refuse to modify any existing library except the dedicated fixture.
            if len(existing) != 1 or existing[0]["name"] != "HerrinAudit":
                raise ValueError("UNEXPECTED_EXISTING_LIBRARY")
            folder = state["folders"][0]["id"]
            read("/refresh", id=folder)
        else:
            result = read("/save", name="HerrinAudit", protocol="http",
                          address="http://127.0.0.1:17673/audit/", path="")
            folder = result["folderId"]

        def snapshot(count):
            for _ in range(35):
                rows = read("")["media"]
                files = {row["id"]: (row.get("season"), row.get("episode")) for row in rows}
                if len(files) == count:
                    return files
                time.sleep(0.5)
            raise ValueError("INDEX_COUNT_MISMATCH")

        before = snapshot(6)
        time.sleep(1)  # Allow publication of the initial scan transaction.
        self.before = len(before)
        self.server.files += [f"/audit/{self.server.title}.S02E02.{tag}.mkv" for tag in ("BluRay", "Remux")]
        read("/refresh", id=folder)
        after = snapshot(8)
        self.after = len(after)
        self.incremental = (before.items() <= after.items() and
                            all(list(after.values()).count((str(s), str(e))) == 2
                                for s in (1, 2) for e in (1, 2)))
