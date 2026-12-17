#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
OUT_AAR="${ROOT_DIR}/gui/android/app/libs/androidcore.aar"

if ! command -v gomobile >/dev/null 2>&1; then
    echo "gomobile not found. Install with: go install golang.org/x/mobile/cmd/gomobile@latest" >&2
    exit 1
fi

if ! command -v gobind >/dev/null 2>&1; then
    echo "gobind not found. Install with: go install golang.org/x/mobile/cmd/gobind@latest" >&2
    exit 1
fi

if [ -z "${ANDROID_NDK_HOME:-}" ] && [ -z "${ANDROID_NDK_ROOT:-}" ]; then
    echo "ANDROID_NDK_HOME or ANDROID_NDK_ROOT must be set" >&2
    exit 1
fi

mkdir -p "$(dirname "${OUT_AAR}")"

cd "${ROOT_DIR}"
if ! go list -m golang.org/x/mobile >/dev/null 2>&1; then
    echo "Adding golang.org/x/mobile/bind for gomobile bind..."
    go get golang.org/x/mobile/bind@latest
fi

echo "Building ${OUT_AAR}..."
gomobile bind \
    -target=android/arm64,android/arm \
    -androidapi 29 \
    -tags no_gstreamer \
    -o "${OUT_AAR}" \
    ./mobile/androidcore

echo "Built ${OUT_AAR}"
