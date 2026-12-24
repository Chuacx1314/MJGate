#!/usr/bin/env bash
set -euo pipefail

VERSION="${1:-1.0.0}"
BUILD_NUMBER="${2:-1}"
ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
DIST_DIR="$ROOT_DIR/dist"
ARCHIVE_DIR="$ROOT_DIR/build"

rm -rf "$DIST_DIR" "$ARCHIVE_DIR"
mkdir -p "$DIST_DIR" "$ARCHIVE_DIR"

cd "$ROOT_DIR"

echo "Generating Xcode project with XcodeGen..."
xcodegen generate

echo "Building unsigned iOS Release app ($VERSION / $BUILD_NUMBER)..."
xcodebuild \
  -project MJGate.xcodeproj \
  -scheme MJGate \
  -configuration Release \
  -destination 'generic/platform=iOS' \
  -derivedDataPath "$ARCHIVE_DIR/DerivedData" \
  MARKETING_VERSION="$VERSION" \
  CURRENT_PROJECT_VERSION="$BUILD_NUMBER" \
  CODE_SIGNING_ALLOWED=NO \
  CODE_SIGNING_REQUIRED=NO \
  CODE_SIGN_IDENTITY="" \
  build

APP_PATH="$ARCHIVE_DIR/DerivedData/Build/Products/Release-iphoneos/MJGate.app"
if [ ! -d "$APP_PATH" ]; then
  echo "ERROR: Expected built app not found at $APP_PATH" >&2
  exit 1
fi

EXT_PATH="$APP_PATH/PlugIns/MJGateLiveActivity.appex"
if [ ! -d "$EXT_PATH" ]; then
  echo "ERROR: Expected embedded Live Activity extension not found at $EXT_PATH" >&2
  exit 1
fi
echo "Verified embedded extension: $EXT_PATH"

PAYLOAD_DIR="$ARCHIVE_DIR/Payload"
rm -rf "$PAYLOAD_DIR"
mkdir -p "$PAYLOAD_DIR"
cp -R "$APP_PATH" "$PAYLOAD_DIR/MJGate.app"

IPA_NAME="MJGate-iOS-${VERSION}-unsigned.ipa"
IPA_PATH="$DIST_DIR/$IPA_NAME"
(cd "$ARCHIVE_DIR" && zip -qry "$IPA_PATH" Payload)

SHA256="$(shasum -a 256 "$IPA_PATH" | awk '{print $1}')"
echo "$SHA256  $IPA_NAME" > "$DIST_DIR/${IPA_NAME}.sha256"
echo "Built: $IPA_PATH"
echo "SHA-256: $SHA256"
