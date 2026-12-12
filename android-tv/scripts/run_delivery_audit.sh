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
adb install -r build/audit/driver.apk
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
    adb shell pm clear tv.herrin.app | grep Success
    file="build/delivery-evidence/$variant.txt"
    sha256sum "$apk" | tee "$file"
    if ! timeout 360 adb shell am instrument -w -r -e variant "$variant" -e commit "$GITHUB_SHA" tv.herrin.audit/tv.herrin.audit.Driver \
        | tr -d '\r' | grep -E '^INSTRUMENTATION_(RESULT: (steps|audit)=|CODE: )' | tee -a "$file" ||
        ! grep -qx "INSTRUMENTATION_RESULT: audit=PASS-$variant" "$file"; then
        failed=1
    fi
done
exit "$failed"
