#!/usr/bin/env bash
# Builds libbox.aar — the sing-box engine used by the per-app VPN tunnel —
# and places it into app/libs/libbox.aar (git-ignored, built before Gradle).
#
# Requirements (CI has them all preinstalled / via setup steps):
#   - Go >= 1.26 (sing-box v1.14.10 needs go 1.26)
#   - JDK 17 (JAVA_HOME), ANDROID_HOME with the android-28 platform,
#     ANDROID_NDK_HOME (any modern NDK)
set -euo pipefail

cd "$(dirname "$0")/.."

TAG="v1.14.10"

if [ -f app/libs/libbox.aar ]; then
  echo "[+] app/libs/libbox.aar already exists, skipping build"
  exit 0
fi

: "${ANDROID_HOME:=${ANDROID_SDK_ROOT:-}}"
export ANDROID_HOME
if [ -z "${ANDROID_NDK_HOME:-}" ] && [ -n "${ANDROID_NDK_LATEST_HOME:-}" ]; then
  export ANDROID_NDK_HOME="$ANDROID_NDK_LATEST_HOME"
fi
: "${ANDROID_HOME:?ANDROID_HOME must be set}"
: "${ANDROID_NDK_HOME:?ANDROID_NDK_HOME must be set}"

# The android-28 platform jar is required by gomobile (aar minSdk = -androidapi).
if [ ! -d "$ANDROID_HOME/platforms/android-28" ]; then
  echo "[+] installing platforms;android-28 via sdkmanager"
  yes | "$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" "platforms;android-28" >/dev/null || \
    echo "[!] sdkmanager failed — continuing, maybe the platform is already there"
fi

# gomobile (sagernet fork, pinned by sing-box v1.14.10 Makefile)
go install github.com/sagernet/gomobile/cmd/gomobile@v0.1.13
go install github.com/sagernet/gomobile/cmd/gobind@v0.1.13
export PATH="$PATH:$(go env GOPATH)/bin"
command -v gomobile >/dev/null || { echo "gomobile not found on PATH" >&2; exit 1; }

rm -rf .sing-box-build
git clone --depth 1 --branch "$TAG" --quiet https://github.com/SagerNet/sing-box .sing-box-build

mkdir -p app/libs
cd .sing-box-build

# Same invocation as `make lib_android` (cmd/internal/build_libbox) but with a
# reduced tag set: only gvisor (tun stack) is required; quic/wireguard/tailscale/
# openvpn/utls/clash_api are not used by little-p.
gomobile bind -v -o libbox.aar \
  -target "android/arm64,android/arm,android/amd64,android/386" \
  -androidapi 24 \
  -javapkg=io.nekohasekai \
  -libname=box \
  -trimpath -buildvcs=false \
  -ldflags "-X github.com/sagernet/sing-box/constant.Version=${TAG} -X runtime.godebugDefault=multipathtcp=0,tlssha1=1 -checklinkname=0 -s -w -buildid=" \
  -tags with_gvisor,http2legacy,badlinkname,tfogo_checklinkname0 \
  ./experimental/libbox

cd ..
cp .sing-box-build/libbox.aar app/libs/libbox.aar
rm -rf .sing-box-build
echo "[+] libbox.aar -> app/libs/libbox.aar ($(du -h app/libs/libbox.aar | cut -f1))"
