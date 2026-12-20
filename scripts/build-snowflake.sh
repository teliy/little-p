#!/usr/bin/env bash
#
# Builds the snowflake pluggable-transport client for Android and puts it into
# app/src/main/jniLibs/<abi>/libsnowflake-client.so so tor can exec() it.
#
# Requirements:
#   - any recent Go (the exact toolchain is resolved automatically: snowflake
#     declares the required version in its go.mod, GOTOOLCHAIN=auto downloads
#     it when needed);
#   - arm64-v8a builds with pure Go (CGO off) — mandatory;
#   - armeabi-v7a and x86_64 REQUIRE cgo, so they are best-effort: they build
#     only when an Android NDK is found (ANDROID_NDK_LATEST_HOME /
#     ANDROID_NDK_HOME / $ANDROID_HOME/ndk/*). GitHub Actions runners ship
#     an NDK, so CI produces all three ABIs.
#
# Why -checklinkname=0?
#   snowflake -> pion/webrtc -> pion/transport -> github.com/wlynxg/anet,
#   which references net.zoneCache via //go:linkname. Modern Go (1.23+)
#   rejects that reference at link time by default ("invalid reference to
#   net.zoneCache"). The ipv6ZoneCache struct layout in the stdlib is
#   identical to the one anet declares, so allowing the reference is safe.
#   This is the standard documented workaround for pion-based clients on
#   Android (https://github.com/wlynxg/anet/issues/11).
#
# Environment overrides:
#   SNOWFLAKE_VERSION  snowflake tag to build (default: v2.15.5)
#   OUT_DIR            where to place <abi>/libsnowflake-client.so
#
set -euo pipefail

SNOWFLAKE_VERSION="${SNOWFLAKE_VERSION:-v2.15.5}"
SNOWFLAKE_MODULE="gitlab.torproject.org/tpo/anti-censorship/pluggable-transports/snowflake/v2"
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
OUT_DIR="${OUT_DIR:-$SCRIPT_DIR/../app/src/main/jniLibs}"
LDFLAGS="-s -w -checklinkname=0"

export GOTOOLCHAIN=auto

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

echo "[*] Resolving snowflake ${SNOWFLAKE_VERSION} via Go module proxy..."
mkdir -p "$WORK/mod"
cd "$WORK/mod"
go mod init littlep-snowflake >/dev/null
GOFLAGS=-mod=mod go get "${SNOWFLAKE_MODULE}/client@${SNOWFLAKE_VERSION}"

# Locate an Android NDK toolchain (needed for armeabi-v7a and x86_64, both
# require cgo). Optional: without it only arm64-v8a is produced.
NDK_BIN=""
for cand in \
    "${ANDROID_NDK_LATEST_HOME:-}" \
    "${ANDROID_NDK_HOME:-}" \
    "${ANDROID_NDK_ROOT:-}" \
    "$(ls -1d "${ANDROID_HOME:-/nonexistent}"/ndk/* 2>/dev/null | sort -V | tail -1)" ; do
    if [[ -n "$cand" && -x "$cand/toolchains/llvm/prebuilt/linux-x86_64/bin/armv7a-linux-androideabi24-clang" ]]; then
        NDK_BIN="$cand/toolchains/llvm/prebuilt/linux-x86_64/bin"
        break
    fi
done

echo "[*] Building snowflake-client for Android ABIs..."
if [[ -n "$NDK_BIN" ]]; then
    echo "    (NDK toolchain found: $NDK_BIN)"
else
    echo "    (NDK not found: only arm64-v8a will be built)"
fi

build_arm64() {
    mkdir -p "$OUT_DIR/arm64-v8a"
    echo "    -> arm64-v8a (CGO off)"
    env CGO_ENABLED=0 GOOS=android GOARCH=arm64 \
        go build -trimpath -ldflags "$LDFLAGS" \
        -o "$OUT_DIR/arm64-v8a/libsnowflake-client.so" \
        "${SNOWFLAKE_MODULE}/client"
}

build_armv7() {
    mkdir -p "$OUT_DIR/armeabi-v7a"
    if [[ -z "$NDK_BIN" ]]; then
        echo "    -> SKIPPED armeabi-v7a (needs NDK; arm64 devices are not affected)"
        return 0
    fi
    echo "    -> armeabi-v7a (CGO via NDK clang)"
    env CGO_ENABLED=1 GOOS=android GOARCH=arm GOARM=7 \
        CC="$NDK_BIN/armv7a-linux-androideabi24-clang" \
        go build -trimpath -ldflags "$LDFLAGS" \
        -o "$OUT_DIR/armeabi-v7a/libsnowflake-client.so" \
        "${SNOWFLAKE_MODULE}/client" || {
            echo "    -> WARNING: armeabi-v7a build failed (arm64-v8a is still fine)"
            rm -f "$OUT_DIR/armeabi-v7a/libsnowflake-client.so"
            return 0
        }
}

build_x86_64() {
    mkdir -p "$OUT_DIR/x86_64"
    if [[ -z "$NDK_BIN" ]]; then
        echo "    -> SKIPPED x86_64 (needs NDK; used mainly by TV emulators)"
        return 0
    fi
    echo "    -> x86_64 (CGO via NDK clang)"
    env CGO_ENABLED=1 GOOS=android GOARCH=amd64 \
        CC="$NDK_BIN/x86_64-linux-android24-clang" \
        go build -trimpath -ldflags "$LDFLAGS" \
        -o "$OUT_DIR/x86_64/libsnowflake-client.so" \
        "${SNOWFLAKE_MODULE}/client" || {
            echo "    -> WARNING: x86_64 build failed (arm64-v8a is still fine)"
            rm -f "$OUT_DIR/x86_64/libsnowflake-client.so"
            return 0
        }
}

build_arm64
build_armv7
build_x86_64

echo "[*] Done. Binaries:"
ls -la "$OUT_DIR"/*/libsnowflake-client.so 2>/dev/null || true
