#!/usr/bin/env bash
# Build only the independent SDK driver. No project classes, mapping file or private application API.
set -euo pipefail
cd "$(dirname "$0")/.."
sdk="$ANDROID_HOME/build-tools/35.0.0"
api="$ANDROID_HOME/platforms/android-35/android.jar"
lib="${GRADLE_USER_HOME:-$HOME/.gradle}/caches/modules-2/files-2.1"
src="$PWD/test-fixtures/delivery"
work="$(mktemp -d)"
out="$PWD/build/audit"
mkdir -p "$work"/{classes,dex,assets,plugin} "$out"
zxing=$(find "$lib/com.google.zxing/core/3.5.4" -name core-3.5.4.jar -print -quit)
http=$(find "$lib/org.nanohttpd/nanohttpd/2.3.1" -name nanohttpd-2.3.1.jar -print -quit)
javac --release 8 -cp "$api" -d "$work/plugin" test-fixtures/m467/stubs/com/github/catvod/crawler/Spider.java "$src/"{Init,Probe}.java
javac --release 8 -cp "$api:$zxing:$http" -d "$work/classes" "$src/Driver.java"
cd "$work"
"$sdk/d8" --lib "$api" --min-api 26 --classpath plugin --output assets/probe.jar plugin/com/github/catvod/spider/*.class
"$sdk/d8" --lib "$api" --min-api 26 --classpath "$zxing" --classpath "$http" --output dex classes/tv/herrin/audit/*.class
# Five hours of original synthetic video. A 20 second accelerated hold must not hit the end.
ffmpeg -v error -f lavfi -i 'color=c=blue:size=320x180:rate=2:duration=18000' -an -c:v libx264 -threads 2 -preset ultrafast -g 4 -pix_fmt yuv420p -movflags +faststart assets/probe.mp4
"$sdk/aapt" package -f -M "$src/AndroidManifest.xml" -I "$api" -A assets -F unsigned.apk
(cd dex && zip -q ../unsigned.apk classes.dex)
"$sdk/zipalign" 4 unsigned.apk aligned.apk
"$sdk/apksigner" sign --ks "${ANDROID_USER_HOME:-$HOME/.android}/debug.keystore" --ks-pass pass:android --key-pass pass:android --out "$out/driver.apk" aligned.apk
"$sdk/apksigner" verify "$out/driver.apk"
