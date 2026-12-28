#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")" && pwd)"
DIST_DIR="${DIST_DIR:-$ROOT_DIR/dist}"
BUILD_TMP="$ROOT_DIR/.build"
KEYSTORE="${KEYSTORE:-$ROOT_DIR/lsposed/release.keystore}"
KS_PASS="${KS_PASS:-android123}"
KS_ALIAS="${KS_ALIAS:-bgkeeper}"

# Auto-detect Android SDK build-tools & platform android.jar (append to PATH so native system aapt wins on arm64)
SDK_ROOT="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}"
if [ -z "$SDK_ROOT" ] && [ -d "/opt/antigem/android-sdk" ]; then
    SDK_ROOT="/opt/antigem/android-sdk"
fi
if [ -n "$SDK_ROOT" ] && [ -d "$SDK_ROOT/build-tools" ]; then
    LATEST_BT="$(ls -1 "$SDK_ROOT/build-tools" | sort -V | tail -n 1)"
    if [ -n "$LATEST_BT" ] && [ -d "$SDK_ROOT/build-tools/$LATEST_BT" ]; then
        export PATH="$PATH:$SDK_ROOT/build-tools/$LATEST_BT"
    fi
fi

FRAMEWORK_RES="${FRAMEWORK_RES:-}"
if [ -z "$FRAMEWORK_RES" ]; then
    if [ -f "/system/framework/framework-res.apk" ]; then
        FRAMEWORK_RES="/system/framework/framework-res.apk"
    elif [ -n "$SDK_ROOT" ] && [ -d "$SDK_ROOT/platforms" ]; then
        LATEST_PLAT="$(ls -1 "$SDK_ROOT/platforms" | grep -E '^android-[0-9]+$' | sort -V | tail -n 1 || true)"
        if [ -z "$LATEST_PLAT" ]; then
            LATEST_PLAT="$(ls -1 "$SDK_ROOT/platforms" | sort -V | tail -n 1)"
        fi
        if [ -n "$LATEST_PLAT" ] && [ -f "$SDK_ROOT/platforms/$LATEST_PLAT/android.jar" ]; then
            FRAMEWORK_RES="$SDK_ROOT/platforms/$LATEST_PLAT/android.jar"
        fi
    fi
fi

if [ -z "$FRAMEWORK_RES" ] || [ ! -f "$FRAMEWORK_RES" ]; then
    echo "ERROR: FRAMEWORK_RES / android.jar not found. Set FRAMEWORK_RES=/path/to/android.jar" >&2
    exit 1
fi

# Auto-detect Android NDK clang for native aarch64 Magisk daemon
NDK_CLANG="${NDK_CLANG:-}"
NDK_STRIP="${NDK_STRIP:-}"
if [ -z "$NDK_CLANG" ] && [ -n "$SDK_ROOT" ] && [ -d "$SDK_ROOT/ndk" ]; then
    LATEST_NDK="$(ls -1 "$SDK_ROOT/ndk" | sort -V | tail -n 1)"
    if [ -n "$LATEST_NDK" ]; then
        CAND="$(echo "$SDK_ROOT/ndk/$LATEST_NDK"/toolchains/llvm/prebuilt/*/bin/aarch64-linux-android26-clang | awk '{print $1}')"
        if [ -x "$CAND" ]; then
            NDK_CLANG="$CAND"
            NDK_STRIP="$(dirname "$CAND")/llvm-strip"
        fi
    fi
fi

zipalign_apk() {
    local src="$1"
    local dst="$2"
    if command -v zipalign >/dev/null 2>&1 && zipalign -f 4 "$src" "$dst" 2>/dev/null; then
        return 0
    fi
    python3 - "$src" "$dst" <<'PYEOF'
import struct, sys, zipfile

src_path, dst_path = sys.argv[1], sys.argv[2]
with open(src_path, "rb") as f:
    src_bytes = f.read()

with zipfile.ZipFile(src_path, "r") as zf:
    infos = zf.infolist()

out = bytearray()
cd_entries = bytearray()

for info in infos:
    lh_off = info.header_offset
    if src_bytes[lh_off:lh_off + 4] != b"PK\x03\x04":
        raise RuntimeError(f"Bad local header for {info.filename}")
    _, ver, flag, comp, mtime, mdate, crc, csz, usz, nlen, elen = struct.unpack_from("<IHHHHHIIIHH", src_bytes, lh_off)
    name_bytes = src_bytes[lh_off + 30:lh_off + 30 + nlen]
    extra_bytes = src_bytes[lh_off + 30 + nlen:lh_off + 30 + nlen + elen]
    data_start = lh_off + 30 + nlen + elen
    comp_data = src_bytes[data_start:data_start + info.compress_size]

    # Clear data-descriptor flag (bit 3) since we write exact crc/sizes in local header
    flag_clean = flag & ~0x0008
    new_off = len(out)
    new_extra = extra_bytes
    if comp == 0:  # ZIP_STORED: align payload to 4096 for .so or 4 for resources/assets
        align = 4096 if info.filename.endswith(".so") else 4
        payload_off = new_off + 30 + len(name_bytes) + len(new_extra)
        pad = (align - (payload_off % align)) % align
        if pad:
            new_extra = new_extra + (b"\x00" * pad)

    out += struct.pack(
        "<IHHHHHIIIHH",
        0x04034B50, ver, flag_clean, comp, mtime, mdate,
        info.CRC, info.compress_size, info.file_size, len(name_bytes), len(new_extra)
    )
    out += name_bytes + new_extra + comp_data

    comment_bytes = info.comment or b""
    cd_entries += struct.pack(
        "<IHHHHHHIIIHHHHHII",
        0x02014B50, info.create_version, ver, flag_clean, comp, mtime, mdate,
        info.CRC, info.compress_size, info.file_size,
        len(name_bytes), len(extra_bytes), len(comment_bytes),
        0, info.internal_attr, info.external_attr, new_off
    )
    cd_entries += name_bytes + extra_bytes + comment_bytes

cd_off = len(out)
out += cd_entries
out += struct.pack(
    "<IHHHHIIH",
    0x06054B50, 0, 0, len(infos), len(infos), len(cd_entries), cd_off, 0
)

with open(dst_path, "wb") as f:
    f.write(out)
PYEOF
}

rm -rf "$BUILD_TMP" "$DIST_DIR"
mkdir -p "$DIST_DIR" "$BUILD_TMP/stubs_classes" "$BUILD_TMP/app_classes" "$BUILD_TMP/dex" "$BUILD_TMP/magisk_pkg"

echo "[1/6] Building native aarch64 C daemon (bgkeeperd)..."
cp "$ROOT_DIR/magisk/module.prop" \
   "$ROOT_DIR/magisk/packages.conf" \
   "$ROOT_DIR/magisk/service.sh" \
   "$ROOT_DIR/magisk/apply_lowram.sh" \
   "$BUILD_TMP/magisk_pkg/"
chmod 0755 "$BUILD_TMP/magisk_pkg/service.sh" "$BUILD_TMP/magisk_pkg/apply_lowram.sh"

if [ -n "$NDK_CLANG" ] && [ -x "$NDK_CLANG" ] && [ -f "$ROOT_DIR/magisk/bgkeeperd.c" ]; then
    mkdir -p "$BUILD_TMP/magisk_pkg/bin"
    "$NDK_CLANG" -O3 -std=c11 -Wall -Wextra -Werror \
        -fPIE -pie -fdata-sections -ffunction-sections -Wl,--gc-sections \
        -o "$BUILD_TMP/magisk_pkg/bin/bgkeeperd" \
        "$ROOT_DIR/magisk/bgkeeperd.c"
    if [ -n "$NDK_STRIP" ] && [ -x "$NDK_STRIP" ]; then
        "$NDK_STRIP" --strip-all "$BUILD_TMP/magisk_pkg/bin/bgkeeperd"
    fi
    chmod 0755 "$BUILD_TMP/magisk_pkg/bin/bgkeeperd"
    ls -lh "$BUILD_TMP/magisk_pkg/bin/bgkeeperd"
else
    echo "    (NDK clang not found — packaging shell fallback only)"
fi

echo "[2/6] Packaging Magisk / KernelSU module..."
(
    cd "$BUILD_TMP/magisk_pkg"
    zip -r9 "$DIST_DIR/roblox-bg-keeper-magisk.zip" .
)

echo "[3/6] Compiling compileOnly stubs..."
find "$ROOT_DIR/lsposed/stubs" -name "*.java" > "$BUILD_TMP/stubs_sources.txt"
javac -source 1.8 -target 1.8 -d "$BUILD_TMP/stubs_classes" @"$BUILD_TMP/stubs_sources.txt"
(
    cd "$BUILD_TMP/stubs_classes"
    zip -qr "$BUILD_TMP/stubs.jar" .
)

echo "[4/6] Compiling LSPosed App + Telegram Monitor Java sources -> DEX..."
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

echo "[5/6] Packaging resources, launcher icon, panel.html & classes.dex..."
AAPT2_CMD=()
if [ -n "${AAPT2:-}" ] && [ -x "$AAPT2" ]; then
    AAPT2_CMD=("$AAPT2")
elif [ -f "/opt/antigem/tools/apktool.jar" ] && command -v qemu-x86_64 >/dev/null 2>&1; then
    (cd "$BUILD_TMP" && jar xf /opt/antigem/tools/apktool.jar prebuilt/linux/aapt2)
    chmod +x "$BUILD_TMP/prebuilt/linux/aapt2"
    AAPT2_CMD=(qemu-x86_64 "$BUILD_TMP/prebuilt/linux/aapt2")
elif command -v aapt2 >/dev/null 2>&1; then
    AAPT2_CMD=(aapt2)
fi

if [ "${#AAPT2_CMD[@]}" -gt 0 ]; then
    "${AAPT2_CMD[@]}" compile --dir "$ROOT_DIR/lsposed/res" -o "$BUILD_TMP/res.zip"
    "${AAPT2_CMD[@]}" link \
        -I "$FRAMEWORK_RES" \
        --manifest "$ROOT_DIR/lsposed/AndroidManifest.xml" \
        -A "$ROOT_DIR/lsposed/assets" \
        -o "$BUILD_TMP/unaligned.apk" \
        "$BUILD_TMP/res.zip"
else
    aapt package -f \
        -M "$ROOT_DIR/lsposed/AndroidManifest.xml" \
        -S "$ROOT_DIR/lsposed/res" \
        -A "$ROOT_DIR/lsposed/assets" \
        -I "$FRAMEWORK_RES" \
        -F "$BUILD_TMP/unaligned.apk"
fi

(
    cd "$BUILD_TMP/dex"
    zip -9 "$BUILD_TMP/unaligned.apk" classes.dex
)

zipalign_apk "$BUILD_TMP/unaligned.apk" "$BUILD_TMP/aligned.apk"

echo "[6/6] Signing APK (v1+v2+v3)..."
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
