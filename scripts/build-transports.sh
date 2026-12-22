#!/usr/bin/env bash
#
# Builds the pluggable-transport clients for Android and puts them into
# app/src/main/jniLibs/<abi>/ so tor can exec() them:
#
#   libsnowflake-client.so — Snowflake transport
#       ALL ABIs (arm64-v8a, armeabi-v7a, x86_64) are built with cgo using the
#       Android NDK toolchain (ANDROID_NDK_LATEST_HOME / ANDROID_NDK_HOME /
#       $ANDROID_HOME/ndk/*). cgo is REQUIRED on Android: a pure-Go binary
#       reads /etc/resolv.conf (absent on Android) and falls back to
#       127.0.0.1:53, where nothing listens — every hostname lookup fails with
#       "connection refused", so snowflake-client can never resolve the
#       broker/front domains. With cgo it goes through bionic getaddrinfo
#       (netd), exactly like any other Android app.
#
#   libobfs4proxy.so — obfs4 + meek_lite transports (one binary serves both)
#       Built with cgo on every ABI as well: Go 1.20+ requires external (cgo)
#       linking for android/{arm,amd64,386} anyway, and meek_lite also needs
#       working DNS for its CDN domains.
#
# Requirements: any recent Go (the exact toolchain is resolved automatically:
# both projects declare required versions in their go.mod, GOTOOLCHAIN=auto
# downloads them when needed).
#
# Why -checklinkname=0 (snowflake only)?
#   snowflake -> pion/webrtc -> pion/transport -> github.com/wlynxg/anet,
#   which references net.zoneCache via //go:linkname. Modern Go (1.23+)
#   rejects that reference at link time by default ("invalid reference to
#   net.zoneCache"). The ipv6ZoneCache struct layout in the stdlib is
#   identical to the one anet declares, so allowing the reference is safe.
#   This is the standard documented workaround for pion-based clients on
#   Android (https://github.com/wlynxg/anet/issues/11). obfs4 does not use
#   pion, so it links with plain "-s -w".
#
# Environment overrides:
#   SNOWFLAKE_VERSION  snowflake tag to build (default: v2.15.5)
#   OBFSC4_VERSION     obfs4 version query (default: @latest)
#   OUT_DIR            where to place <abi>/*.so
#
set -euo pipefail

SNOWFLAKE_VERSION="${SNOWFLAKE_VERSION:-v2.15.5}"
SNOWFLAKE_MODULE="gitlab.torproject.org/tpo/anti-censorship/pluggable-transports/snowflake/v2"
# NOTE: the repo's go.mod declares its module path with a ".git" suffix —
# that is not a typo, the module really is named gitlab.com/yawning/obfs4.git
OBFSC4_MODULE="gitlab.com/yawning/obfs4.git"
OBFSC4_VERSION="${OBFSC4_VERSION:-latest}"
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
OUT_DIR="${OUT_DIR:-$SCRIPT_DIR/../app/src/main/jniLibs}"
SF_LDFLAGS="-s -w -checklinkname=0"

export GOTOOLCHAIN=auto

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

# Locate an Android NDK toolchain. Every ABI of both transports needs cgo, so
# the NDK is mandatory. The prebuilt directory is host-specific
# (linux-x86_64 on CI, windows-x86_64 locally), and on Windows the clang
# wrappers carry a .cmd suffix — detect both.
NDK_BIN=""
NDK_CC_SUFFIX=""
for cand in \
    "${ANDROID_NDK_LATEST_HOME:-}" \
    "${ANDROID_NDK_HOME:-}" \
    "${ANDROID_NDK_ROOT:-}" \
    "$(ls -1d "${ANDROID_HOME:-/nonexistent}"/ndk/* 2>/dev/null | sort -V | tail -1)" ; do
    [[ -n "$cand" ]] || continue
    for pre in "$cand"/toolchains/llvm/prebuilt/*; do
        [[ -d "$pre/bin" ]] || continue
        for sfx in "" ".cmd"; do
            if [[ -x "$pre/bin/armv7a-linux-androideabi24-clang$sfx" ]]; then
                NDK_BIN="$pre/bin"
                NDK_CC_SUFFIX="$sfx"
                break 2
            fi
        done
    done
done

if [[ -n "$NDK_BIN" ]]; then
    echo "[*] NDK toolchain found: $NDK_BIN (clang suffix: '${NDK_CC_SUFFIX}')"
else
    echo "[!] NDK not found: install the Android NDK or set ANDROID_NDK_HOME — the transports cannot be built without it" >&2
    exit 1
fi

# --------------------------------------------------------------- snowflake
echo "[*] Resolving snowflake ${SNOWFLAKE_VERSION} via Go module proxy..."
mkdir -p "$WORK/mod-sf"
cd "$WORK/mod-sf"
go mod init littlep-snowflake >/dev/null
GOFLAGS=-mod=mod go get "${SNOWFLAKE_MODULE}/client@${SNOWFLAKE_VERSION}"

sf_abi() { # $1 = dir name, $2 = GOARCH, $3 = extra env
    local dir="$1" arch="$2" extra="$3"
    mkdir -p "$OUT_DIR/$dir"
    echo "    -> $dir"
    local cc=""
    case "$dir" in
        arm64-v8a)   cc="$NDK_BIN/aarch64-linux-android24-clang$NDK_CC_SUFFIX" ;;
        armeabi-v7a) cc="$NDK_BIN/armv7a-linux-androideabi24-clang$NDK_CC_SUFFIX" ;;
        x86_64)      cc="$NDK_BIN/x86_64-linux-android24-clang$NDK_CC_SUFFIX" ;;
    esac
    env CGO_ENABLED=1 GOOS=android GOARCH=$arch $extra CC="$cc" \
        go build -trimpath -ldflags "$SF_LDFLAGS" \
        -o "$OUT_DIR/$dir/libsnowflake-client.so" \
        "${SNOWFLAKE_MODULE}/client" || {
            echo "    -> ERROR: snowflake $dir build failed" >&2
            rm -f "$OUT_DIR/$dir/libsnowflake-client.so"
            return 1
        }
}
echo "[*] Building snowflake-client..."
sf_abi arm64-v8a   arm64 ""
sf_abi armeabi-v7a arm   "GOARM=7"
sf_abi x86_64      amd64 ""

# --------------------------------------------------------------- obfs4proxy
echo "[*] Resolving obfs4proxy @${OBFSC4_VERSION} via Go module proxy..."
mkdir -p "$WORK/mod-obfs4"
cd "$WORK/mod-obfs4"
go mod init littlep-obfs4 >/dev/null
GOFLAGS=-mod=mod go get "${OBFSC4_MODULE}/obfs4proxy@${OBFSC4_VERSION}"

echo "[*] Building obfs4proxy (obfs4 + meek_lite)..."
obfs_abi() { # $1 = dir name, $2 = GOARCH, $3 = extra env
    local dir="$1" arch="$2" extra="$3"
    mkdir -p "$OUT_DIR/$dir"
    echo "    -> $dir"
    local cc=""
    case "$dir" in
        arm64-v8a)   cc="$NDK_BIN/aarch64-linux-android24-clang$NDK_CC_SUFFIX" ;;
        armeabi-v7a) cc="$NDK_BIN/armv7a-linux-androideabi24-clang$NDK_CC_SUFFIX" ;;
        x86_64)      cc="$NDK_BIN/x86_64-linux-android24-clang$NDK_CC_SUFFIX" ;;
        x86)         cc="$NDK_BIN/i686-linux-android24-clang$NDK_CC_SUFFIX" ;;
    esac
    env CGO_ENABLED=1 GOOS=android GOARCH=$arch $extra CC="$cc" \
        go build -trimpath -ldflags "-s -w" \
        -o "$OUT_DIR/$dir/libobfs4proxy.so" \
        "${OBFSC4_MODULE}/obfs4proxy" || {
            echo "    -> ERROR: obfs4proxy $dir build failed" >&2
            rm -f "$OUT_DIR/$dir/libobfs4proxy.so"
            return 1
        }
}
obfs_abi arm64-v8a   arm64 ""
obfs_abi armeabi-v7a arm   "GOARM=7"
obfs_abi x86_64      amd64 ""
obfs_abi x86         386   ""

echo "[*] Done. Binaries:"
ls -la "$OUT_DIR"/*/libsnowflake-client.so "$OUT_DIR"/*/libobfs4proxy.so 2>/dev/null || true
