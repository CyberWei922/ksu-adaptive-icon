#!/usr/bin/env bash
# Fetch and patch third-party native build dependencies (LSPlant, Dobby, libcxx).
set -euo pipefail

PROJ="$(cd "$(dirname "$0")/.." && pwd)"
TP="$PROJ/third_party"
LSPLANT_COMMIT="afa900775f9d3a39970b0d6b7c7d4202ded61042"
DOBBY_URL="https://repo1.maven.org/maven2/io/github/vvb2060/ndk/dobby/1.2/dobby-1.2.aar"
LIBCXX_URL="https://repo1.maven.org/maven2/org/lsposed/libcxx/libcxx/28.1.13356709/libcxx-28.1.13356709.aar"

mkdir -p "$TP"

# 1. LSPlant (pinned commit with Android 17 / API 37 support) + required submodules + NDK r28c patch
if [ ! -f "$TP/LSPlant/lsplant/src/main/jni/lsplant.cc" ]; then
  echo "==> Cloning LSPlant @ $LSPLANT_COMMIT..."
  rm -rf "$TP/LSPlant"
  git clone --filter=blob:none https://github.com/LSPosed/LSPlant.git "$TP/LSPlant"
  git -C "$TP/LSPlant" checkout "$LSPLANT_COMMIT"
  git -C "$TP/LSPlant" submodule update --init --recursive \
    lsplant/src/main/jni/external/dex_builder \
    test/src/main/jni/external/xDL
  echo "==> Applying patches/lsplant-ndk28.patch..."
  git -C "$TP/LSPlant" apply "$PROJ/patches/lsplant-ndk28.patch"
else
  echo "==> LSPlant already present, skipping."
fi

# 2. Dobby static prefab AAR
if [ ! -f "$TP/dobby/prefab/modules/dobby/libs/android.arm64-v8a/libdobby.a" ]; then
  echo "==> Downloading Dobby 1.2 prefab..."
  rm -rf "$TP/dobby"
  mkdir -p "$TP/dobby"
  curl -fsSL "$DOBBY_URL" -o "$TP/dobby.aar"
  unzip -qo "$TP/dobby.aar" -d "$TP/dobby"
  rm -f "$TP/dobby.aar"
else
  echo "==> Dobby prefab already present, skipping."
fi

# 3. org.lsposed.libcxx standalone static prefab AAR
if [ ! -f "$TP/libcxx/prefab/modules/cxx/libs/android.arm64-v8a/libcxx.a" ]; then
  echo "==> Downloading org.lsposed.libcxx prefab..."
  rm -rf "$TP/libcxx"
  mkdir -p "$TP/libcxx"
  curl -fsSL "$LIBCXX_URL" -o "$TP/libcxx.aar"
  unzip -qo "$TP/libcxx.aar" -d "$TP/libcxx"
  rm -f "$TP/libcxx.aar"
else
  echo "==> libcxx prefab already present, skipping."
fi

echo "==> All third-party dependencies are ready."
