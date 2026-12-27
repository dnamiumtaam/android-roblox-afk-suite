package com.astrix.bgkeeper;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

public final class RootShell {
    private RootShell() {}

    public static final class ExecResult {
        public final int exitCode;
        public final boolean timedOut;
        public final String output;

        public ExecResult(int exitCode, boolean timedOut, String output) {
            this.exitCode = exitCode;
            this.timedOut = timedOut;
            this.output = output == null ? "" : output;
        }
    }

    public static ExecResult execText(String script, long timeoutSec) {
        Process p = null;
        try {
            ProcessBuilder pb = new ProcessBuilder("su", "-c", script);
            pb.redirectErrorStream(true);
            p = pb.start();

            final InputStream in = p.getInputStream();
            final ByteArrayOutputStream bufOut = new ByteArrayOutputStream(8192);
            Thread reader = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        byte[] buf = new byte[4096];
                        int n;
                        int total = 0;
                        final int maxBytes = 2 * 1024 * 1024;
                        while ((n = in.read(buf)) != -1) {
                            if (total < maxBytes) {
                                int toWrite = Math.min(n, maxBytes - total);
                                bufOut.write(buf, 0, toWrite);
                                total += toWrite;
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }, "BgKeeper-SuReader");
            reader.setDaemon(true);
            reader.start();

            boolean finished = p.waitFor(Math.max(2L, timeoutSec), TimeUnit.SECONDS);
            if (!finished) {
                p.destroyForcibly();
                reader.join(500L);
                return new ExecResult(-1, true, new String(bufOut.toByteArray(), StandardCharsets.UTF_8));
            }
            reader.join(1500L);
            return new ExecResult(p.exitValue(), false, new String(bufOut.toByteArray(), StandardCharsets.UTF_8));
        } catch (Throwable t) {
            return new ExecResult(-1, false, t.getMessage() == null ? "" : t.getMessage());
        } finally {
            if (p != null) {
                try { p.destroyForcibly(); } catch (Throwable ignored) {}
            }
        }
    }

    public static byte[] execBytes(String script, long timeoutSec) {
        Process p = null;
        try {
            ProcessBuilder pb = new ProcessBuilder("su", "-c", script);
            p = pb.start();

            final InputStream errStream = p.getErrorStream();
            Thread errDrainer = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        byte[] drain = new byte[1024];
                        while (errStream.read(drain) != -1) {
                            // discard stderr to avoid pipe buffer deadlock
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }, "BgKeeper-SuErrDrain");
            errDrainer.setDaemon(true);
            errDrainer.start();

            final InputStream in = p.getInputStream();
            final ByteArrayOutputStream outBuf = new ByteArrayOutputStream(512 * 1024);
            Thread outReader = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        byte[] buf = new byte[16384];
                        int n;
                        int total = 0;
                        final int maxBytes = 24 * 1024 * 1024;
                        while ((n = in.read(buf)) != -1) {
                            if (total < maxBytes) {
                                int toWrite = Math.min(n, maxBytes - total);
                                outBuf.write(buf, 0, toWrite);
                                total += toWrite;
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }, "BgKeeper-SuOutReader");
            outReader.setDaemon(true);
            outReader.start();

            boolean finished = p.waitFor(Math.max(3L, timeoutSec), TimeUnit.SECONDS);
            if (!finished) {
                p.destroyForcibly();
                outReader.join(500L);
                return null;
            }
            outReader.join(2000L);
            if (p.exitValue() != 0) {
                return null;
            }
            return outBuf.toByteArray();
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (p != null) {
                try { p.destroyForcibly(); } catch (Throwable ignored) {}
            }
        }
    }

    public static final class OptimizeResult {
        public final boolean ok;
        public final int exitCode;
        public final boolean timedOut;
        public final int appliedPackages;
        public final int lockedProcesses;

        public OptimizeResult(boolean ok, int exitCode, boolean timedOut, int appliedPackages, int lockedProcesses) {
            this.ok = ok;
            this.exitCode = exitCode;
            this.timedOut = timedOut;
            this.appliedPackages = appliedPackages;
            this.lockedProcesses = lockedProcesses;
        }
    }

    public static OptimizeResult applySystemTweaksAndFps(int fps) {
        int safeFps = Math.max(5, Math.min(120, fps));
        String script =
                "/system/bin/device_config set_sync_disabled_for_tests persistent >/dev/null 2>&1; "
                + "/system/bin/device_config put activity_manager max_phantom_processes 2147483647 >/dev/null 2>&1; "
                + "/system/bin/device_config put activity_manager use_compaction false >/dev/null 2>&1; "
                + "settings put global cached_apps_freezer disabled >/dev/null 2>&1; "
                + "settings put global enable_freeform_support 1 >/dev/null 2>&1; "
                + "settings put global force_resizable_activities 1 >/dev/null 2>&1; "
                + "settings put global enable_non_resizable_multi_window 1 >/dev/null 2>&1; "
                + "JSON='{\"DFIntTaskSchedulerTargetFps\":" + safeFps + ","
                + "\"FFlagDebugDisableTelemetryEphemeralCounter\":true,"
                + "\"FFlagDebugDisableTelemetryEventIngest\":true,"
                + "\"FIntRomarkStartWithGraphicQualityLevel\":1,"
                + "\"DFFlagTextureQualityOverrideEnabled\":true,"
                + "\"DFIntTextureQualityOverride\":0,"
                + "\"FIntFRMMinGrassDistance\":0,"
                + "\"FIntFRMMaxGrassDistance\":0,"
                + "\"FFlagGlobalWindRendering\":false}'; "
                + "applied=0; "
                + "for pkg in $(pm list packages 2>/dev/null | sed 's/^package://' | grep '^com\\.roblox\\.'); do "
                + "  dumpsys deviceidle whitelist +$pkg >/dev/null 2>&1; "
                + "  cmd appops set $pkg RUN_IN_BACKGROUND allow >/dev/null 2>&1; "
                + "  cmd appops set $pkg RUN_ANY_IN_BACKGROUND allow >/dev/null 2>&1; "
                + "  cmd appops set $pkg WAKE_LOCK allow >/dev/null 2>&1; "
                + "  if [ -d \"/data/data/$pkg\" ]; then "
                + "    u=$(stat -c '%u' \"/data/data/$pkg\" 2>/dev/null); g=$(stat -c '%g' \"/data/data/$pkg\" 2>/dev/null); "
                + "    for rel in files/ClientSettings files/exe/ClientSettings; do "
                + "      mkdir -p \"/data/data/$pkg/$rel\"; "
                + "      printf '%s\\n' \"$JSON\" > \"/data/data/$pkg/$rel/ClientAppSettings.json\"; "
                + "      chmod 0644 \"/data/data/$pkg/$rel/ClientAppSettings.json\" 2>/dev/null; "
                + "    done; "
                + "    if [ -n \"$u\" ] && [ -n \"$g\" ]; then chown -R $u:$g \"/data/data/$pkg/files\" 2>/dev/null; fi; "
                + "    applied=$((applied+1)); "
                + "  fi; "
                + "done; "
                + "locked=0; "
                + "for d in /proc/[0-9]*; do "
                + "  [ -r \"$d/cmdline\" ] || continue; "
                + "  p=$(tr '\\0' ' ' < \"$d/cmdline\" 2>/dev/null | awk '{print $1}'); "
                + "  case \"$p\" in com.roblox.*) "
                + "    echo -900 > \"$d/oom_score_adj\" 2>/dev/null; "
                + "    uid=$(stat -c '%u' \"$d\" 2>/dev/null); pid=${d#/proc/}; "
                + "    if [ -n \"$uid\" ]; then "
                + "      [ -w \"/sys/fs/cgroup/uid_${uid}/pid_${pid}/cgroup.freeze\" ] && echo 0 > \"/sys/fs/cgroup/uid_${uid}/pid_${pid}/cgroup.freeze\" 2>/dev/null; "
                + "      [ -w \"/sys/fs/cgroup/uid_${uid}/cgroup.freeze\" ] && echo 0 > \"/sys/fs/cgroup/uid_${uid}/cgroup.freeze\" 2>/dev/null; "
                + "    fi; "
                + "    locked=$((locked+1));; "
                + "  esac; "
                + "done; "
                + "echo \"__OPT__:$applied|$locked\"";

        ExecResult res = execText(script, 25L);
        if (res.timedOut || res.exitCode != 0) {
            return new OptimizeResult(false, res.exitCode, res.timedOut, 0, 0);
        }
        String[] lines = res.output.split("\\r?\\n");
        for (int i = lines.length - 1; i >= 0; i--) {
            String line = lines[i].trim();
            if (line.startsWith("__OPT__:")) {
                String payload = line.substring(8);
                String[] sp = payload.split("\\|");
                if (sp.length == 2) {
                    try {
                        int a = Integer.parseInt(sp[0].trim());
                        int l = Integer.parseInt(sp[1].trim());
                        return new OptimizeResult(true, 0, false, a, l);
                    } catch (Throwable ignored) {}
                }
            }
        }
        return new OptimizeResult(false, res.exitCode, false, 0, 0);
    }
}
