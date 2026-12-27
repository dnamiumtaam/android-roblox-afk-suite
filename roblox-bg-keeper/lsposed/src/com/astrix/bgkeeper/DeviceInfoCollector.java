package com.astrix.bgkeeper;

import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageInfo;
import android.os.Build;
import android.os.Environment;
import android.os.StatFs;
import android.os.SystemClock;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;

public final class DeviceInfoCollector {
    private static volatile String lastRootRobloxSummary = "";
    private static volatile int lastRootRunningCount = -1;
    private static volatile int lastRootInstalledCount = -1;

    private DeviceInfoCollector() {}

    public static final class Snapshot {
        public String deviceName;
        public String androidVer;
        public String kernelArch;
        public String uptimeStr;
        public int batteryPct;
        public boolean charging;
        public double batteryTempC;
        public int batteryMv;
        public double cpuTempC;
        public int cpuCores;
        public String loadAvg;
        public long ramUsedMb;
        public long ramTotalMb;
        public int ramPct;
        public double storageFreeGb;
        public double storageTotalGb;
        public String localIp;
        public int installedClones;
        public int runningClones;
        public String runningDetail;
        public String timestamp;
    }

    public static Snapshot collect(Context ctx, boolean useRootProcessScan) {
        Snapshot s = new Snapshot();
        String brand = Build.MANUFACTURER == null ? "" : Build.MANUFACTURER.trim();
        String model = Build.MODEL == null ? "Android" : Build.MODEL.trim();
        s.deviceName = model.toLowerCase(Locale.ROOT).startsWith(brand.toLowerCase(Locale.ROOT))
                ? model : (brand + " " + model).trim();
        s.androidVer = "Android " + Build.VERSION.RELEASE + " (SDK " + Build.VERSION.SDK_INT + ")";
        s.kernelArch = System.getProperty("os.arch", "arm64") + " | " + System.getProperty("os.version", "");
        s.uptimeStr = formatDuration(SystemClock.elapsedRealtime() / 1000L);
        s.timestamp = new SimpleDateFormat("HH:mm:ss dd/MM/yyyy", Locale.getDefault()).format(new Date());

        // Battery
        try {
            Intent batt = ctx.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (batt != null) {
                int level = batt.getIntExtra("level", -1);
                int scale = batt.getIntExtra("scale", 100);
                s.batteryPct = (level >= 0 && scale > 0) ? (level * 100 / scale) : 0;
                int status = batt.getIntExtra("status", -1);
                s.charging = (status == 2 || status == 5); // CHARGING or FULL
                int temp = batt.getIntExtra("temperature", 0);
                s.batteryTempC = temp / 10.0;
                s.batteryMv = batt.getIntExtra("voltage", 0);
            }
        } catch (Throwable ignored) {
        }

        // RAM
        try {
            ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null) {
                ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
                am.getMemoryInfo(mi);
                s.ramTotalMb = mi.totalMem / (1024L * 1024L);
                long availMb = mi.availMem / (1024L * 1024L);
                s.ramUsedMb = Math.max(0L, s.ramTotalMb - availMb);
                s.ramPct = s.ramTotalMb > 0 ? (int) ((s.ramUsedMb * 100L) / s.ramTotalMb) : 0;
            }
        } catch (Throwable ignored) {
        }

        // CPU & Thermal
        s.cpuCores = Runtime.getRuntime().availableProcessors();
        s.loadAvg = readFirstLine("/proc/loadavg");
        if (s.loadAvg != null && s.loadAvg.contains(" ")) {
            String[] parts = s.loadAvg.split("\\s+");
            if (parts.length >= 3) {
                s.loadAvg = parts[0] + " / " + parts[1] + " / " + parts[2];
            }
        } else {
            s.loadAvg = "N/A";
        }
        s.cpuTempC = readMaxCpuThermalC();
        if (s.cpuTempC <= 0 && s.batteryTempC > 0) {
            s.cpuTempC = s.batteryTempC;
        }

        // Storage
        try {
            File dataDir = Environment.getDataDirectory();
            if (dataDir != null) {
                StatFs sf = new StatFs(dataDir.getPath());
                s.storageFreeGb = sf.getAvailableBytes() / (1024.0 * 1024.0 * 1024.0);
                s.storageTotalGb = sf.getTotalBytes() / (1024.0 * 1024.0 * 1024.0);
            }
        } catch (Throwable ignored) {
        }

        // Local IP
        s.localIp = resolveLocalIpv4();

        // Installed Roblox clones
        int installed = 0;
        try {
            List<PackageInfo> pkgs = ctx.getPackageManager().getInstalledPackages(0);
            if (pkgs != null) {
                for (PackageInfo pi : pkgs) {
                    if (pi != null && pi.packageName != null && pi.packageName.startsWith("com.roblox.")) {
                        installed++;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        if (installed == 0 && lastRootInstalledCount > 0) {
            installed = lastRootInstalledCount;
        }
        s.installedClones = installed;

        // Running Roblox instances (via root scan if enabled)
        if (useRootProcessScan) {
            scanRunningRobloxWithRoot();
            if (s.installedClones == 0 && lastRootInstalledCount > 0) {
                s.installedClones = lastRootInstalledCount;
            }
        }
        s.runningClones = lastRootRunningCount;
        s.runningDetail = lastRootRobloxSummary;
        return s;
    }

    public static void scanRunningRobloxWithRoot() {
        try {
            String cmd = "inst=$(pm list packages 2>/dev/null | grep -c '^package:com\\.roblox\\.'); "
                    + "echo \"__INST__:$inst\"; "
                    + "for d in /proc/[0-9]*; do "
                    + "[ -r \"$d/cmdline\" ] || continue; "
                    + "pkg=$(tr '\\0' ' ' < \"$d/cmdline\" 2>/dev/null | awk '{print $1}'); "
                    + "case \"$pkg\" in com.roblox.*) "
                    + "case \"$pkg\" in *:*) continue ;; esac; "
                    + "pid=${d#/proc/}; "
                    + "rss=$(awk '/VmRSS/{printf \"%.0f\", $2/1024}' \"$d/status\" 2>/dev/null); "
                    + "oom=$(cat \"$d/oom_score_adj\" 2>/dev/null); "
                    + "echo \"$pkg|PID:$pid|${rss:-0}MB|OOM:${oom:-0}\";; esac; done";
            RootShell.ExecResult res = RootShell.execText(cmd, 10L);
            if (res.timedOut || res.exitCode != 0) {
                return;
            }
            List<String> lines = new ArrayList<String>();
            for (String rawLine : res.output.split("\\r?\\n")) {
                String line = rawLine.trim();
                if (line.startsWith("__INST__:")) {
                    try {
                        lastRootInstalledCount = Integer.parseInt(line.substring(9).trim());
                    } catch (Throwable ignored) {}
                } else if (!line.isEmpty() && line.contains("|PID:")) {
                    lines.add(line);
                }
            }
            lastRootRunningCount = lines.size();
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < lines.size(); i++) {
                if (i > 0) sb.append("\n");
                sb.append("• ").append(lines.get(i));
            }
            lastRootRobloxSummary = sb.toString();
        } catch (Throwable ignored) {
        }
    }

    public static String toTelegramHtml(Snapshot s, String customLabel) {
        StringBuilder sb = new StringBuilder();
        sb.append("<b>📡 ").append(PrefsHelper.escapeHtml(
                (customLabel == null || customLabel.trim().isEmpty()) ? "ROBLOX BG KEEPER MONITOR" : customLabel.trim()
        )).append("</b>\n");
        sb.append("🕒 <code>").append(PrefsHelper.escapeHtml(s.timestamp)).append("</code>\n\n");

        sb.append("📱 <b>Thiết bị:</b> ").append(PrefsHelper.escapeHtml(s.deviceName)).append("\n");
        sb.append("🤖 <b>Hệ thống:</b> ").append(PrefsHelper.escapeHtml(s.androidVer)).append("\n");
        sb.append("⏱ <b>Uptime:</b> ").append(PrefsHelper.escapeHtml(s.uptimeStr))
          .append(" | 🌐 <code>").append(PrefsHelper.escapeHtml(s.localIp)).append("</code>\n");

        sb.append("🔋 <b>Pin:</b> ").append(s.batteryPct).append("% (")
          .append(s.charging ? "⚡ Đang sạc" : "Không sạc")
          .append(" | ").append(String.format(Locale.US, "%.1f°C", s.batteryTempC)).append(")\n");

        sb.append("🌡 <b>Nhiệt CPU:</b> ").append(String.format(Locale.US, "%.1f°C", s.cpuTempC))
          .append(" | ").append(s.cpuCores).append(" nhân (Load: ").append(PrefsHelper.escapeHtml(s.loadAvg)).append(")\n");

        sb.append("🧠 <b>RAM:</b> ").append(s.ramUsedMb).append(" / ").append(s.ramTotalMb)
          .append(" MB (").append(s.ramPct).append("%)\n");

        sb.append("💾 <b>Bộ nhớ trống:</b> ").append(String.format(Locale.US, "%.1f / %.1f GB", s.storageFreeGb, s.storageTotalGb)).append("\n");

        if (s.runningClones >= 0) {
            sb.append("🎮 <b>Roblox đang chạy:</b> ").append(s.runningClones)
              .append(" / ").append(s.installedClones).append(" bản cài\n");
            if (s.runningDetail != null && !s.runningDetail.isEmpty()) {
                sb.append("<code>").append(PrefsHelper.escapeHtml(s.runningDetail)).append("</code>");
            }
        } else {
            sb.append("🎮 <b>Roblox đã cài:</b> ").append(s.installedClones).append(" bản");
        }
        return sb.toString();
    }

    public static String toJson(Snapshot s) {
        return "{"
                + "\"deviceName\":\"" + PrefsHelper.escapeJson(s.deviceName) + "\","
                + "\"androidVer\":\"" + PrefsHelper.escapeJson(s.androidVer) + "\","
                + "\"uptime\":\"" + PrefsHelper.escapeJson(s.uptimeStr) + "\","
                + "\"batteryPct\":" + s.batteryPct + ","
                + "\"charging\":" + s.charging + ","
                + "\"batteryTempC\":" + String.format(Locale.US, "%.1f", s.batteryTempC) + ","
                + "\"cpuTempC\":" + String.format(Locale.US, "%.1f", s.cpuTempC) + ","
                + "\"cpuCores\":" + s.cpuCores + ","
                + "\"loadAvg\":\"" + PrefsHelper.escapeJson(s.loadAvg) + "\","
                + "\"ramUsedMb\":" + s.ramUsedMb + ","
                + "\"ramTotalMb\":" + s.ramTotalMb + ","
                + "\"ramPct\":" + s.ramPct + ","
                + "\"storageFreeGb\":" + String.format(Locale.US, "%.1f", s.storageFreeGb) + ","
                + "\"storageTotalGb\":" + String.format(Locale.US, "%.1f", s.storageTotalGb) + ","
                + "\"localIp\":\"" + PrefsHelper.escapeJson(s.localIp) + "\","
                + "\"installedClones\":" + s.installedClones + ","
                + "\"runningClones\":" + s.runningClones + ","
                + "\"runningDetail\":\"" + PrefsHelper.escapeJson(s.runningDetail) + "\","
                + "\"timestamp\":\"" + PrefsHelper.escapeJson(s.timestamp) + "\""
                + "}";
    }

    private static String readFirstLine(String path) {
        try (BufferedReader br = new BufferedReader(new FileReader(path))) {
            return br.readLine();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static double readMaxCpuThermalC() {
        double maxCpuC = 0.0;
        double maxAnyC = 0.0;
        File thermalDir = new File("/sys/class/thermal");
        File[] zones = thermalDir.listFiles();
        if (zones != null && zones.length > 0) {
            for (File z : zones) {
                if (z == null || !z.getName().startsWith("thermal_zone")) continue;
                String tempLine = readFirstLine(new File(z, "temp").getPath());
                if (tempLine == null) continue;
                double v = parseThermalTempC(tempLine);
                if (v < 20.0 || v > 115.0) continue;

                String type = readFirstLine(new File(z, "type").getPath());
                if (type != null) {
                    String tl = type.trim().toLowerCase(Locale.ROOT);
                    if (isExcludedThermalType(tl)) continue;
                    if (isCpuThermalType(tl)) {
                        if (v > maxCpuC) maxCpuC = v;
                        continue;
                    }
                }
                if (v > maxAnyC) maxAnyC = v;
            }
        } else {
            for (int i = 0; i < 40; i++) {
                String line = readFirstLine("/sys/class/thermal/thermal_zone" + i + "/temp");
                if (line == null) continue;
                double v = parseThermalTempC(line);
                if (v >= 20.0 && v <= 115.0 && v > maxAnyC) {
                    maxAnyC = v;
                }
            }
        }
        return maxCpuC > 0.0 ? maxCpuC : maxAnyC;
    }

    private static double parseThermalTempC(String raw) {
        try {
            double v = Double.parseDouble(raw.trim());
            if (v > 1000.0) v = v / 1000.0;
            else if (v > 200.0) v = v / 10.0;
            return v;
        } catch (Throwable ignored) {
            return -1.0;
        }
    }

    private static boolean isCpuThermalType(String tl) {
        return tl.contains("cpu") || tl.contains("soc") || tl.contains("tsens")
                || tl.contains("big") || tl.contains("little") || tl.contains("prime")
                || tl.contains("cluster") || tl.contains("core") || tl.contains("ap_therm")
                || tl.contains("exynos") || tl.contains("mtktscpu");
    }

    private static boolean isExcludedThermalType(String tl) {
        return tl.contains("batt") || tl.contains("bms") || tl.contains("chg")
                || tl.contains("usb") || tl.contains("skin") || tl.contains("quiet")
                || tl.contains("modem") || tl.contains("wifi") || tl.contains("wlan")
                || tl.contains("pa_therm") || tl.contains("camera") || tl.contains("flash");
    }

    private static String resolveLocalIpv4() {
        try {
            Enumeration<NetworkInterface> ifs = NetworkInterface.getNetworkInterfaces();
            while (ifs != null && ifs.hasMoreElements()) {
                NetworkInterface nif = ifs.nextElement();
                if (nif == null || !nif.isUp() || nif.isLoopback()) continue;
                Enumeration<InetAddress> addrs = nif.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (a instanceof Inet4Address && !a.isLoopbackAddress()) {
                        return a.getHostAddress();
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return "Offline";
    }

    private static String formatDuration(long totalSec) {
        long h = totalSec / 3600L;
        long m = (totalSec % 3600L) / 60L;
        long s = totalSec % 60L;
        if (h > 0) return h + "h " + m + "m";
        return m + "m " + s + "s";
    }
}
