#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"
NDK_DIR="${FLOWGATE_ANDROID_NDK_DIR:-$REPO_ROOT/app/build/tools/android-ndk/r27c}"
NDK_BIN="$NDK_DIR/toolchains/llvm/prebuilt/linux-x86_64/bin"
OUT_DIR="${1:-$SCRIPT_DIR/dist}"
ABIS="${CLI_PLUGIN_ABIS:-arm64-v8a}"

if [[ ! -x "$NDK_BIN/aarch64-linux-android33-clang" ]]; then
  echo "未找到 Android NDK r27c: $NDK_BIN" >&2
  echo "请先运行 ./gradlew ensureAndroidNdk 或设置 FLOWGATE_ANDROID_NDK_DIR" >&2
  exit 1
fi

cd "$SCRIPT_DIR"
go mod tidy

for abi in $ABIS; do
  case "$abi" in
    arm64-v8a)
      GOARCH=arm64
      CC="$NDK_BIN/aarch64-linux-android33-clang"
      ;;
    x86_64)
      GOARCH=amd64
      CC="$NDK_BIN/x86_64-linux-android33-clang"
      ;;
    *)
      echo "不支持的 ABI: $abi" >&2
      exit 1
      ;;
  esac

  mkdir -p "$OUT_DIR/$abi"
  echo "=== Building libcli_plugin.so for $abi ==="
  CGO_ENABLED=1 \
  GOOS=android \
  GOARCH="$GOARCH" \
  CC="$CC" \
  CGO_LDFLAGS="-Wl,-z,max-page-size=16384" \
  go build -trimpath -ldflags="-s -w" -buildmode=c-shared -o "$OUT_DIR/$abi/libcli_plugin.so" .
  rm -f "$OUT_DIR/$abi/libcli_plugin.h"
  ls -lh "$OUT_DIR/$abi/libcli_plugin.so"
done
