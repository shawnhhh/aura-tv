#!/usr/bin/env bash
# Only on a disposable CI emulator. Never clear data on a connected TV.
set -euo pipefail
test "$GITHUB_ACTIONS" = true
test "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" = 1
test "$(adb shell getprop ro.build.version.sdk | tr -d '\r')" = 30
cd "$(dirname "$0")/.."
test "$(git rev-parse HEAD)" = "$GITHUB_SHA"
mkdir -p build/delivery-evidence
adb shell input keyevent 82
# The original on-device sample is required on every run. The separate
# multi-GB runner fixture exercises real HTTP seeks on 4K-capable decoders.
python3 scripts/delivery_uhd.py serve &
server=$!
trap 'kill "$server" 2>/dev/null || true; adb reverse --remove tcp:17673 || true' EXIT
adb reverse tcp:17673 tcp:17673
adb install -r build/audit/driver.apk
kill -0 "$server"
failed=0
for variant in perf debug; do
    dir="app/build/outputs/apk/$variant"
    apk="$dir/app-$variant.apk"
    test "$(cat "$dir/SOURCE_COMMIT.txt")" = "$GITHUB_SHA"
    sha256sum --check "$dir/SHA256SUMS.txt"
    "$ANDROID_HOME/build-tools/35.0.0/apksigner" verify --print-certs "$apk" | grep 'certificate SHA-256 digest'
    # Install both signed artifacts with replace semantics. Clear just the
    # disposable emulator's fixture state, before running the next variant.
    adb install -r "$apk"
    p=$(adb shell pm path tv.herrin.app | tr -d '\r' | sed -n 's/^package://p' | head -1)
    test -n "$p"
    adb pull "$p" "build/audit/$variant-installed.apk"
    cmp "$apk" "build/audit/$variant-installed.apk"
    for uhd in false true codecs; do
        label="$variant"
        if [[ "$uhd" == true ]]; then label="4K-$variant"; fi
        if [[ "$uhd" == codecs ]]; then label="codecs-$variant"; fi
        adb shell pm clear tv.herrin.app | grep Success
        file="build/delivery-evidence/$label.txt"
        sha256sum "$apk" | tee "$file"
        if ! timeout 360 adb shell am instrument -w -r -e variant "$variant" -e commit "$GITHUB_SHA" -e uhd "$uhd" tv.herrin.audit/tv.herrin.audit.Driver \
            | tr -d '\r' | grep -E '^INSTRUMENTATION_(RESULT: (steps|audit)=|CODE: )' | tee -a "$file"; then
            failed=1
        elif [[ "$uhd" == true ]] && grep -qx "INSTRUMENTATION_RESULT: audit=UNSUPPORTED-$label" "$file"; then
            echo "::warning::Missing 3840x2160 AVC decoder. $label runtime evidence unavailable."
        elif ! grep -qx "INSTRUMENTATION_RESULT: audit=PASS-$label" "$file"; then
            failed=1
        fi
    done
done
exit "$failed"
