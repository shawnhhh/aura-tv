#!/usr/bin/env bash
# Original 4K AVC, six independent low-amplitude noise channels.
set -euo pipefail
out="${1:-.local-test-artifacts/fixtures}"
mkdir -p "$out"
ff="${FFMPEG:-ffmpeg}"
"$ff" -v error -nostdin -n -f lavfi -i 'testsrc2=size=3840x2160:rate=24:duration=4' \
  -f lavfi -i 'aevalsrc=0.06*(random(0)-0.5)|0.06*(random(1)-0.5)|0.06*(random(2)-0.5)|0.06*(random(3)-0.5)|0.06*(random(4)-0.5)|0.06*(random(5)-0.5):s=48000:d=4:c=5.1' \
  -c:v libx264 -threads 2 -preset ultrafast -pix_fmt yuv420p -g 24 -maxrate 16M -bufsize 16M -c:a flac -sample_fmt s16 -frame_size 4096 "$out/clip.mkv"
"$ff" -v error -nostdin -n -stream_loop 39 -i "$out/clip.mkv" -c copy "$out/flac-4k.mkv"
"$ff" -v error -i "$out/flac-4k.mkv" -map 0:a -t 0.2 -c copy -f framecrc - |
  awk -F, '/^0,/ {print "FLAC packet bytes", $5; if ($5+0 > 32768) ok=1} END {exit !ok}'
