"""Original 4K video on the CI host, accessed only through the test ADB tunnel."""
import json
import re
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from subprocess import check_output, run
import sys


def generate(path, loops=2250):
    # Encode eight seconds once. Re-mux the real samples with increasing PTS
    # and 64-bit file offsets, without transcoding five hours on the runner.
    clip = path.with_name("eight-seconds.mp4")
    run(["ffmpeg", "-nostdin", "-v", "error", "-y", "-f", "lavfi", "-i",
         "testsrc2=size=3840x2160:rate=2:duration=8", "-an", "-c:v", "libx264",
         "-threads", "2", "-preset", "ultrafast", "-tune", "zerolatency", "-g", "4",
         "-pix_fmt", "yuv420p", "-b:v", "2100k", "-minrate", "2100k", "-maxrate", "2100k",
         "-bufsize", "2100k", "-x264-params", "nal-hrd=cbr", str(clip)], check=True)
    run(["ffmpeg", "-nostdin", "-v", "error", "-y", "-stream_loop", str(loops - 1),
         "-i", str(clip), "-c", "copy", "-movflags", "+faststart", str(path)], check=True)
    info = json.loads(check_output(["ffprobe", "-v", "error", "-select_streams", "v:0",
                                  "-show_entries", "stream=width,height,duration,nb_frames",
                                  "-of", "json", str(path)]))["streams"][0]
    assert (info["width"], info["height"]) == (3840, 2160)
    assert int(info["nb_frames"]) == loops * 16 and float(info["duration"]) == loops * 8
    print("UHD controlled source", info, "bytes", path.stat().st_size, flush=True)


class Media(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_GET(self):
        if self.path != "/fixture.mp4":
            return self.send_error(404)
        size = self.server.video.stat().st_size
        start = 0
        raw = self.headers.get("Range")
        if raw is not None:
            match = re.fullmatch(r"bytes=([0-9]{1,18})-", raw)
            if not match or int(match[1]) >= size:
                return self.send_error(416)
            start = int(match[1])
        self.send_response(206 if raw is not None else 200)
        self.send_header("Content-Type", "video/mp4")
        self.send_header("Accept-Ranges", "bytes")
        if raw is not None:
            self.send_header("Content-Range", f"bytes {start}-{size-1}/{size}")
        self.send_header("Content-Length", str(size-start))
        try:
            self.end_headers()
            with self.server.video.open("rb") as source:
                source.seek(start)
                while data := source.read(65536):
                    self.wfile.write(data)
        except (BrokenPipeError, ConnectionResetError):
            pass  # cancelled on a player seek or when the probe closes


if __name__ == "__main__":
    video = Path("build/audit/uhd.mp4")
    if sys.argv[1:] == ["generate"]:
        generate(video)
    else:
        assert sys.argv[1:] == ["serve"]
        assert video.stat().st_size > 2**32
        with ThreadingHTTPServer(("127.0.0.1", 17673), Media) as server:
            server.video = video
            server.serve_forever()
