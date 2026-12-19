# NextLib audio and video bridge

HERRIN uses the decoder portion of [NextLib v1.11.1-0.17.0](https://github.com/anilbeesetti/nextlib/tree/v1.11.1-0.17.0), by Anil Kumar Beesetti and contributors, distributed under [GPL v3](../../LICENSE-GPL-3.0.md). The worker retains its Android Open Source Project Apache 2.0 notice. Both renderers use the same FFmpeg runtime and the app’s existing Media3 components.

The [Maven Central release](https://repo.maven.apache.org/maven2/io/github/anilbeesetti/nextlib-media3ext/1.11.1-0.17.0/) provides the published sources and Android JNI libraries. Checksums are SHA-256.

| File | SHA-256 |
| --- | --- |
| nextlib-media3ext-1.11.1-0.17.0-sources.jar | `25bcf12ea4184cc4b214388d07d347aea9d49ae8010fe2be8bdf183192ccdc53` |
| nextlib-media3ext-1.11.1-0.17.0.aar | `792e782e082ed4281f9c583465b46a3cd5cbef8b988186fa8c633e0d8b864c5c` |

The native code runs on Android 23 and up. The full AAR targets a newer Android SDK and Media3 ABI. The Gradle task validates the digest, then copies only libmedia3ext, libavcodec, libavutil, libswresample and libswscale for armeabi-v7a, arm64-v8a, x86 and x86_64. Java source is compiled directly against the host's Media3 1.9.4. No AAR classes, Android resources, manifest, alternate renderer factory or subtitles are imported. The native FFmpeg component reports version 9.0.1 and includes dav1d.

## Changes on 2026-12-14

Seven source files originate in the sources JAR under the same namespace. Retain their names for JNI. HERRIN adapts DrainingDecoder to the polling Decoder API, starts its thread after successful initialization, and waits for it before freeing native state. FfmpegVideoDecoder accepts combined or separate AVC and HEVC parameter sets. FfmpegVideoRenderer limits initial allocations and worker count, disallows secure video and HDR on its SDR surface, and closes tracing on failure. FfmpegLibrary uses a separate module name and a compatible nullable annotation. FfmpegDecoderException retains its original implementation. FfmpegAudioRenderer checks for DRM, caps allocation hints and balances tracing. FfmpegAudioDecoder preserves FLAC STREAMINFO and releases its decoder thread on failed initialization.

## Redistribution

Supply recipients with corresponding source for the delivered app and linked GPL components, build scripts, licenses and applicable notices. Use the [upstream native build sources](https://github.com/anilbeesetti/nextlib/tree/v1.11.1-0.17.0/media3ext/src/main/cpp), [dependency build scripts](https://github.com/anilbeesetti/nextlib/tree/v1.11.1-0.17.0/ffmpeg) and their exact pinned FFmpeg and dav1d revisions when preparing the corresponding source. Preserve the FFmpeg and dav1d notices and the applicable LGPL and BSD licensing terms. An APK alone does not fulfill these obligations.
