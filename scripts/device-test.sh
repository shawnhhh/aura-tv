#!/usr/bin/env bash
# HERRIN macOS + ADB black-box real-device test entrypoint (R8 Release & Debug safe).
# Never clears user data (`pm clear`) or force-uninstalls packages.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"

if [[ -z "${ADB:-}" ]]; then
  for candidate in "$(command -v adb 2>/dev/null || true)" \
                   "/opt/homebrew/bin/adb" \
                   "/usr/local/bin/adb" \
                   "$HOME/Library/Android/sdk/platform-tools/adb"; do
    if [[ -n "$candidate" && -x "$candidate" ]]; then
      export ADB="$candidate"
      break
    fi
  done
fi

export PYTHONDONTWRITEBYTECODE=1
cd "$REPO_ROOT"
exec python3 -m scripts.device_test.cli "$@"
