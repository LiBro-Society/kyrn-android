#!/usr/bin/env bash

set -euo pipefail

RELEASE_DIR="${1:?usage: prepare-github-release.sh RELEASE_DIR}"

if [ ! -d "$RELEASE_DIR" ]; then
  echo "error: release directory not found" >&2
  exit 1
fi
RELEASE_DIR="$(cd "$RELEASE_DIR" && pwd)"

if command -v sha256sum >/dev/null 2>&1; then
  SHA256=(sha256sum)
elif command -v shasum >/dev/null 2>&1; then
  SHA256=(shasum -a 256)
else
  echo "error: sha256sum or shasum is required" >&2
  exit 1
fi

required=(
  BUILDINFO.json
  SBOM.cdx.json
  SHA256SUMS
  SHA256SUMS.unsigned
  kyrn-android-arm64-unsigned.apk
  kyrn-android-arm64.apk
  kyrn-android-armv7-unsigned.apk
  kyrn-android-play-upload.aab
  kyrn-android-release-unsigned.aab
  kyrn-android-universal-unsigned.apk
  kyrn-android-universal.apk
  kyrn-android-x86_64-unsigned.apk
  kyrn-android-x86_64.apk
)
for artifact in "${required[@]}"; do
  if [ ! -f "$RELEASE_DIR/$artifact" ]; then
    echo "error: required release artifact missing: $artifact" >&2
    exit 1
  fi
done

for artifact_path in "$RELEASE_DIR"/*; do
  if [ ! -f "$artifact_path" ]; then
    echo "error: unexpected non-file in release directory: $(basename "$artifact_path")" >&2
    exit 1
  fi
  artifact="$(basename "$artifact_path")"
  case "$artifact" in
    BUILDINFO.json|SBOM.cdx.json|SHA256SUMS|SHA256SUMS.unsigned|\
    kyrn-android-arm64-unsigned.apk|kyrn-android-arm64.apk|\
    kyrn-android-armv7-unsigned.apk|\
    kyrn-android-play-upload.aab|kyrn-android-release-unsigned.aab|\
    kyrn-android-universal-unsigned.apk|kyrn-android-universal.apk|\
    kyrn-android-x86_64-unsigned.apk|kyrn-android-x86_64.apk)
      ;;
    *)
      echo "error: unexpected release artifact: $artifact" >&2
      exit 1
      ;;
  esac
done

for destination in KYRN_BUILDINFO.json KYRN_SBOM.cdx.json KYRN_SHA256SUMS KYRN_SHA256SUMS.unsigned; do
  if [ -e "$RELEASE_DIR/$destination" ]; then
    echo "error: public release manifest already exists: $destination" >&2
    exit 1
  fi
done

(
  cd "$RELEASE_DIR"
  "${SHA256[@]}" -c SHA256SUMS
)

mv "$RELEASE_DIR/BUILDINFO.json" "$RELEASE_DIR/KYRN_BUILDINFO.json"
mv "$RELEASE_DIR/SBOM.cdx.json" "$RELEASE_DIR/KYRN_SBOM.cdx.json"
mv "$RELEASE_DIR/SHA256SUMS.unsigned" "$RELEASE_DIR/KYRN_SHA256SUMS.unsigned"
sed \
  -e 's/^\([0-9a-f]\{64\}\) \*/\1  /' \
  -e 's/  BUILDINFO.json$/  KYRN_BUILDINFO.json/' \
  -e 's/  SBOM.cdx.json$/  KYRN_SBOM.cdx.json/' \
  -e 's/  SHA256SUMS.unsigned$/  KYRN_SHA256SUMS.unsigned/' \
  "$RELEASE_DIR/SHA256SUMS" > "$RELEASE_DIR/KYRN_SHA256SUMS"
rm "$RELEASE_DIR/SHA256SUMS"

(
  cd "$RELEASE_DIR"
  "${SHA256[@]}" -c KYRN_SHA256SUMS
)

echo "Release assets are checksummed and ready for manual GitHub publication."
