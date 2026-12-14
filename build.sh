#!/usr/bin/env bash
set -euo pipefail

PROJ="$(cd "$(dirname "$0")" && pwd)"
UNAME_S="$(uname -s)"

if [ "$UNAME_S" = "Darwin" ]; then
  SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Library/Android/sdk}}"
  HOST_TAG="darwin-x86_64"
  JOBS="$(sysctl -n hw.ncpu 2>/dev/null || echo 8)"
else
  SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}}"
  HOST_TAG="linux-x86_64"
  JOBS="$(nproc 2>/dev/null || echo 4)"
fi

NDK_VERSION="${NDK_VERSION:-28.2.13676358}"
NDK="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-$SDK/ndk/$NDK_VERSION}}"
LLVM_BIN="$NDK/toolchains/llvm/prebuilt/$HOST_TAG/bin"
COMPILE_SDK="${COMPILE_SDK:-35}"
BUILD_TOOLS="${BUILD_TOOLS:-35.0.0}"

VERSION="${MODULE_VERSION:-$(grep -E '^version=' "$PROJ/module/module.prop" | head -n1 | cut -d= -f2 | tr -d '\r\n')}"
VERSION="${VERSION:-v1.0.0}"

if [ ! -f "$PROJ/third_party/LSPlant/lsplant/src/main/jni/lsplant.cc" ] \
   || [ ! -f "$PROJ/third_party/dobby/prefab/modules/dobby/libs/android.arm64-v8a/libdobby.a" ] \
   || [ ! -f "$PROJ/third_party/libcxx/prefab/modules/cxx/libs/android.arm64-v8a/libcxx.a" ]; then
  bash "$PROJ/scripts/setup-deps.sh"
fi

echo "==> Building KSU Adaptive Icon Fix ($VERSION) on $UNAME_S..."
echo "==> [1/4] Running pure-JVM unit tests..."
mkdir -p "$PROJ/build/test-classes"
javac -source 17 -target 17 -d "$PROJ/build/test-classes" \
  "$PROJ/hook/src/main/java/io/ksu/iconfix/Config.java" \
  "$PROJ/hook/src/main/java/io/ksu/iconfix/PixelGrid.java" \
  "$PROJ/hook/src/main/java/io/ksu/iconfix/IconAnalyzer.java" \
  "$PROJ/hook/src/main/java/io/ksu/iconfix/IconReconstructor.java" \
  "$PROJ/hook/src/test/java/io/ksu/iconfix/IconFixTest.java"
java -cp "$PROJ/build/test-classes" io.ksu.iconfix.IconFixTest

echo "==> [2/4] Compiling Android hook.dex..."
rm -rf "$PROJ/build/dex-classes" "$PROJ/build/dex"
mkdir -p "$PROJ/build/dex-classes" "$PROJ/build/dex"
javac -source 17 -target 17 -cp "$SDK/platforms/android-$COMPILE_SDK/android.jar" -d "$PROJ/build/dex-classes" \
  "$PROJ/hook/src/main/java/io/ksu/iconfix/"*.java
"$SDK/build-tools/$BUILD_TOOLS/d8" --release --min-api 31 \
  --lib "$SDK/platforms/android-$COMPILE_SDK/android.jar" \
  --output "$PROJ/build/dex" \
  "$PROJ/build/dex-classes/io/ksu/iconfix/"*.class
mv "$PROJ/build/dex/classes.dex" "$PROJ/build/dex/hook.dex"

echo "==> [3/4] Building arm64-v8a Zygisk + LSPlant native library..."
if [ ! -f "$PROJ/build/native-arm64/build.ninja" ]; then
  cmake -S "$PROJ/native" -B "$PROJ/build/native-arm64" -G Ninja \
    -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI=arm64-v8a \
    -DANDROID_PLATFORM=android-31 \
    -DANDROID_STL=none \
    -DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON \
    -DCMAKE_BUILD_TYPE=Release
fi
cmake --build "$PROJ/build/native-arm64" -j"$JOBS"

echo "==> [4/4] Packaging KernelSU module zip..."
STAGE="$PROJ/build/module-stage"
DIST="$PROJ/dist"
rm -rf "$STAGE"
mkdir -p "$STAGE/zygisk" "$STAGE/dex" "$DIST"

cp -R "$PROJ/module/"* "$STAGE/"
# Sync version pill in WebUI with module.prop version
python3 -c '
import pathlib, re, sys
p = pathlib.Path(sys.argv[1])
v = sys.argv[2]
txt = p.read_text(encoding="utf-8")
txt = re.sub(r"(<span class=\"version-pill\">)[^<]*(</span>)", rf"\g<1>{v}\g<2>", txt, count=1)
p.write_text(txt, encoding="utf-8")
' "$STAGE/webroot/index.html" "$VERSION"

cp "$PROJ/build/dex/hook.dex" "$STAGE/dex/hook.dex"
cp "$PROJ/build/native-arm64/libzygisk_iconfix.so" "$STAGE/zygisk/arm64-v8a.so"
"$LLVM_BIN/llvm-strip" --strip-all "$STAGE/zygisk/arm64-v8a.so"

# Verify Zygisk exported entry points & 16KB alignment
echo "--- Stripped arm64-v8a.so size & exports ---"
ls -lh "$STAGE/zygisk/arm64-v8a.so" "$STAGE/dex/hook.dex"
"$LLVM_BIN/llvm-nm" -D --defined-only "$STAGE/zygisk/arm64-v8a.so" | grep -E 'zygisk_module_entry|zygisk_companion_entry'
"$LLVM_BIN/llvm-readelf" -l "$STAGE/zygisk/arm64-v8a.so" | grep LOAD | head -n 4

ZIP_PATH="$DIST/ksu-adaptive-icon-$VERSION.zip"
rm -f "$ZIP_PATH" "$ZIP_PATH.sha256"
(cd "$STAGE" && zip -qr "$ZIP_PATH" .)
if command -v sha256sum >/dev/null 2>&1; then
  (cd "$DIST" && sha256sum "ksu-adaptive-icon-$VERSION.zip" | tee "ksu-adaptive-icon-$VERSION.zip.sha256")
else
  (cd "$DIST" && shasum -a 256 "ksu-adaptive-icon-$VERSION.zip" | tee "ksu-adaptive-icon-$VERSION.zip.sha256")
fi
echo "BUILD_COMPLETE: $ZIP_PATH"
