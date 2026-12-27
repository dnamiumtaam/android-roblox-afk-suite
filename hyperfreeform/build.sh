#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")" && pwd)"
DIST_DIR="${DIST_DIR:-$ROOT_DIR/dist}"
BUILD_TMP="$ROOT_DIR/.build"
KEYSTORE="${KEYSTORE:-$ROOT_DIR/debug.jks}"
KS_PASS="${KS_PASS:-android123}"
KS_ALIAS="${KS_ALIAS:-hyperfreeform}"
FRAMEWORK_RES="${FRAMEWORK_RES:-/system/framework/framework-res.apk}"

rm -rf "$BUILD_TMP" "$DIST_DIR"
mkdir -p "$DIST_DIR" "$BUILD_TMP/stubs_classes" "$BUILD_TMP/app_classes" "$BUILD_TMP/dex"

echo "[1/4] Compiling Xposed compileOnly stubs..."
find "$ROOT_DIR/stubs" -name "*.java" > "$BUILD_TMP/stubs_sources.txt"
javac -source 1.8 -target 1.8 -d "$BUILD_TMP/stubs_classes" @"$BUILD_TMP/stubs_sources.txt"
(
    cd "$BUILD_TMP/stubs_classes"
    zip -qr "$BUILD_TMP/stubs.jar" .
)

echo "[2/4] Compiling HyperFreeform Java sources -> DEX..."
find "$ROOT_DIR/src" -name "*.java" > "$BUILD_TMP/app_sources.txt"
javac -source 1.8 -target 1.8 \
    -cp "$BUILD_TMP/stubs.jar" \
    -d "$BUILD_TMP/app_classes" \
    @"$BUILD_TMP/app_sources.txt"

find "$BUILD_TMP/app_classes" -name "*.class" > "$BUILD_TMP/app_class_list.txt"
CLASS_FILES=()
while IFS= read -r f; do
    CLASS_FILES+=("$f")
done < "$BUILD_TMP/app_class_list.txt"
d8 --min-api 29 --lib "$BUILD_TMP/stubs.jar" --output "$BUILD_TMP/dex" "${CLASS_FILES[@]}"

echo "[3/4] Packaging AndroidManifest, resources, assets & classes.dex..."
aapt package -f \
    -M "$ROOT_DIR/AndroidManifest.xml" \
    -S "$ROOT_DIR/res" \
    -A "$ROOT_DIR/assets" \
    -I "$FRAMEWORK_RES" \
    -F "$BUILD_TMP/unaligned.apk"

(
    cd "$BUILD_TMP/dex"
    zip -9 "$BUILD_TMP/unaligned.apk" classes.dex
)

zipalign -f 4 "$BUILD_TMP/unaligned.apk" "$BUILD_TMP/aligned.apk"

echo "[4/4] Signing APK (v1+v2+v3)..."
if [ ! -f "$KEYSTORE" ]; then
    keytool -genkeypair \
        -keystore "$KEYSTORE" \
        -storepass "$KS_PASS" \
        -keypass "$KS_PASS" \
        -alias "$KS_ALIAS" \
        -keyalg RSA \
        -keysize 2048 \
        -validity 10000 \
        -dname "CN=HyperFreeform"
fi

apksigner sign \
    --v1-signing-enabled true \
    --v2-signing-enabled true \
    --v3-signing-enabled true \
    --ks "$KEYSTORE" \
    --ks-pass "pass:$KS_PASS" \
    --key-pass "pass:$KS_PASS" \
    --out "$DIST_DIR/HyperFreeform.apk" \
    "$BUILD_TMP/aligned.apk"

rm -f "$DIST_DIR/HyperFreeform.apk.idsig"
apksigner verify --verbose "$DIST_DIR/HyperFreeform.apk"

rm -rf "$BUILD_TMP"
ls -lh "$DIST_DIR"
