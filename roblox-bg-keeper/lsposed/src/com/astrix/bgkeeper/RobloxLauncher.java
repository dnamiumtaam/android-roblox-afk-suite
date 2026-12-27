package com.astrix.bgkeeper;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class RobloxLauncher {
    public static final String BLOX_FRUITS_PLACE_ID = "2753915549";
    public static final String BLOX_FRUITS_SEA2_ID = "4442272183";
    public static final String BLOX_FRUITS_SEA3_ID = "7449423635";

    private static final Pattern TRAILING_NUM = Pattern.compile("(\\d+)$");

    private RobloxLauncher() {}

    public static final class RobloxApp {
        public final int index;
        public final String packageName;
        public final String label;

        public RobloxApp(int index, String packageName, String label) {
            this.index = index;
            this.packageName = packageName;
            this.label = label;
        }
    }

    public static final class ActionResult {
        public final boolean ok;
        public final String message;
        public final List<RobloxApp> targets;
        public final String deepLinkUri;
        public final int exitCode;
        public final boolean freeformApplied;

        public ActionResult(boolean ok, String message, List<RobloxApp> targets, String deepLinkUri, int exitCode, boolean freeformApplied) {
            this.ok = ok;
            this.message = message;
            this.targets = targets;
            this.deepLinkUri = deepLinkUri;
            this.exitCode = exitCode;
            this.freeformApplied = freeformApplied;
        }
    }

    public static List<RobloxApp> getSortedInstalledRobloxApps(Context ctx) {
        Map<String, String> pkgLabels = new HashMap<String, String>();
        List<String> pkgs = new ArrayList<String>();

        try {
            PackageManager pm = ctx.getPackageManager();
            List<PackageInfo> installed = pm.getInstalledPackages(0);
            if (installed != null) {
                for (PackageInfo pi : installed) {
                    if (pi != null && pi.packageName != null
                            && pi.packageName.matches("^com\\.roblox\\.[a-zA-Z0-9._]+$")) {
                        pkgs.add(pi.packageName);
                        String lbl = null;
                        try {
                            if (pi.applicationInfo != null) {
                                CharSequence cs = pi.applicationInfo.loadLabel(pm);
                                if (cs != null && cs.length() > 0) {
                                    lbl = cs.toString().trim();
                                }
                            }
                        } catch (Throwable ignored) {}
                        if (lbl == null || lbl.isEmpty()) {
                            lbl = inferFriendlyLabel(pi.packageName);
                        }
                        pkgLabels.put(pi.packageName, lbl);
                    }
                }
            }
        } catch (Throwable ignored) {}

        if (pkgs.isEmpty()) {
            try {
                RootShell.ExecResult res = RootShell.execText(
                        "pm list packages 2>/dev/null | sed 's/^package://' | grep '^com\\.roblox\\.'", 10L);
                if (!res.timedOut && !res.output.isEmpty()) {
                    for (String rawLine : res.output.split("\\r?\\n")) {
                        String line = rawLine.trim();
                        if (line.matches("^com\\.roblox\\.[a-zA-Z0-9._]+$") && !pkgLabels.containsKey(line)) {
                            pkgs.add(line);
                            pkgLabels.put(line, inferFriendlyLabel(line));
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }

        Collections.sort(pkgs, new Comparator<String>() {
            @Override
            public int compare(String a, String b) {
                int ra = packageSortRank(a);
                int rb = packageSortRank(b);
                if (ra != rb) return Integer.compare(ra, rb);
                return a.compareTo(b);
            }
        });

        List<RobloxApp> out = new ArrayList<RobloxApp>(pkgs.size());
        for (int i = 0; i < pkgs.size(); i++) {
            String pkg = pkgs.get(i);
            String lbl = pkgLabels.get(pkg);
            if (lbl == null || lbl.isEmpty()) lbl = inferFriendlyLabel(pkg);
            out.add(new RobloxApp(i + 1, pkg, lbl));
        }
        return out;
    }

    private static int packageSortRank(String pkg) {
        if ("com.roblox.client".equals(pkg)) return 1;
        if ("com.roblox.client.vnggames".equals(pkg)) return 1000;
        Matcher m = TRAILING_NUM.matcher(pkg);
        if (m.find()) {
            try {
                int n = Integer.parseInt(m.group(1));
                if (n >= 1 && n < 900) {
                    return n == 1 ? 2 : n;
                }
            } catch (Throwable ignored) {}
        }
        return 500;
    }

    public static String inferFriendlyLabel(String pkg) {
        if ("com.roblox.client".equals(pkg)) return "Roblox";
        if ("com.roblox.client.vnggames".equals(pkg)) return "Roblox VN";
        Matcher m = TRAILING_NUM.matcher(pkg);
        if (m.find()) {
            return "Roblox " + m.group(1);
        }
        return pkg;
    }

    public static String resolvePlaceOrPreset(String raw, String fallbackDefault) {
        String v = raw == null ? "" : raw.trim();
        if (v.isEmpty()) {
            v = fallbackDefault == null ? "" : fallbackDefault.trim();
        }
        if (v.isEmpty()) return null;

        String low = v.toLowerCase(Locale.ROOT);
        if ("bf".equals(low) || "bloxfruits".equals(low) || "bloxfruit".equals(low)
                || "bf1".equals(low) || "sea1".equals(low) || "s1".equals(low)) {
            return sanitizeDeepLinkUri(BLOX_FRUITS_PLACE_ID);
        }
        if ("bf2".equals(low) || "sea2".equals(low) || "s2".equals(low)) {
            return sanitizeDeepLinkUri(BLOX_FRUITS_SEA2_ID);
        }
        if ("bf3".equals(low) || "sea3".equals(low) || "s3".equals(low)) {
            return sanitizeDeepLinkUri(BLOX_FRUITS_SEA3_ID);
        }
        if ("vip".equals(low) || "default".equals(low)) {
            String defUri = sanitizeDeepLinkUri(fallbackDefault);
            return defUri != null ? defUri : sanitizeDeepLinkUri(BLOX_FRUITS_PLACE_ID);
        }
        return sanitizeDeepLinkUri(v);
    }

    public static String sanitizeDeepLinkUri(String rawPlaceOrUrl) {
        if (rawPlaceOrUrl == null) return null;
        String v = rawPlaceOrUrl.trim();
        if (v.isEmpty()) return null;
        if (v.matches("^[0-9]{5,20}$")) {
            return "roblox://experiences/start?placeId=" + v;
        }
        if (v.matches("^https://(www\\.|ro\\.)?roblox\\.com/[a-zA-Z0-9/?=&._%-]+$")
                || v.matches("^roblox://[a-zA-Z0-9/?=&._%-]+$")) {
            return v;
        }
        return null;
    }

    public static String describeTargetGame(String deepLinkUri) {
        if (deepLinkUri == null || deepLinkUri.isEmpty()) return "Màn hình chính Roblox";
        if (deepLinkUri.contains(BLOX_FRUITS_PLACE_ID)) return "Blox Fruits (Chính / Sea 1 — 2753915549)";
        if (deepLinkUri.contains(BLOX_FRUITS_SEA2_ID)) return "Blox Fruits (Sea 2 — 4442272183)";
        if (deepLinkUri.contains(BLOX_FRUITS_SEA3_ID)) return "Blox Fruits (Sea 3 — 7449423635)";
        return deepLinkUri;
    }

    public static List<RobloxApp> resolveTargets(List<RobloxApp> installed, String targetSpec) {
        List<RobloxApp> targets = new ArrayList<RobloxApp>();
        if (installed == null || installed.isEmpty()) return targets;

        String spec = targetSpec == null ? "all" : targetSpec.trim().toLowerCase(Locale.ROOT);
        if (spec.isEmpty() || "all".equals(spec) || "tatca".equals(spec) || "alltabs".equals(spec)) {
            targets.addAll(installed);
            return targets;
        }

        for (RobloxApp app : installed) {
            if (app.packageName.equalsIgnoreCase(spec)) {
                targets.add(app);
                return targets;
            }
        }

        LinkedHashSet<Integer> wantedIdx = new LinkedHashSet<Integer>();
        String[] tokens = spec.split("[,\\s]+");
        for (String tok : tokens) {
            tok = tok.trim();
            if (tok.isEmpty()) continue;
            if (tok.matches("^[0-9]+-[0-9]+$")) {
                String[] bounds = tok.split("-");
                try {
                    int a = Integer.parseInt(bounds[0]);
                    int b = Integer.parseInt(bounds[1]);
                    int lo = Math.min(a, b);
                    int hi = Math.max(a, b);
                    for (int k = lo; k <= hi; k++) {
                        wantedIdx.add(k);
                    }
                } catch (Throwable ignored) {}
            } else if (tok.matches("^[0-9]+$")) {
                try {
                    wantedIdx.add(Integer.parseInt(tok));
                } catch (Throwable ignored) {}
            } else {
                return new ArrayList<RobloxApp>();
            }
        }

        for (Integer idx : wantedIdx) {
            if (idx >= 1 && idx <= installed.size()) {
                targets.add(installed.get(idx - 1));
            }
        }
        return targets;
    }

    private static int[] queryDisplayDimensionsRoot() {
        int w = 1080;
        int h = 2400;
        try {
            RootShell.ExecResult res = RootShell.execText("wm size 2>/dev/null", 8L);
            if (!res.timedOut && !res.output.isEmpty()) {
                int physW = 0, physH = 0, overW = 0, overH = 0;
                for (String line : res.output.split("\\r?\\n")) {
                    Matcher m = Pattern.compile("(\\d+)x(\\d+)").matcher(line);
                    if (m.find()) {
                        int cw = Integer.parseInt(m.group(1));
                        int ch = Integer.parseInt(m.group(2));
                        if (line.toLowerCase(Locale.ROOT).contains("override")) {
                            overW = cw;
                            overH = ch;
                        } else if (line.toLowerCase(Locale.ROOT).contains("physical")) {
                            physW = cw;
                            physH = ch;
                        }
                    }
                }
                if (overW > 300 && overH > 300) {
                    w = overW;
                    h = overH;
                } else if (physW > 300 && physH > 300) {
                    w = physW;
                    h = physH;
                }
            }
        } catch (Throwable ignored) {
        }
        return new int[]{w, h};
    }

    /**
     * Computes grid rectangle [left, top, right, bottom] for freeform slots.
     * Uses a 2x2 layout for <= 4 instances, and expands rows dynamically (up to 10 slots)
     * when running with HyperFreeform so extra instances do not overlap slot #1.
     */
    private static int[] computeSlotBounds(int slotIndex, int totalInstalled, int screenW, int screenH) {
        int totalSlots = Math.max(4, Math.min(10, totalInstalled));
        int cols = 2;
        int rows = Math.max(2, (totalSlots + cols - 1) / cols);
        int slot = ((slotIndex % (cols * rows)) + (cols * rows)) % (cols * rows);

        int padX = Math.max(16, screenW / 54);
        int gapX = Math.max(16, screenW / 54);
        int topY = Math.max(160, (screenH * 9) / 100);
        int botY = Math.min(screenH - 120, (screenH * 91) / 100);
        int gapY = Math.max(16, screenH / 90);

        int col = slot % cols;
        int row = slot / cols;

        int usableW = screenW - (2 * padX) - ((cols - 1) * gapX);
        int cellW = Math.max(200, usableW / cols);
        int usableH = (botY - topY) - ((rows - 1) * gapY);
        int cellH = Math.max(200, usableH / rows);

        int left = padX + col * (cellW + gapX);
        int right = (col == cols - 1) ? (screenW - padX) : (left + cellW);
        int top = topY + row * (cellH + gapY);
        int bottom = (row == rows - 1) ? botY : (top + cellH);
        return new int[]{left, top, right, bottom};
    }

    public static ActionResult executeAction(Context ctx, String action, String targetSpec, String customPlaceOrPreset) {
        List<RobloxApp> installed = getSortedInstalledRobloxApps(ctx);
        if (installed.isEmpty()) {
            return new ActionResult(false, "Không tìm thấy bản Roblox nào trên máy.",
                    Collections.<RobloxApp>emptyList(), null, -1, false);
        }

        List<RobloxApp> targets = resolveTargets(installed, targetSpec);
        if (targets.isEmpty()) {
            return new ActionResult(false,
                    "Không tìm thấy tab '" + targetSpec + "' (máy có " + installed.size() + " bản: 1.." + installed.size() + ").",
                    Collections.<RobloxApp>emptyList(), null, -1, false);
        }

        SharedPreferences prefs = PrefsHelper.getPrefs(ctx);
        boolean autoFreeform = prefs.getBoolean("auto_freeform_home", true);
        boolean useFreeform = "float".equals(action) || (!"stop".equals(action) && autoFreeform);

        String defaultPlace = prefs.getString("default_place_url", "");
        String deepLinkUri = null;
        if (!"stop".equals(action) && !"float".equals(action)) {
            if (customPlaceOrPreset != null && !customPlaceOrPreset.trim().isEmpty()) {
                deepLinkUri = resolvePlaceOrPreset(customPlaceOrPreset, defaultPlace);
            } else {
                deepLinkUri = sanitizeDeepLinkUri(defaultPlace);
            }
        }

        int[] dims = useFreeform ? queryDisplayDimensionsRoot() : new int[]{1080, 2400};
        StringBuilder cmd = new StringBuilder();

        if (useFreeform) {
            cmd.append("settings put global enable_freeform_support 1 >/dev/null 2>&1; ");
            cmd.append("settings put global force_resizable_activities 1 >/dev/null 2>&1; ");
            cmd.append("am start -a android.intent.action.MAIN -c android.intent.category.HOME >/dev/null 2>&1; ");
            cmd.append("sleep 1; ");
        }

        for (int i = 0; i < targets.size(); i++) {
            RobloxApp app = targets.get(i);
            String pkg = app.packageName;
            int[] rect = computeSlotBounds(app.index - 1, installed.size(), dims[0], dims[1]);

            if ("stop".equals(action)) {
                cmd.append("am force-stop '").append(pkg).append("' >/dev/null 2>&1; ");
            } else if ("float".equals(action)) {
                // Re-open / move existing Roblox task onto Home as freeform floating window and snap to grid
                appendFreeformBringToFrontAndTile(cmd, pkg, rect);
                if (i < targets.size() - 1) cmd.append("sleep 1; ");
            } else if ("restart".equals(action)) {
                cmd.append("am force-stop '").append(pkg).append("' >/dev/null 2>&1; sleep 1; ");
                appendLaunchCommand(cmd, pkg, deepLinkUri, useFreeform);
                if (useFreeform) {
                    appendResizeTaskToSlot(cmd, pkg, rect);
                }
                if (i < targets.size() - 1) cmd.append(useFreeform ? "sleep 3; " : "sleep 5; ");
            } else {
                appendLaunchCommand(cmd, pkg, deepLinkUri, useFreeform);
                if (useFreeform) {
                    appendResizeTaskToSlot(cmd, pkg, rect);
                }
                if (i < targets.size() - 1) cmd.append(useFreeform ? "sleep 3; " : "sleep 5; ");
            }
        }

        if (!"stop".equals(action)) {
            cmd.append("sleep 2; for d in /proc/[0-9]*; do [ -r \"$d/cmdline\" ] || continue; "
                    + "p=$(tr '\\0' ' ' < \"$d/cmdline\" 2>/dev/null | awk '{print $1}'); "
                    + "case \"$p\" in com.roblox.*) "
                    + "echo -900 > \"$d/oom_score_adj\" 2>/dev/null; "
                    + "uid=$(stat -c '%u' \"$d\" 2>/dev/null); pid=${d#/proc/}; "
                    + "if [ -n \"$uid\" ]; then "
                    + "[ -w \"/sys/fs/cgroup/uid_${uid}/pid_${pid}/cgroup.freeze\" ] && echo 0 > \"/sys/fs/cgroup/uid_${uid}/pid_${pid}/cgroup.freeze\" 2>/dev/null; "
                    + "[ -w \"/sys/fs/cgroup/uid_${uid}/cgroup.freeze\" ] && echo 0 > \"/sys/fs/cgroup/uid_${uid}/cgroup.freeze\" 2>/dev/null; "
                    + "fi;; esac; done; true");
        } else {
            cmd.append("true");
        }

        long timeoutSec = Math.max(25L, targets.size() * 12L + 15L);
        RootShell.ExecResult res = RootShell.execText(cmd.toString(), timeoutSec);
        DeviceInfoCollector.scanRunningRobloxWithRoot();
        if (!res.timedOut && res.exitCode == 0) {
            String verb;
            if ("stop".equals(action)) {
                verb = "Đã tắt";
            } else if ("float".equals(action)) {
                verb = "Đã thu nhỏ & xếp cửa sổ nổi trên Home cho";
            } else if ("restart".equals(action)) {
                verb = "Đã khởi động lại";
            } else {
                verb = "Đã mở";
            }
            StringBuilder summary = new StringBuilder();
            summary.append(verb).append(" ").append(targets.size()).append(" bản Roblox");
            if (deepLinkUri != null) {
                summary.append(" → ").append(describeTargetGame(deepLinkUri));
            }
            if (useFreeform && !"float".equals(action)) {
                summary.append(" (cửa sổ nổi trên Home)");
            }
            return new ActionResult(true, summary.toString(), targets, deepLinkUri, 0, useFreeform);
        }
        String errMsg = res.timedOut
                ? "Lệnh Root quá thời gian chờ (" + timeoutSec + "s). Kiểm tra lại quyền Superuser."
                : ("Lệnh Root thất bại (mã " + res.exitCode + "). Kiểm tra quyền Superuser của Roblox BG Keeper.");
        return new ActionResult(false, errMsg, targets, deepLinkUri, res.exitCode, useFreeform);
    }

    public static void appendLaunchCommand(StringBuilder cmd, String pkg, String deepLinkUri, boolean freeform) {
        String wf = freeform ? "--windowingMode 5 " : "";
        if (deepLinkUri != null && !deepLinkUri.isEmpty()) {
            cmd.append("(am start ").append(wf)
               .append("-a android.intent.action.VIEW -d '")
               .append(deepLinkUri)
               .append("' -n '")
               .append(pkg)
               .append("/com.roblox.client.ActivityProtocolLaunch' >/dev/null 2>&1 || ")
               .append("am start ").append(wf)
               .append("-a android.intent.action.VIEW -d '")
               .append(deepLinkUri)
               .append("' -p '")
               .append(pkg)
               .append("' >/dev/null 2>&1); ");
        } else if (freeform) {
            cmd.append("cmp=$(cmd package resolve-activity --brief '").append(pkg)
               .append("' 2>/dev/null | tail -n 1); ");
            cmd.append("(if [ -n \"$cmp\" ] && echo \"$cmp\" | grep -q '/'; then ")
               .append("am start --windowingMode 5 -n \"$cmp\" >/dev/null 2>&1; else false; fi || ")
               .append("am start --windowingMode 5 -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n '")
               .append(pkg)
               .append("/com.roblox.client.startup.LauncherAliasMain' >/dev/null 2>&1 || ")
               .append("am start --windowingMode 5 -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -p '")
               .append(pkg)
               .append("' >/dev/null 2>&1); ");
        } else {
            cmd.append("monkey -p '").append(pkg).append("' -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1; ");
        }
    }

    private static void appendResizeTaskToSlot(StringBuilder cmd, String pkg, int[] rect) {
        String escapedPkg = pkg.replace(".", "\\.");
        cmd.append("sleep 2; ");
        // Support both Android 12-16 `dumpsys activity activities` (Task{... #123 ...}) and legacy `am stack list` (taskId=123)
        cmd.append("tid=$(dumpsys activity activities 2>/dev/null | grep 'Task{' | grep -E '([:/ ]|^)")
           .append(escapedPkg)
           .append("([^a-zA-Z0-9._]|$)' | sed -n 's/.* #\\([0-9][0-9]*\\)[^0-9].*/\\1/p' | head -n 1); ");
        cmd.append("if [ -z \"$tid\" ]; then tid=$(am stack list 2>/dev/null | grep '").append(pkg)
           .append("/' | sed -n 's/.*taskId=\\([0-9][0-9]*\\).*/\\1/p' | head -n 1); fi; ");
        cmd.append("if [ -n \"$tid\" ]; then ")
           .append("am task resizeable \"$tid\" 2 >/dev/null 2>&1; ")
           .append("am task resize \"$tid\" ")
           .append(rect[0]).append(" ").append(rect[1]).append(" ")
           .append(rect[2]).append(" ").append(rect[3])
           .append(" >/dev/null 2>&1; fi; ");
    }

    private static void appendFreeformBringToFrontAndTile(StringBuilder cmd, String pkg, int[] rect) {
        cmd.append("cmp=$(cmd package resolve-activity --brief '").append(pkg)
           .append("' 2>/dev/null | tail -n 1); ");
        cmd.append("(am start --windowingMode 5 --activity-reorder-to-front -n '")
           .append(pkg)
           .append("/com.roblox.client.ActivityNativeMain' >/dev/null 2>&1 || ")
           .append("( [ -n \"$cmp\" ] && echo \"$cmp\" | grep -q '/' && am start --windowingMode 5 --activity-reorder-to-front -n \"$cmp\" >/dev/null 2>&1 ) || ")
           .append("am start --windowingMode 5 -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n '")
           .append(pkg)
           .append("/com.roblox.client.startup.LauncherAliasMain' >/dev/null 2>&1); ");
        appendResizeTaskToSlot(cmd, pkg, rect);
    }
}
