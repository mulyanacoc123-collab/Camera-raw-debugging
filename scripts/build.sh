#!/usr/bin/env bash
# Camera RAW Debug v0.11 - build APK di GitHub Codespaces (headless Linux)
# Pemakaian:  ./scripts/build.sh            -> build, hasil di dist/app-debug.apk
#             ./scripts/build.sh --setup-only -> hanya siapkan JDK/SDK/Gradle (dipakai devcontainer)
#             ./scripts/build.sh --serve    -> build lalu buka server HTTP port 8000 untuk unduh APK
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

GRADLE_VERSION="8.7"
ANDROID_PLATFORM="34"
BUILD_TOOLS="34.0.0"
CMDLINE_TOOLS_ZIP="commandlinetools-linux-11076708_latest.zip"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/android-sdk}"
export ANDROID_SDK_ROOT="$ANDROID_HOME"

SERVE=0
SETUP_ONLY=0
for a in "$@"; do
  if [ "$a" = "--serve" ]; then SERVE=1; fi
  if [ "$a" = "--setup-only" ]; then SETUP_ONLY=1; fi
done

say() { printf '\n\033[1;34m[build]\033[0m %s\n' "$*"; }
die() { printf '\n\033[1;31m[error]\033[0m %s\n' "$*" >&2; exit 1; }

# ---------- 1. Java 17-21 (Gradle 8.7 TIDAK mendukung Java 22+; Codespaces default bisa Java 25) ----------
java_major() { "$1" -version 2>&1 | head -n1 | sed -E 's/.*"([0-9]+).*/\1/'; }
ok_java() { # $1 = path ke binary java
  [ -x "$1" ] || return 1
  local m; m="$(java_major "$1" 2>/dev/null || echo 0)"
  [ "$m" -ge 17 ] 2>/dev/null && [ "$m" -le 21 ] 2>/dev/null
}
JAVA_BIN=""
if [ -n "${JAVA_HOME:-}" ] && ok_java "$JAVA_HOME/bin/java"; then
  JAVA_BIN="$JAVA_HOME/bin/java"
elif command -v java >/dev/null 2>&1 && ok_java "$(command -v java)"; then
  JAVA_BIN="$(command -v java)"; export JAVA_HOME="$(dirname "$(dirname "$(readlink -f "$JAVA_BIN")")")"
else
  JH="$(ls -d /usr/lib/jvm/java-17-openjdk-* 2>/dev/null | head -n1 || true)"
  if [ -z "$JH" ]; then
    say "Java 17-21 belum ada, memasang openjdk-17..."
    sudo apt-get update -qq
    sudo apt-get install -y -qq openjdk-17-jdk-headless unzip curl
    JH="$(ls -d /usr/lib/jvm/java-17-openjdk-* 2>/dev/null | head -n1 || true)"
  fi
  [ -n "$JH" ] || die "openjdk-17 gagal dipasang"
  export JAVA_HOME="$JH"
  JAVA_BIN="$JAVA_HOME/bin/java"
fi
export PATH="$JAVA_HOME/bin:$PATH"
say "JAVA_HOME=$JAVA_HOME"
say "Java: $("$JAVA_BIN" -version 2>&1 | head -n1)"
command -v unzip >/dev/null 2>&1 || sudo apt-get install -y -qq unzip
command -v curl  >/dev/null 2>&1 || sudo apt-get install -y -qq curl

# ---------- 2. Android SDK (command-line tools) ----------
SDKMANAGER="$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager"
if [ ! -x "$SDKMANAGER" ]; then
  say "Mengunduh Android command-line tools..."
  mkdir -p "$ANDROID_HOME/cmdline-tools"
  tmp="$(mktemp -d)"
  curl -fL --retry 3 -o "$tmp/cmd.zip" "https://dl.google.com/android/repository/$CMDLINE_TOOLS_ZIP"
  unzip -q "$tmp/cmd.zip" -d "$tmp"
  rm -rf "$ANDROID_HOME/cmdline-tools/latest"
  mv "$tmp/cmdline-tools" "$ANDROID_HOME/cmdline-tools/latest"
  rm -rf "$tmp"
fi
if [ ! -d "$ANDROID_HOME/platforms/android-$ANDROID_PLATFORM" ] || [ ! -d "$ANDROID_HOME/build-tools/$BUILD_TOOLS" ]; then
  say "Memasang platform-tools, android-$ANDROID_PLATFORM, build-tools $BUILD_TOOLS..."
  yes | "$SDKMANAGER" --licenses >/dev/null 2>&1 || true
  "$SDKMANAGER" "platform-tools" "platforms;android-$ANDROID_PLATFORM" "build-tools;$BUILD_TOOLS"
fi
echo "sdk.dir=$ANDROID_HOME" > local.properties

# ---------- 3. Gradle wrapper (dibuat otomatis jika belum ada) ----------
if [ ! -f gradlew ] || [ ! -f gradle/wrapper/gradle-wrapper.jar ]; then
  GH="$HOME/.gradle-dist/gradle-$GRADLE_VERSION"
  if [ ! -x "$GH/bin/gradle" ]; then
    say "Mengunduh Gradle $GRADLE_VERSION..."
    mkdir -p "$HOME/.gradle-dist"
    curl -fL --retry 3 -o "$HOME/.gradle-dist/gradle.zip" "https://services.gradle.org/distributions/gradle-$GRADLE_VERSION-bin.zip"
    unzip -q -o "$HOME/.gradle-dist/gradle.zip" -d "$HOME/.gradle-dist"
    rm -f "$HOME/.gradle-dist/gradle.zip"
  fi
  say "Membuat Gradle wrapper..."
  JAVA_HOME="$JAVA_HOME" "$GH/bin/gradle" wrapper --gradle-version "$GRADLE_VERSION" --no-daemon
fi
chmod +x gradlew

if [ "$SETUP_ONLY" -eq 1 ]; then
  say "Setup selesai (JDK, Android SDK, Gradle wrapper siap). Jalankan ./scripts/build.sh untuk build."
  exit 0
fi

# ---------- 4. Build ----------
say "Menjalankan ./gradlew assembleDebug ..."
./gradlew assembleDebug --no-daemon --stacktrace

# ---------- 5. Ambil output ----------
APK_SRC="app/build/outputs/apk/debug/app-debug.apk"
[ -f "$APK_SRC" ] || die "APK tidak ditemukan di $APK_SRC"
VERSION="$(grep -oP 'versionName\s+"\K[^"]+' app/build.gradle || echo unknown)"
mkdir -p dist
cp "$APK_SRC" dist/app-debug.apk
cp "$APK_SRC" "dist/CameraRawDebug-v${VERSION}-debug.apk"

say "SELESAI (v${VERSION})"
ls -lh dist/
echo
echo "Unduh: klik kanan dist/app-debug.apk di Explorer Codespaces -> Download"
echo "Atau jalankan: ./scripts/build.sh --serve  (lalu buka port 8000 di tab PORTS)"

if [ "$SERVE" -eq 1 ]; then
  say "Server HTTP di port 8000 (Ctrl+C untuk berhenti)"
  python3 -m http.server 8000 --directory dist
fi
