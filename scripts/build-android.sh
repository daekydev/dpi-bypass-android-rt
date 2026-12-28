#!/usr/bin/env bash
# dpibypass - Android APK derleme betigi
#
# Gereksinimler:
#   - Rust + hedefler:  rustup target add aarch64-linux-android armv7-linux-androideabi x86_64-linux-android
#   - cargo-ndk:        cargo install cargo-ndk
#   - Android NDK (r25+) ve SDK; ANDROID_NDK_HOME / ANDROID_HOME ortam degiskenleri
#   - Gradle 8.x (veya Android Studio; proje kokunu acin)
#
# Kullanim:  ./scripts/build-android.sh [debug|release]
set -euo pipefail
cd "$(dirname "$0")/.."

MODE="${1:-debug}"

echo "[1/2] Rust kutuphanesi Android icin derleniyor..."
cargo ndk -t arm64-v8a -t armeabi-v7a -t x86_64 -o app/src/main/jniLibs build --release

echo "[2/2] APK derleniyor..."
if [ "$MODE" = "release" ]; then
  gradle assembleRelease
else
  gradle assembleDebug
fi

echo "Tamamlandi. APK: app/build/outputs/apk/$MODE/"
