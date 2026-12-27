#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")" && pwd)"
DIST_DIR="${DIST_DIR:-$ROOT_DIR/dist}"
BUILD_TMP="$ROOT_DIR/.build"
KEYSTORE="${KEYSTORE:-$ROOT_DIR/lsposed/release.keystore}"
KS_PASS="${KS_PASS:-android123}"
KS_ALIAS="${KS_ALIAS:-bgkeeper}"
FRAMEWORK_RES="${FRAMEWORK_RES:-/system/framework/framework-res.apk}"

rm -rf "$BUILD_TMP" "$DIST_DIR"
mkdir -p "$DIST_DIR" "$BUILD_TMP/stubs_classes" "$BUILD_TMP/app_classes" "$BUILD_TMP/dex"

echo "[1/5] Packaging Magisk / KernelSU module..."
chmod 0755 "$ROOT_DIR/magisk/service.sh" "$ROOT_DIR/magisk/apply_lowram.sh"
(
    cd "$ROOT_DIR/magisk"
    zip -r9 "$DIST_DIR/roblox-bg-keeper-magisk.zip" module.prop packages.conf service.sh apply_lowram.sh
)

echo "[2/5] Compiling compileOnly stubs..."
find "$ROOT_DIR/lsposed/stubs" -name "*.java" > "$BUILD_TMP/stubs_sources.txt"
javac -source 1.8 -target 1.8 -d "$BUILD_TMP/stubs_classes" @"$BUILD_TMP/stubs_sources.txt"
(
    cd "$BUILD_TMP/stubs_classes"
    zip -qr "$BUILD_TMP/stubs.jar" .
)

echo "[3/5] Compiling LSPosed App + Telegram Monitor Java sources -> DEX..."
find "$ROOT_DIR/lsposed/src" -name "*.java" > "$BUILD_TMP/app_sources.txt"
javac -source 1.8 -target 1.8 \
    -cp "$BUILD_TMP/stubs.jar" \
    -d "$BUILD_TMP/app_classes" \
    @"$BUILD_TMP/app_sources.txt"

find "$BUILD_TMP/app_classes" -name "*.class" > "$BUILD_TMP/app_class_list.txt"
CLASS_FILES=()
while IFS= read -r f; do
    CLASS_FILES+=("$f")
done < "$BUILD_TMP/app_class_list.txt"
d8 --min-api 26 --lib "$BUILD_TMP/stubs.jar" --output "$BUILD_TMP/dex" "${CLASS_FILES[@]}"

echo "[4/5] Packaging resources, launcher icon, panel.html & classes.dex..."
aapt package -f \
    -M "$ROOT_DIR/lsposed/AndroidManifest.xml" \
    -S "$ROOT_DIR/lsposed/res" \
    -A "$ROOT_DIR/lsposed/assets" \
    -I "$FRAMEWORK_RES" \
    -F "$BUILD_TMP/unaligned.apk"

(
    cd "$BUILD_TMP/dex"
    zip -9 "$BUILD_TMP/unaligned.apk" classes.dex
)

zipalign -f 4 "$BUILD_TMP/unaligned.apk" "$BUILD_TMP/aligned.apk"

echo "[5/5] Signing APK (v1+v2+v3)..."
if [ ! -f "$KEYSTORE" ]; then
    keytool -genkeypair \
        -keystore "$KEYSTORE" \
        -storepass "$KS_PASS" \
        -keypass "$KS_PASS" \
        -alias "$KS_ALIAS" \
        -keyalg RSA \
        -keysize 2048 \
        -validity 10000 \
        -dname "CN=Astrix, OU=Android, O=Astrix, L=HN, S=HN, C=VN"
fi

apksigner sign \
    --v1-signing-enabled true \
    --v2-signing-enabled true \
    --v3-signing-enabled true \
    --ks "$KEYSTORE" \
    --ks-pass "pass:$KS_PASS" \
    --key-pass "pass:$KS_PASS" \
    --out "$DIST_DIR/roblox-bg-lsposed.apk" \
    "$BUILD_TMP/aligned.apk"

rm -f "$DIST_DIR/roblox-bg-lsposed.apk.idsig"
apksigner verify --verbose "$DIST_DIR/roblox-bg-lsposed.apk"

rm -rf "$BUILD_TMP"
ls -lh "$DIST_DIR"
