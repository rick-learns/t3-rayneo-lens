#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "$0")" && pwd)"
AAR_VER="2.0.4"
AAR_SHA="0a8a733aeec4da28f0a22375606ee1c7d8b9c7125babd707a9a0d4e3a3975087"
AAR_DIR="$ROOT/app/libs"
AAR_PATH="$AAR_DIR/sherpa-onnx-static-link-onnxruntime-${AAR_VER}.aar"
PART_PATH="${AAR_PATH}.part"

verify_sha256() {
  local target="$1"
  if command -v sha256sum >/dev/null 2>&1; then
    echo "${AAR_SHA}  ${target}" | sha256sum -c -
  elif command -v shasum >/dev/null 2>&1; then
    echo "${AAR_SHA}  ${target}" | shasum -a 256 -c -
  else
    echo "Neither sha256sum nor shasum found." >&2
    return 1
  fi
}

mkdir -p "$AAR_DIR"
if [ -f "$AAR_PATH" ]; then
  verify_sha256 "$AAR_PATH"
  echo "sherpa-onnx AAR already present and verified."
  exit 0
fi

trap 'rm -f "$PART_PATH"' EXIT
curl -fsSL "https://github.com/k2-fsa/sherpa-onnx/releases/download/v${AAR_VER}/sherpa-onnx-static-link-onnxruntime-${AAR_VER}.aar" -o "$PART_PATH"
verify_sha256 "$PART_PATH"
mv "$PART_PATH" "$AAR_PATH"
trap - EXIT
echo "sherpa-onnx AAR verified."
