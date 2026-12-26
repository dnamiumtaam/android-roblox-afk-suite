#!/system/bin/sh
# Run as root (su -c sh apply_lowram.sh [fps])
# Applies low-RAM & target FPS ClientAppSettings.json across all installed Roblox packages
TARGET_FPS="${1:-12}"
MODDIR=${0%/*}
CONF="$MODDIR/packages.conf"

JSON_PAYLOAD=$(cat <<EOF
{
  "DFIntTaskSchedulerTargetFps": $TARGET_FPS,
  "FFlagDebugDisableTelemetryEphemeralCounter": true,
  "FFlagDebugDisableTelemetryEventIngest": true,
  "FIntRomarkStartWithGraphicQualityLevel": 1,
  "DFFlagTextureQualityOverrideEnabled": true,
  "DFIntTextureQualityOverride": 0,
  "FIntFRMMinGrassDistance": 0,
  "FIntFRMMaxGrassDistance": 0,
  "FFlagGlobalWindRendering": false
}
EOF
)

PKG_LIST=$(pm list packages 2>/dev/null | sed 's/^package://')

apply_to_pkg() {
    pkg="$1"
    data_dir="/data/data/$pkg"
    [ -d "$data_dir" ] || return
    uid=$(stat -c '%u' "$data_dir" 2>/dev/null)
    gid=$(stat -c '%g' "$data_dir" 2>/dev/null)

    for rel in "files/ClientSettings" "files/exe/ClientSettings"; do
        target_dir="$data_dir/$rel"
        mkdir -p "$target_dir"
        printf '%s\n' "$JSON_PAYLOAD" > "$target_dir/ClientAppSettings.json"
        if [ -n "$uid" ] && [ -n "$gid" ]; then
            chown -R "$uid:$gid" "$data_dir/files" 2>/dev/null
        fi
        chmod 0644 "$target_dir/ClientAppSettings.json" 2>/dev/null
    done
    echo "[+] Applied ${TARGET_FPS} FPS & Low-RAM profile -> $pkg"
}

if [ -f "$CONF" ]; then
    while IFS= read -r pattern || [ -n "$pattern" ]; do
        case "$pattern" in
            ""|\#*) continue ;;
        esac
        for pkg in $PKG_LIST; do
            case "$pkg" in
                "$pattern"*) apply_to_pkg "$pkg" ;;
            esac
        done
    done < "$CONF"
else
    for pkg in $PKG_LIST; do
        case "$pkg" in
            com.roblox.*) apply_to_pkg "$pkg" ;;
        esac
    done
fi
