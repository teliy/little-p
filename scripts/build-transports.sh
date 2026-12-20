#!/usr/bin/env bash
#
# Builds the pluggable-transport clients for Android and puts them into
# app/src/main/jniLibs/<abi>/ so tor can exec() them:
#
#   libsnowflake-client.so — Snowflake transport
#       arm64-v8a: pure Go (CGO off) — always builds;
#       armeabi-v7a / x86_64: REQUIRE cgo → best-effort, only when an Android
#       NDK is found (ANDROID_NDK_LATEST_HOME / ANDROID_NDK_HOME /
#       $ANDROID_HOME/ndk/*). GitHub Actions runners ship an NDK, so CI
#       produces all three ABIs.
#
#   libobfs4proxy.so — obfs4 + meek_lite transports (one binary serves both)
#       arm64-v8a: pure Go (CGO off) — always builds;
#       Go 1.20+ requires external (cgo) linking for android/{arm,amd64,386},
#       so armeabi-v7a / x86_64 / x86 also need the NDK (same as snowflake).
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

# Locate an Android NDK toolchain (needed only for snowflake armeabi-v7a and
# x86_64, both require cgo). Optional: without it only arm64-v8a snowflake is
# produced; obfs4proxy is pure Go and unaffected.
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

if [[ -n "$NDK_BIN" ]]; then
    echo "[*] NDK toolchain found: $NDK_BIN"
else
    echo "[*] NDK not found: snowflake only for arm64-v8a (obfs4proxy: all ABIs anyway)"
fi

# --------------------------------------------------------------- snowflake
echo "[*] Resolving snowflake ${SNOWFLAKE_VERSION} via Go module proxy..."
mkdir -p "$WORK/mod-sf"
cd "$WORK/mod-sf"
go mod init littlep-snowflake >/dev/null
GOFLAGS=-mod=mod go get "${SNOWFLAKE_MODULE}/client@${SNOWFLAKE_VERSION}"

sf_abi() { # $1 = dir name, $2 = GOARCH, $3 = extra env, $4 = cgo on/off
    local dir="$1" arch="$2" extra="$3" cgo="$4"
    mkdir -p "$OUT_DIR/$dir"
    if [[ "$cgo" == "1" && -z "$NDK_BIN" ]]; then
        echo "    -> SKIPPED $dir (needs NDK)"
        return 0
    fi
    echo "    -> $dir"
    local cc=""
    case "$dir" in
        armeabi-v7a) cc="$NDK_BIN/armv7a-linux-androideabi24-clang" ;;
        x86_64)      cc="$NDK_BIN/x86_64-linux-android24-clang" ;;
    esac
    env CGO_ENABLED=$cgo GOOS=android GOARCH=$arch $extra ${cc:+CC="$cc"} \
        go build -trimpath -ldflags "$SF_LDFLAGS" \
        -o "$OUT_DIR/$dir/libsnowflake-client.so" \
        "${SNOWFLAKE_MODULE}/client" || {
            echo "    -> WARNING: snowflake $dir build failed (arm64-v8a is still fine)"
            rm -f "$OUT_DIR/$dir/libsnowflake-client.so"
        }
}
echo "[*] Building snowflake-client..."
sf_abi arm64-v8a  arm64 "" 0
sf_abi armeabi-v7a arm GOARM=7 1
sf_abi x86_64     amd64 "" 1

# --------------------------------------------------------------- obfs4proxy
echo "[*] Resolving obfs4proxy @${OBFSC4_VERSION} via Go module proxy..."
mkdir -p "$WORK/mod-obfs4"
cd "$WORK/mod-obfs4"
go mod init littlep-obfs4 >/dev/null
GOFLAGS=-mod=mod go get "${OBFSC4_MODULE}/obfs4proxy@${OBFSC4_VERSION}"

echo "[*] Building obfs4proxy (obfs4 + meek_lite)..."
obfs_abi() { # $1 = dir name, $2 = GOARCH, $3 = extra env, $4 = cgo on/off
    local dir="$1" arch="$2" extra="$3" cgo="$4"
    mkdir -p "$OUT_DIR/$dir"
    if [[ "$cgo" == "1" && -z "$NDK_BIN" ]]; then
        echo "    -> SKIPPED $dir (needs NDK)"
        return 0
    fi
    echo "    -> $dir"
    local cc=""
    case "$dir" in
        armeabi-v7a) cc="$NDK_BIN/armv7a-linux-androideabi24-clang" ;;
        x86_64)      cc="$NDK_BIN/x86_64-linux-android24-clang" ;;
        x86)         cc="$NDK_BIN/i686-linux-android24-clang" ;;
    esac
    env CGO_ENABLED=$cgo GOOS=android GOARCH=$arch $extra ${cc:+CC="$cc"} \
        go build -trimpath -ldflags "-s -w" \
        -o "$OUT_DIR/$dir/libobfs4proxy.so" \
        "${OBFSC4_MODULE}/obfs4proxy" || {
            echo "    -> WARNING: obfs4proxy $dir build failed (arm64-v8a is still fine)"
            rm -f "$OUT_DIR/$dir/libobfs4proxy.so"
        }
}
obfs_abi arm64-v8a  arm64 "" 0
obfs_abi armeabi-v7a arm "GOARM=7" 1
obfs_abi x86_64     amd64 "" 1
obfs_abi x86        386   "" 1

echo "[*] Done. Binaries:"
ls -la "$OUT_DIR"/*/libsnowflake-client.so "$OUT_DIR"/*/libobfs4proxy.so 2>/dev/null || true
