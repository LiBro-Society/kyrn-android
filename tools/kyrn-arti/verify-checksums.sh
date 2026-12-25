#!/usr/bin/env bash
# Fail-closed checksum and hygiene check for app/src/main/jniLibs/*/libkyrn_arti.so.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"
CHECKSUM_FILE="$SCRIPT_DIR/SHA256SUMS"

if [ ! -f "$CHECKSUM_FILE" ]; then
  echo "error: missing native checksum manifest: $CHECKSUM_FILE" >&2
  exit 1
fi

cd "$PROJECT_ROOT"

if command -v sha256sum >/dev/null 2>&1; then
  sha256sum -c "$CHECKSUM_FILE"
else
  shasum -a 256 -c "$CHECKSUM_FILE"
fi

required_abis=("arm64-v8a" "armeabi-v7a" "x86_64")
for abi in "${required_abis[@]}"; do
  library="app/src/main/jniLibs/${abi}/libkyrn_arti.so"
  if [ ! -f "$library" ]; then
    echo "error: missing native library: $library" >&2
    exit 1
  fi
  if ! grep -Fq "  ${library}" "$CHECKSUM_FILE"; then
    echo "error: $library is not pinned in $CHECKSUM_FILE" >&2
    exit 1
  fi
  if strings "$library" | grep -Eq '/Users/|/home/|[A-Za-z]:\\Users\\|bitchat'; then
    echo "error: forbidden host path or string detected in $library" >&2
    exit 1
  fi
done

echo "Native Kyrn Arti libraries match pinned checksums and pass hygiene checks."
