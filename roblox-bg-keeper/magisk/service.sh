#!/system/bin/sh
MODDIR=${0%/*}
CONF="$MODDIR/packages.conf"
LOG="$MODDIR/daemon.log"
DAEMON="$MODDIR/bin/bgkeeperd"

# Wait until boot completes
while [ "$(getprop sys.boot_completed)" != "1" ]; do
    sleep 3
done
sleep 5

echo "[$(date)] Starting Background Keeper daemon" > "$LOG"

# 1. Disable Android 12+ Phantom Process limits
/system/bin/device_config set_sync_disabled_for_tests persistent >/dev/null 2>&1
/system/bin/device_config put activity_manager max_phantom_processes 2147483647 >/dev/null 2>&1
settings put global settings_enable_monitor_phantom_procs false >/dev/null 2>&1

# 2. Disable Android 11+ Cached App Freezer & Compaction
/system/bin/device_config put activity_manager use_compaction false >/dev/null 2>&1
settings put global cached_apps_freezer disabled >/dev/null 2>&1

# 3. Enable Multi-Window Freeform & Multi-Resume so unfocused windows stay RESUMED
settings put global enable_freeform_support 1 >/dev/null 2>&1
settings put global force_resizable_activities 1 >/dev/null 2>&1
settings put global enable_non_resizable_multi_window 1 >/dev/null 2>&1
setprop persist.sys.fflag.override.settings_enable_monitor_phantom_procs false >/dev/null 2>&1

# 4. Prefer zero-fork native C daemon (aarch64) if compatible on this device
if [ -x "$DAEMON" ] && "$DAEMON" --version >/dev/null 2>&1; then
    exec "$DAEMON" "$MODDIR" --interval 15
fi

# Fallback shell loop (for non-arm64 architectures or uncompiled setups)
whitelist_packages() {
    [ -f "$CONF" ] || return
    PKG_LIST=$(pm list packages 2>/dev/null | sed 's/^package://')
    while IFS= read -r pattern || [ -n "$pattern" ]; do
        case "$pattern" in
            ""|\#*) continue ;;
        esac
        for pkg in $PKG_LIST; do
            case "$pkg" in
                "$pattern"*)
                    dumpsys deviceidle whitelist +"$pkg" >/dev/null 2>&1
                    cmd appops set "$pkg" RUN_IN_BACKGROUND allow >/dev/null 2>&1
                    cmd appops set "$pkg" RUN_ANY_IN_BACKGROUND allow >/dev/null 2>&1
                    cmd appops set "$pkg" WAKE_LOCK allow >/dev/null 2>&1
                    ;;
            esac
        done
    done < "$CONF"
}

whitelist_packages
LOOP_COUNT=0

while true; do
    if [ -f "$CONF" ]; then
        for pid_dir in /proc/[0-9]*; do
            [ -r "$pid_dir/cmdline" ] || continue
            cmdline=$(tr '\0' ' ' < "$pid_dir/cmdline" 2>/dev/null)
            [ -n "$cmdline" ] || continue
            proc_name=${cmdline%% *}

            while IFS= read -r pattern || [ -n "$pattern" ]; do
                case "$pattern" in
                    ""|\#*) continue ;;
                esac
                case "$proc_name" in
                    "$pattern"*)
                        pid=${pid_dir#/proc/}
                        if [ -w "$pid_dir/oom_score_adj" ]; then
                            echo -900 > "$pid_dir/oom_score_adj" 2>/dev/null
                        fi
                        uid=$(stat -c '%u' "$pid_dir" 2>/dev/null)
                        if [ -n "$uid" ]; then
                            if [ -w "/sys/fs/cgroup/uid_${uid}/pid_${pid}/cgroup.freeze" ]; then
                                echo 0 > "/sys/fs/cgroup/uid_${uid}/pid_${pid}/cgroup.freeze" 2>/dev/null
                            fi
                            if [ -w "/sys/fs/cgroup/uid_${uid}/cgroup.freeze" ]; then
                                echo 0 > "/sys/fs/cgroup/uid_${uid}/cgroup.freeze" 2>/dev/null
                            fi
                        fi
                        break
                        ;;
                esac
            done < "$CONF"
        done
    fi

    LOOP_COUNT=$((LOOP_COUNT + 1))
    if [ "$LOOP_COUNT" -ge 20 ]; then
        whitelist_packages
        LOOP_COUNT=0
    fi
    sleep 15
done
