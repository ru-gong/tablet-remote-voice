#!/bin/sh
set -eu
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
if [ ! -f local.properties ] && [ -n "${ANDROID_HOME:-}" ]; then
  printf 'sdk.dir=%s\n' "$ANDROID_HOME" > local.properties
fi
./gradlew :protocol:test :relay:test
if [ -f local.properties ] || [ -n "${ANDROID_HOME:-}" ]; then
  ./gradlew :app:assembleDebug
fi
if command -v swift >/dev/null 2>&1; then
  (cd mac && swift test)
fi
