#!/bin/bash
set -euo pipefail

if [ "$#" -ne 1 ]; then
  echo "Usage: $0 /path/to/LegacyPilot-Portable" >&2
  exit 2
fi

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
PORTABLE_ROOT="$(cd "$1" && pwd)"
JAVA_HOME_PORTABLE="$PORTABLE_ROOT/runtime/macos-arm64/jdk/Contents/Home"
JAVAC="$JAVA_HOME_PORTABLE/bin/javac"
JAR="$JAVA_HOME_PORTABLE/bin/jar"
JPACKAGE="$JAVA_HOME_PORTABLE/bin/jpackage"
BUILD_DIR="$(mktemp -d "${TMPDIR:-/tmp}/legacypilot-mac-app.XXXXXX")"
APP="$PORTABLE_ROOT/LegacyPilot.app"

cleanup() {
  rm -rf "$BUILD_DIR"
}
trap cleanup EXIT

for required in "$JAVAC" "$JAR" "$JPACKAGE" "$SCRIPT_DIR/macos/PortableMacLauncher.java"; do
  if [ ! -e "$required" ]; then
    echo "Missing required file: $required" >&2
    exit 1
  fi
done

mkdir -p "$BUILD_DIR/input" "$BUILD_DIR/image"
"$JAVAC" --release 21 -d "$BUILD_DIR/classes" "$SCRIPT_DIR/macos/PortableMacLauncher.java"
"$JAR" --create --file "$BUILD_DIR/input/portable-mac-launcher.jar" \
  -C "$BUILD_DIR/classes" .
cp "$BUILD_DIR/input/portable-mac-launcher.jar" "$PORTABLE_ROOT/app/portable-mac-launcher.jar"

"$JPACKAGE" \
  --type app-image \
  --dest "$BUILD_DIR/image" \
  --name LegacyPilot \
  --input "$BUILD_DIR/input" \
  --main-jar portable-mac-launcher.jar \
  --main-class PortableMacLauncher \
  --app-version 1.0.0 \
  --description "Portable local coding agent" \
  --vendor "LegacyPilot" \
  --mac-package-identifier io.legacypilot.portable \
  --add-modules java.desktop,java.net.http,java.logging \
  --java-options -Xdock:name=LegacyPilot

rm -rf "$APP"
cp -R "$BUILD_DIR/image/LegacyPilot.app" "$APP"

if command -v codesign >/dev/null 2>&1; then
  codesign --force --deep --sign - "$APP" >/dev/null
fi

echo "Created $APP"
