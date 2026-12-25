#!/usr/bin/env python3
"""Check the delivered JNI runtime for every packaged TV ABI."""
import hashlib
import sys
from pathlib import Path
from zipfile import ZipFile

ABIS = ("arm64-v8a", "armeabi-v7a", "x86", "x86_64")
LIBRARIES = ("media3ext", "avcodec", "avutil", "swscale", "swresample")


def inspect(apk):
    digests = {}
    with ZipFile(apk) as package:
        names = package.namelist()
        if any(path.startswith("assets/decoders/") for path in names):
            raise ValueError("Test movies leaked into the delivery")
        for abi in ABIS:
            for library in LIBRARIES:
                path = f"lib/{abi}/lib{library}.so"
                if names.count(path) != 1:
                    raise ValueError(f"Missing or duplicate {path} in {apk.name}")
                binary = package.read(path)
                if not binary.startswith(b"\x7fELF"):
                    raise ValueError(f"Invalid native library {path}")
                if library == "media3ext":
                    for symbol in ("ffmpegInitialize", "ffmpegReceiveFrame", "ffmpegRenderFrame"):
                        if ("FfmpegVideoDecoder_" + symbol).encode() not in binary:
                            raise ValueError(f"Missing video JNI method {symbol} for {abi}")
                    for symbol in ("ffmpegInitialize", "ffmpegDecode", "ffmpegReset", "ffmpegRelease"):
                        if ("FfmpegAudioDecoder_" + symbol).encode() not in binary:
                            raise ValueError(f"Missing audio JNI method {symbol} for {abi}")
                digests[path] = hashlib.sha256(binary).hexdigest()
    return digests


if __name__ == "__main__":
    first, second = [inspect(Path(name)) for name in sys.argv[1:]]
    if first != second:
        raise SystemExit("R8 and Debug native decoders differ")
    print(f"Verified {len(first)} identical decoder libraries on {len(ABIS)} ABIs")
