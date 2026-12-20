#!/usr/bin/env bash
#
# Builds the snowflake pluggable-transport client for Android and puts it into
# app/src/main/jniLibs/<abi>/libsnowflake-client.so so tor can exec() it.
#
# Requirements: Go 1.21+ (no NDK needed — the client is pure Go, CGO is off).
#
# Usage:
#   bash scripts/build-snowflake.sh
#
set -euo pipefail

SNOWFLAKE_REPO="${SNOWFLAKE_REPO:-https://gitlab.torproject.org/tpo/anti-censorship/pluggable-transports/snowflake.git}"
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
OUT_DIR="$SCRIPT_DIR/../app/src/main/jniLibs"

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

echo "[*] Cloning snowflake..."
git clone --depth 1 "$SNOWFLAKE_REPO" "$WORK/snowflake"

echo "[*] Building snowflake-client for Android ABIs..."
cd "$WORK/snowflake/client"

build() {
    local abi="$1" goarch="$2" extra_env="$3"
    mkdir -p "$OUT_DIR/$abi"
    echo "    -> $abi (GOARCH=$goarch $extra_env)"
    # shellcheck disable=SC2086
    env CGO_ENABLED=0 GOOS=android GOARCH="$goarch" $extra_env \
        go build -trimpath -ldflags "-s -w" -o "$OUT_DIR/$abi/libsnowflake-client.so" .
}

build arm64-v8a   arm64 ""
build armeabi-v7a arm   "GOARM=7"
build x86_64      amd64 ""

echo "[*] Done. Binaries:"
ls -la "$OUT_DIR"/*/libsnowflake-client.so
