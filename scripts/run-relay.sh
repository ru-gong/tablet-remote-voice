#!/bin/sh
# Local TLS relay. Does not deploy anywhere and does not write audio to disk.
# Token comes from the environment, never from this script.
set -eu
cd "$(dirname "$0")/.."
if [ -z "${RELAY_TOKEN:-}" ]; then
  echo "请先 export RELAY_TOKEN=你自己的令牌" >&2
  exit 2
fi
export RELAY_HOST="${RELAY_HOST:-127.0.0.1}"
export RELAY_PORT="${RELAY_PORT:-47631}"
exec ./gradlew :relay:run --args="--self-signed" --quiet
