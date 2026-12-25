#!/usr/bin/env bash
# Build only the independent SDK driver. No project classes, mapping file or private application API.
set -euo pipefail
cd "$(dirname "$0")/.."
root="$PWD"
sdk="$ANDROID_HOME/build-tools/35.0.0"
api="$ANDROID_HOME/platforms/android-35/android.jar"
lib="${GRADLE_USER_HOME:-$HOME/.gradle}/caches/modules-2/files-2.1"
src="$PWD/test-fixtures/delivery"
work="$(mktemp -d)"
out="$PWD/build/audit"
trap 'rm -rf "$work"' EXIT
# AGP may resolve the debug store outside ~/.android on CI. Use its actual
# signing configuration, never generate a replacement after the APKs exist.
report=$(gradle --offline --no-daemon --console=plain :app:signingReport)
store=$(printf '%s\n' "$report" | awk '/^Variant: / {debug=($2=="debug")} debug && /^Store: / {sub(/^Store: /,""); print; exit}')
alias=$(printf '%s\n' "$report" | awk '/^Variant: / {debug=($2=="debug")} debug && /^Alias: / {sub(/^Alias: /,""); print; exit}')
if [[ -z "$store" || ! -f "$store" || -z "$alias" ]]; then
    echo "AGP debug signing store or alias is unavailable; refusing to replace the signer" >&2
    exit 1
fi
cert_digest() {
    "$sdk/apksigner" verify --print-certs "$1" | awk '/^Signer #1 certificate SHA-256 digest: / {print $NF}'
}
python3 scripts/verify_decoder_bundle.py app/build/outputs/apk/debug/app-debug.apk app/build/outputs/apk/perf/app-perf.apk
debug_cert=$(cert_digest "$root/app/build/outputs/apk/debug/app-debug.apk")
perf_cert=$(cert_digest "$root/app/build/outputs/apk/perf/app-perf.apk")
[[ "$debug_cert" =~ ^[[:xdigit:]]{64}$ && "$debug_cert" == "$perf_cert" ]] || { echo "Delivery APK signer mismatch" >&2; exit 1; }
mkdir -p "$work"/{classes,dex,assets,plugin} "$out"
zxing=$(find "$lib/com.google.zxing/core/3.5.4" -name core-3.5.4.jar -print -quit)
http=$(find "$lib/org.nanohttpd/nanohttpd/2.3.1" -name nanohttpd-2.3.1.jar -print -quit)
javac --release 8 -cp "$api" -d "$work/plugin" test-fixtures/m467/stubs/com/github/catvod/crawler/Spider.java "$src/"{Init,Probe}.java
javac --release 8 -cp "$api:$zxing:$http" -d "$work/classes" "$src/Driver.java"
cp app/src/androidTest/assets/decoders/* "$work/assets/"
cd "$work"
"$sdk/d8" --lib "$api" --min-api 26 --classpath plugin --output assets/probe.jar plugin/com/github/catvod/spider/*.class
"$sdk/d8" --lib "$api" --min-api 26 --output dex classes/tv/herrin/audit/*.class "$zxing" "$http"
# Five hours of original synthetic video. A 20 second accelerated hold must not hit the end.
ffmpeg -v error -f lavfi -i 'color=c=blue:size=320x180:rate=2:duration=18000' -an -c:v libx264 -threads 2 -preset ultrafast -g 4 -pix_fmt yuv420p -movflags +faststart assets/probe.mp4
"$sdk/aapt" package -f -M "$src/AndroidManifest.xml" -I "$api" -A assets -F unsigned.apk
(cd dex && zip -q ../unsigned.apk classes*.dex)
"$sdk/zipalign" 4 unsigned.apk aligned.apk
"$sdk/apksigner" sign --ks "$store" --ks-key-alias "$alias" --ks-pass pass:android --key-pass pass:android --out "$out/driver.apk" aligned.apk
driver_cert=$(cert_digest "$out/driver.apk")
[[ "$driver_cert" == "$debug_cert" ]] || { echo "Independent driver signer mismatch" >&2; exit 1; }
# Build a compact ARM-only TV R8 APK (~16 MiB) by dropping x86/x86_64 emulator ABIs
# from the verified universal app-perf.apk while keeping identical DEX, resources,
# ART baseline profile, ARM64/ARMv7 FFmpeg decoders, and the exact same signer.
arm_dir="$root/app/build/outputs/apk/perf-arm"
mkdir -p "$arm_dir"
python3 - "$root/app/build/outputs/apk/perf/app-perf.apk" "$work/perf-arm-unsigned.apk" <<'PY'
import hashlib, sys, zipfile
src, dst = sys.argv[1], sys.argv[2]
REQ_ABIS = ("arm64-v8a", "armeabi-v7a")
REQ_LIBS = ("media3ext", "avcodec", "avutil", "swscale", "swresample")
arm_digests = {}
with zipfile.ZipFile(src, "r") as zin, zipfile.ZipFile(dst, "w") as zout:
    for info in zin.infolist():
        name = info.filename
        if name.startswith("lib/x86/") or name.startswith("lib/x86_64/"):
            continue
        if name.startswith("META-INF/") and (
            name == "META-INF/MANIFEST.MF" or name.endswith((".SF", ".RSA", ".DSA", ".EC"))
        ):
            continue
        data = zin.read(name)
        if name.startswith(("lib/arm64-v8a/", "lib/armeabi-v7a/")) and name.endswith(".so"):
            arm_digests[name] = hashlib.sha256(data).hexdigest()
        out_info = zipfile.ZipInfo(name, date_time=info.date_time)
        out_info.compress_type = info.compress_type
        out_info.external_attr = info.external_attr
        zout.writestr(out_info, data)
missing = [f"lib/{abi}/lib{lib}.so" for abi in REQ_ABIS for lib in REQ_LIBS if f"lib/{abi}/lib{lib}.so" not in arm_digests]
assert not missing, f"Missing required ARM decoder libs: {missing}"
PY
"$sdk/zipalign" -f -p 4 "$work/perf-arm-unsigned.apk" "$work/perf-arm-aligned.apk"
"$sdk/apksigner" sign --ks "$store" --ks-key-alias "$alias" --ks-pass pass:android --key-pass pass:android \
    --out "$arm_dir/app-perf-arm.apk" "$work/perf-arm-aligned.apk"
"$sdk/apksigner" verify "$arm_dir/app-perf-arm.apk"
arm_cert=$(cert_digest "$arm_dir/app-perf-arm.apk")
[[ "$arm_cert" == "$perf_cert" ]] || { echo "ARM perf APK signer mismatch" >&2; exit 1; }
python3 - "$root/app/build/outputs/apk/perf/app-perf.apk" "$arm_dir/app-perf-arm.apk" <<'PY'
import hashlib, sys, zipfile
REQ_ABIS = ("arm64-v8a", "armeabi-v7a")
REQ_LIBS = ("media3ext", "avcodec", "avutil", "swscale", "swresample")
def arm_map(path):
    with zipfile.ZipFile(path) as z:
        names = z.namelist()
        if any(n.startswith(("lib/x86/", "lib/x86_64/")) for n in names) and path.endswith("-arm.apk"):
            raise SystemExit("x86 ABI leaked into ARM APK")
        return {n: hashlib.sha256(z.read(n)).hexdigest() for n in names
                if n.startswith(("lib/arm64-v8a/", "lib/armeabi-v7a/")) and n.endswith(".so")}
u, a = arm_map(sys.argv[1]), arm_map(sys.argv[2])
missing = [f"lib/{abi}/lib{lib}.so" for abi in REQ_ABIS for lib in REQ_LIBS if f"lib/{abi}/lib{lib}.so" not in a]
assert u == a and not missing, f"ARM native parity mismatch (missing={missing})"
print(f"Verified {len(a)} identical ARM native libraries (including 10 FFmpeg/Media3 decoders) in {sys.argv[2]}")
PY
git -C "$root" rev-parse HEAD > "$arm_dir/SOURCE_COMMIT.txt"
(cd "$arm_dir" && sha256sum app-perf-arm.apk > SHA256SUMS.txt)
printf 'Delivery pair, ARM TV perf APK and independent driver certificate SHA-256: %s\n' "$driver_cert"
