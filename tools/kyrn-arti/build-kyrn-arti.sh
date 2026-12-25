#!/usr/bin/env bash
# Clean-room reproducible build for libkyrn_arti.so (Arti 2.9.0 / arti-client 0.49.0, 16 KB ELF aligned).
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"
JNILIBS_DIR="$PROJECT_ROOT/app/src/main/jniLibs"
MIN_SDK_VERSION=29
SOURCE_DATE_EPOCH="${SOURCE_DATE_EPOCH:-1785193050}"

export CARGO_INCREMENTAL=0
export SOURCE_DATE_EPOCH
export RUSTFLAGS="--remap-path-prefix=$PROJECT_ROOT=/usr/src/kyrn --remap-path-prefix=${CARGO_HOME:-$HOME/.cargo}=/usr/local/cargo --remap-path-prefix=${RUSTUP_HOME:-$HOME/.rustup}=/usr/local/rustup -C link-arg=-Wl,-z,max-page-size=16384"

if [ -z "${ANDROID_NDK_HOME:-}" ]; then
  echo "error: ANDROID_NDK_HOME (NDK r28+ recommended) must be set" >&2
  exit 1
fi

cd "$SCRIPT_DIR"
python3 "$SCRIPT_DIR/check-licenses.py"

TARGETS=("aarch64-linux-android" "armv7-linux-androideabi" "x86_64-linux-android")
declare -A ABI_MAP=(
  ["aarch64-linux-android"]="arm64-v8a"
  ["armv7-linux-androideabi"]="armeabi-v7a"
  ["x86_64-linux-android"]="x86_64"
)

: > "$SCRIPT_DIR/SHA256SUMS"
for TARGET in "${TARGETS[@]}"; do
  ABI="${ABI_MAP[$TARGET]}"
  OUT_DIR="$JNILIBS_DIR/$ABI"
  mkdir -p "$OUT_DIR"

  cargo ndk \
    -t "$TARGET" \
    --platform "$MIN_SDK_VERSION" \
    -o "$JNILIBS_DIR" \
    build --release --locked

  LIB_PATH="$OUT_DIR/libkyrn_arti.so"
  if [ ! -f "$LIB_PATH" ]; then
    echo "error: missing $LIB_PATH" >&2
    exit 1
  fi

  # Verify 16 KB ELF LOAD alignment (64-bit ABIs) and exported JNI symbols
  READELF="$(find "$ANDROID_NDK_HOME/toolchains/llvm/prebuilt" -name llvm-readelf \( -type f -o -type l \) | head -1)"
  if [ -z "$READELF" ]; then
    READELF="$(command -v llvm-readelf || command -v readelf || true)"
  fi
  NM="$(find "$ANDROID_NDK_HOME/toolchains/llvm/prebuilt" -name llvm-nm \( -type f -o -type l \) | head -1)"
  if [ -z "$NM" ]; then
    NM="$(command -v llvm-nm || command -v nm || true)"
  fi
  if [ -z "$READELF" ] || [ -z "$NM" ]; then
    echo "error: could not locate readelf ($READELF) or nm ($NM)" >&2
    exit 1
  fi

  if [ "$ABI" = "arm64-v8a" ] || [ "$ABI" = "x86_64" ]; then
    "$READELF" -W -l "$LIB_PATH" | awk '/LOAD/ { if ($NF != "0x4000" && $NF != "0x10000") exit 1 }'
  fi
  for SYM in \
    Java_app_kyrn_net_KyrnArtiBridge_nativeVersion \
    Java_app_kyrn_net_KyrnArtiBridge_nativeStart \
    Java_app_kyrn_net_KyrnArtiBridge_nativeStop \
    Java_app_kyrn_net_KyrnArtiBridge_nativeIsReady; do
    "$NM" -D --defined-only "$LIB_PATH" | grep -q "$SYM"
  done

  if strings "$LIB_PATH" | grep -Eq '/Users/|/home/|[A-Za-z]:\\Users\\|bitchat'; then
    echo "error: forbidden path or string detected in $LIB_PATH" >&2
    strings "$LIB_PATH" | grep -E '/Users/|/home/|[A-Za-z]:\\Users\\|bitchat' | head -5 >&2 || true
    exit 1
  fi

  sha256sum "$LIB_PATH" | sed "s#  $PROJECT_ROOT/#  #" >> "$SCRIPT_DIR/SHA256SUMS"
done

echo "Built and verified libkyrn_arti.so for arm64-v8a, armeabi-v7a, x86_64."
