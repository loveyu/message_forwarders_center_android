#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
SDK_DIR="${ANDROID_HOME:-/home/loveyu/android-sdk}"
BUILD_TOOLS="$SDK_DIR/build-tools/35.0.0"
PLATFORM_JAR="$SDK_DIR/platforms/android-35/android.jar"
OUT_DIR="$SCRIPT_DIR/build"
KEYSTORE="$OUT_DIR/debug.keystore"

mkdir -p "$OUT_DIR"

if [ ! -f "$KEYSTORE" ]; then
  keytool -genkeypair \
    -keystore "$KEYSTORE" \
    -storepass android \
    -keypass android \
    -alias androiddebugkey \
    -keyalg RSA \
    -keysize 2048 \
    -validity 10000 \
    -dname "CN=Android Debug,O=Android,C=US" >/dev/null 2>&1
fi

build_apk() {
  local name="$1"
  local pkg_dir="$SCRIPT_DIR/$name"
  local work="$OUT_DIR/$name"
  rm -rf "$work"
  mkdir -p "$work/classes" "$work/dex"

  echo "=== 构建 $name ==="
  "$BUILD_TOOLS/aapt2" link \
    -o "$work/unsigned.apk" \
    -I "$PLATFORM_JAR" \
    --manifest "$pkg_dir/AndroidManifest.xml" \
    --auto-add-overlay

  javac --release 17 -encoding UTF-8 \
    -cp "$PLATFORM_JAR" \
    -d "$work/classes" \
    $(find "$pkg_dir/src" -name '*.java')

  "$BUILD_TOOLS/d8" \
    --lib "$PLATFORM_JAR" \
    --output "$work/dex" \
    $(find "$work/classes" -name '*.class')

  (cd "$work/dex" && zip -q "$work/unsigned.apk" classes.dex)

  "$BUILD_TOOLS/zipalign" -f -p 4 "$work/unsigned.apk" "$work/aligned.apk"
  "$BUILD_TOOLS/apksigner" sign \
    --ks "$KEYSTORE" \
    --ks-pass pass:android \
    --key-pass pass:android \
    --out "$OUT_DIR/bench-$name.apk" \
    "$work/aligned.apk"

  ls -lh "$OUT_DIR/bench-$name.apk"
}

build_apk server
build_apk client

if [ "${1:-}" = "--install" ]; then
  echo "=== 安装到设备 ==="
  adb install -r "$OUT_DIR/bench-server.apk"
  adb install -r "$OUT_DIR/bench-client.apk"
fi
