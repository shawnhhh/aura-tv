#!/usr/bin/env bash
# Original synthetic streams for the decoder integration tests. FFmpeg 7.1+.
set -euo pipefail
cd "$(dirname "$0")/.."
out=app/src/androidTest/assets/decoders
mkdir -p "$out"
clip() {
    local name=$1 video=$2 audio=$3
    shift 3
    ffmpeg -v error -nostdin -y -f lavfi -i 'testsrc2=size=128x80:rate=10:duration=4' \
        -f lavfi -i 'sine=frequency=440:sample_rate=48000:duration=4' \
        -map 0:v -map 1:a -threads 2 -c:v "$video" -g 10 -pix_fmt yuv420p \
        -c:a "$audio" -ac 2 -strict experimental -map_metadata -1 -fflags +bitexact "$@" "$out/$name"
    ffprobe -loglevel error -show_entries stream=codec_name,profile,pix_fmt -of csv=p=0 "$out/$name"
}
clip high10.mp4 libx264 aac -profile:v high10 -pix_fmt yuv420p10le -movflags +faststart
clip main10.mkv libx265 dca -b:a 768k -pix_fmt yuv420p10le -x265-params pools=none:log-level=error
clip av1.mkv libaom-av1 eac3 -cpu-used 8 -crf 35
clip vp8.webm libvpx libvorbis -deadline realtime
clip vp9.webm libvpx-vp9 libopus -deadline realtime
clip mpeg2.ts mpeg2video ac3 -r 25 -muxdelay 0
clip avc-flac.mkv libx264 flac
clip avc-truehd.mkv libx264 truehd
clip avc-mp3.mkv libx264 libmp3lame
