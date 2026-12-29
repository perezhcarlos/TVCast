#!/bin/zsh
# Builds TVCast.app next to this directory (../TVCast.app) with swiftc, then
# signs it with a stable identifier so Screen Recording grants stick. Also
# builds the tvcast-audio helper into the bundle and next to ../tvcast.py.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/.." && pwd)"
APP="$ROOT/TVCast.app"
BUILD="$HERE/build"
SCRIPT_SRC="$ROOT/tvcast.py"
BUNDLE_ID="com.carlos.tvcast"
TARGET="arm64-apple-macos13.0"

[[ -f "$SCRIPT_SRC" ]] || { echo "error: $SCRIPT_SRC not found" >&2; exit 1; }

SDK="$(xcrun --sdk macosx --show-sdk-path)"
SWIFTC=(xcrun --sdk macosx swiftc)

rm -rf "$BUILD" "$APP"
mkdir -p "$BUILD" "$APP/Contents/MacOS" "$APP/Contents/Resources"

echo "==> Compiling TVCast"
"${SWIFTC[@]}" -sdk "$SDK" -target "$TARGET" -swift-version 6 -O -parse-as-library \
    -module-name TVCast \
    "$HERE"/Sources/*.swift \
    -o "$APP/Contents/MacOS/TVCast"

echo "==> Compiling tvcast-audio"
"${SWIFTC[@]}" -sdk "$SDK" -target "$TARGET" -swift-version 6 -O \
    "$HERE/Tools/tvcast-audio.swift" -o "$APP/Contents/MacOS/tvcast-audio"

echo "==> Generating icon"
"${SWIFTC[@]}" -sdk "$SDK" -target "$TARGET" -swift-version 6 -O \
    "$HERE/Tools/make_icon.swift" -o "$BUILD/make_icon"
"$BUILD/make_icon" "$BUILD/AppIcon.iconset"
iconutil -c icns "$BUILD/AppIcon.iconset" -o "$APP/Contents/Resources/AppIcon.icns"

echo "==> Assembling bundle"
cp "$HERE/Info.plist" "$APP/Contents/Info.plist"
plutil -lint "$APP/Contents/Info.plist" >/dev/null
printf 'APPL????' > "$APP/Contents/PkgInfo"
cp "$SCRIPT_SRC" "$APP/Contents/Resources/tvcast.py"

# Prefer a real certificate: macOS ties the Screen Recording grant to the code
# signature, and an ad-hoc signature changes with every build (the grant is lost
# on each rebuild). A certificate gives a stable designated requirement.
# Override with SIGN_IDENTITY="..." or SIGN_IDENTITY=- for ad-hoc.
if [[ -z "${SIGN_IDENTITY:-}" ]]; then
    SIGN_IDENTITY="$(security find-identity -v -p codesigning 2>/dev/null \
        | sed -n 's/.*"\(Apple Development: [^"]*\)".*/\1/p' | head -1)"
    [[ -n "$SIGN_IDENTITY" ]] || SIGN_IDENTITY="-"
fi
echo "==> Signing (identity: ${SIGN_IDENTITY/#-/ad-hoc}, identifier $BUNDLE_ID)"
# The helper is signed first (as a nested executable) so the bundle seal covers it.
codesign --force --sign "$SIGN_IDENTITY" --identifier "$BUNDLE_ID.audio" "$APP/Contents/MacOS/tvcast-audio"
codesign --force --sign "$SIGN_IDENTITY" --identifier "$BUNDLE_ID" "$APP"
codesign --verify --strict --deep "$APP"

# Standalone CLI copy: tvcast.py looks for tvcast-audio next to itself.
cp "$APP/Contents/MacOS/tvcast-audio" "$ROOT/tvcast-audio"

echo "Built $APP"
