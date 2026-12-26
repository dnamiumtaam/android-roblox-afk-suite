package com.astrix.bgkeeper;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.view.Window;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.json.JSONObject;

public final class MainActivity extends Activity {
    private static final int REQ_NOTIF_PERM = 2001;
    private static final int REQ_MEDIA_PROJECTION = 2002;

    private WebView webView;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        try {
            Window w = getWindow();
            if (w != null) {
                w.requestFeature(Window.FEATURE_NO_TITLE);
                w.setStatusBarColor(0xFF0B101B);
                w.setNavigationBarColor(0xFF0B101B);
            }
        } catch (Throwable ignored) {
        }

        requestNotificationPermissionIfNeeded();
        RobloxFrameBroker.ensureStarted();

        webView = new WebView(this);
        webView.setBackgroundColor(0xFF0B101B);
        WebSettings ws = webView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        webView.setWebViewClient(new WebViewClient());
        webView.setWebChromeClient(new WebChromeClient());
        webView.addJavascriptInterface(new JsBridge(), "AndroidBridge");
        setContentView(webView);
        webView.loadUrl("file:///android_asset/panel.html");
    }

    private void requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                if (checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                        != PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, REQ_NOTIF_PERM);
                }
            } catch (Throwable ignored) {
            }
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_MEDIA_PROJECTION) {
            if (resultCode == Activity.RESULT_OK && data != null) {
                Intent svc = new Intent(this, MonitorService.class);
                svc.setAction(MonitorService.ACTION_START);
                svc.putExtra("mp_code", resultCode);
                svc.putExtra("mp_data", data);
                startServiceCompat(svc);
                MonitorService.appendLog("Đã cấp quyền quay màn hình MediaProjection.");
            } else {
                MonitorService.appendLog("Đã huỷ cấp quyền quay màn hình.");
                toast("Bạn đã huỷ quyền chụp màn hình");
            }
        }
    }

    private void startServiceCompat(Intent svc) {
        if (Build.VERSION.SDK_INT >= 26) {
            startForegroundService(svc);
        } else {
            startService(svc);
        }
    }

    private void toast(final String msg) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                Toast.makeText(MainActivity.this, msg, Toast.LENGTH_SHORT).show();
            }
        });
    }

    private static volatile String lastDiagnosisReport = "";

    public final class JsBridge {

        @JavascriptInterface
        public String getInitState() {
            SharedPreferences p = PrefsHelper.getPrefs(MainActivity.this);
            DeviceInfoCollector.Snapshot snap = DeviceInfoCollector.collect(MainActivity.this, false);
            boolean lsposedOk = PrefsHelper.isLSPosedActive(MainActivity.this);

            return "{"
                    + "\"lsposedActive\":" + lsposedOk + ","
                    + "\"hookedTabs\":" + RobloxFrameBroker.getConnectedCount() + ","
                    + "\"serviceRunning\":" + MonitorService.isRunning() + ","
                    + "\"sentCount\":" + MonitorService.getSentCount() + ","
                    + "\"config\":{"
                    + "\"keepLifecycle\":" + p.getBoolean("keep_lifecycle", true) + ","
                    + "\"keepFocus\":" + p.getBoolean("keep_focus", true) + ","
                    + "\"keepWakeLock\":" + p.getBoolean("keep_wakelock", true) + ","
                    + "\"keepScreenOn\":" + p.getBoolean("keep_screen_on", false) + ","
                    + "\"targetFps\":" + p.getInt("target_fps", 12) + ","
                    + "\"botToken\":\"" + PrefsHelper.escapeJson(p.getString("bot_token", "")) + "\","
                    + "\"chatId\":\"" + PrefsHelper.escapeJson(p.getString("chat_id", "")) + "\","
                    + "\"deviceTag\":\"" + PrefsHelper.escapeJson(p.getString("device_tag", "")) + "\","
                    + "\"intervalSec\":" + p.getInt("interval_sec", 30) + ","
                    + "\"captureMode\":\"" + PrefsHelper.escapeJson(p.getString("capture_mode", "roblox_grid")) + "\","
                    + "\"imgScalePct\":" + p.getInt("img_scale_pct", 60) + ","
                    + "\"jpegQuality\":" + p.getInt("jpeg_quality", 75) + ","
                    + "\"includeDeviceInfo\":" + p.getBoolean("include_device_info", true) + ","
                    + "\"enableRemoteCmd\":" + p.getBoolean("enable_remote_cmd", true) + ","
                    + "\"autoFreeformHome\":" + p.getBoolean("auto_freeform_home", true) + ","
                    + "\"defaultPlaceUrl\":\"" + PrefsHelper.escapeJson(p.getString("default_place_url", "")) + "\""
                    + "},"
                    + "\"telemetry\":" + DeviceInfoCollector.toJson(snap) + ","
                    + "\"diagnosis\":\"" + PrefsHelper.escapeJson(lastDiagnosisReport) + "\","
                    + "\"logs\":" + MonitorService.getLogsJson()
                    + "}";
        }

        @JavascriptInterface
        public String pollLiveStatus() {
            DeviceInfoCollector.Snapshot snap = DeviceInfoCollector.collect(MainActivity.this, false);
            return "{"
                    + "\"lsposedActive\":" + PrefsHelper.isLSPosedActive(MainActivity.this) + ","
                    + "\"hookedTabs\":" + RobloxFrameBroker.getConnectedCount() + ","
                    + "\"serviceRunning\":" + MonitorService.isRunning() + ","
                    + "\"sentCount\":" + MonitorService.getSentCount() + ","
                    + "\"telemetry\":" + DeviceInfoCollector.toJson(snap) + ","
                    + "\"diagnosis\":\"" + PrefsHelper.escapeJson(lastDiagnosisReport) + "\","
                    + "\"logs\":" + MonitorService.getLogsJson()
                    + "}";
        }

        @JavascriptInterface
        public String saveAllConfig(
                boolean keepLifecycle,
                boolean keepFocus,
                boolean keepWakeLock,
                boolean keepScreenOn,
                int targetFps,
                String botToken,
                String chatId,
                String deviceTag,
                int intervalSec,
                String captureMode,
                int imgScalePct,
                int jpegQuality,
                boolean includeDeviceInfo,
                boolean enableRemoteCmd,
                boolean autoFreeformHome,
                String defaultPlaceUrl
        ) {
            int safeInterval = Math.max(5, Math.min(86400, intervalSec));
            int safeFps = Math.max(5, Math.min(120, targetFps));
            int safeScale = Math.max(25, Math.min(100, imgScalePct));
            int safeQual = Math.max(30, Math.min(95, jpegQuality));

            SharedPreferences p = PrefsHelper.getPrefs(MainActivity.this);
            p.edit()
                    .putBoolean("keep_lifecycle", keepLifecycle)
                    .putBoolean("keep_focus", keepFocus)
                    .putBoolean("keep_wakelock", keepWakeLock)
                    .putBoolean("keep_screen_on", keepScreenOn)
                    .putInt("target_fps", safeFps)
                    .putString("bot_token", botToken == null ? "" : botToken.trim())
                    .putString("chat_id", chatId == null ? "" : chatId.trim())
                    .putString("device_tag", deviceTag == null ? "" : deviceTag.trim())
                    .putInt("interval_sec", safeInterval)
                    .putString("capture_mode", captureMode == null ? "roblox_grid" : captureMode.trim())
                    .putInt("img_scale_pct", safeScale)
                    .putInt("jpeg_quality", safeQual)
                    .putBoolean("include_device_info", includeDeviceInfo)
                    .putBoolean("enable_remote_cmd", enableRemoteCmd)
                    .putBoolean("auto_freeform_home", autoFreeformHome)
                    .putString("default_place_url", defaultPlaceUrl == null ? "" : defaultPlaceUrl.trim())
                    .commit();

            MonitorService.appendLog("Đã lưu cấu hình thành công.");
            if (MonitorService.isRunning() && !"mediaprojection".equals(captureMode)) {
                Intent svc = new Intent(MainActivity.this, MonitorService.class);
                svc.setAction(MonitorService.ACTION_START);
                startServiceCompat(svc);
            }
            return "OK";
        }

        @JavascriptInterface
        public void startMonitor() {
            SharedPreferences p = PrefsHelper.getPrefs(MainActivity.this);
            String token = p.getString("bot_token", "");
            String chat = p.getString("chat_id", "");
            if (token.isEmpty() || chat.isEmpty()) {
                MonitorService.appendLog("Vui lòng nhập Bot Token và Chat ID trước khi bật.");
                toast("Chưa nhập Bot Token hoặc Chat ID!");
                return;
            }
            String mode = p.getString("capture_mode", "roblox_grid");
            if ("mediaprojection".equals(mode)) {
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            MediaProjectionManager mpm = (MediaProjectionManager)
                                    getSystemService(Context.MEDIA_PROJECTION_SERVICE);
                            if (mpm != null) {
                                startActivityForResult(mpm.createScreenCaptureIntent(), REQ_MEDIA_PROJECTION);
                            }
                        } catch (Throwable t) {
                            MonitorService.appendLog("Lỗi mở hộp thoại MediaProjection: " + t.getMessage());
                        }
                    }
                });
            } else {
                Intent svc = new Intent(MainActivity.this, MonitorService.class);
                svc.setAction(MonitorService.ACTION_START);
                startServiceCompat(svc);
            }
        }

        @JavascriptInterface
        public void stopMonitor() {
            Intent svc = new Intent(MainActivity.this, MonitorService.class);
            svc.setAction(MonitorService.ACTION_STOP);
            startService(svc);
        }

        @JavascriptInterface
        public void sendTestNow() {
            SharedPreferences p = PrefsHelper.getPrefs(MainActivity.this);
            if (p.getString("bot_token", "").isEmpty() || p.getString("chat_id", "").isEmpty()) {
                MonitorService.appendLog("Chưa nhập Bot Token hoặc Chat ID để gửi thử.");
                toast("Hãy nhập Bot Token & Chat ID rồi bấm Lưu trước!");
                return;
            }
            MonitorService.appendLog("Đang thực hiện chụp & gửi thử về Telegram...");
            Intent svc = new Intent(MainActivity.this, MonitorService.class);
            svc.setAction(MonitorService.ACTION_TEST_ONCE);
            startServiceCompat(svc);
        }

        @JavascriptInterface
        public void scanRootProcessesNow() {
            new Thread(new Runnable() {
                @Override
                public void run() {
                    DeviceInfoCollector.scanRunningRobloxWithRoot();
                    MonitorService.appendLog("Đã quét danh sách tiến trình Roblox qua Root.");
                }
            }).start();
        }

        @JavascriptInterface
        public String getInstalledTabsJson() {
            List<RobloxLauncher.RobloxApp> apps = RobloxLauncher.getSortedInstalledRobloxApps(MainActivity.this);
            StringBuilder sb = new StringBuilder("[");
            for (int i = 0; i < apps.size(); i++) {
                RobloxLauncher.RobloxApp a = apps.get(i);
                if (i > 0) sb.append(",");
                sb.append("{\"index\":").append(a.index)
                  .append(",\"pkg\":\"").append(PrefsHelper.escapeJson(a.packageName))
                  .append("\",\"label\":\"").append(PrefsHelper.escapeJson(a.label)).append("\"}");
            }
            sb.append("]");
            return sb.toString();
        }

        @JavascriptInterface
        public void launchTabsAction(final String action, final String targetSpec, final String placeOrPreset) {
            new Thread(new Runnable() {
                @Override
                public void run() {
                    MonitorService.appendLog("Đang thực thi lệnh: " + action + " (" + targetSpec + ")...");
                    RobloxLauncher.ActionResult res = RobloxLauncher.executeAction(
                            MainActivity.this, action, targetSpec, placeOrPreset);
                    if (res.ok) {
                        MonitorService.appendLog("OK: " + res.message);
                        toast(res.message);
                    } else {
                        MonitorService.appendLog("Lỗi: " + res.message);
                        toast("Lỗi: " + res.message);
                    }
                }
            }).start();
        }

        @JavascriptInterface
        public void runDiagnosisNow() {
            new Thread(new Runnable() {
                @Override
                public void run() {
                    StringBuilder rep = new StringBuilder();
                    boolean rootOk = false;
                    List<String> installedPkgs = new java.util.ArrayList<String>();
                    Set<String> runningPkgs = new HashSet<String>();

                    Process p = null;
                    try {
                        String cmd = "id; echo '---PKG---'; "
                                + "pm list packages 2>/dev/null | sed 's/^package://' | grep '^com\\.roblox\\.'; "
                                + "echo '---PROC---'; "
                                + "for d in /proc/[0-9]*; do [ -r \"$d/cmdline\" ] || continue; "
                                + "pk=$(tr '\\0' ' ' < \"$d/cmdline\" 2>/dev/null | awk '{print $1}'); "
                                + "case \"$pk\" in com.roblox.*) case \"$pk\" in *:*) continue;; esac; echo \"$pk\";; esac; done";
                        p = Runtime.getRuntime().exec(new String[]{"su", "-c", cmd});
                        int mode = 0;
                        try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                            String line;
                            while ((line = br.readLine()) != null) {
                                line = line.trim();
                                if (line.isEmpty()) continue;
                                if ("---PKG---".equals(line)) { mode = 1; continue; }
                                if ("---PROC---".equals(line)) { mode = 2; continue; }
                                if (mode == 0 && line.contains("uid=0")) rootOk = true;
                                else if (mode == 1) installedPkgs.add(line);
                                else if (mode == 2) runningPkgs.add(line);
                            }
                        }
                        p.waitFor();
                    } catch (Throwable ignored) {
                    } finally {
                        if (p != null) p.destroy();
                    }

                    rep.append(rootOk
                            ? "✅ [1] Quyền Root: Đã cấp (uid=0)\n"
                            : "❌ [1] Quyền Root: CHƯA CẤP! Hãy mở BakaSU / Magisk cấp quyền Superuser cho Roblox BG Keeper.\n");

                    boolean lspModuleOn = PrefsHelper.isLSPosedActive(MainActivity.this);
                    List<String> hookedList = RobloxFrameBroker.getConnectedPackages();
                    rep.append(lspModuleOn
                            ? "✅ [2] LSPosed Module: Đã kích hoạt\n"
                            : "⚠️ [2] LSPosed Module: Chưa bật trong LSPosed Manager!\n");

                    if (installedPkgs.isEmpty()) {
                        rep.append("   • Không tìm thấy bản com.roblox.* nào trên máy.\n");
                    } else {
                        Collections.sort(installedPkgs);
                        for (String pkg : installedPkgs) {
                            boolean isRun = runningPkgs.contains(pkg);
                            boolean isHook = hookedList.contains(pkg);
                            if (isRun && isHook) {
                                rep.append("   • 🟢 ").append(pkg).append(": Đang chạy & ĐÃ NẠP HOOK (PixelCopy GPU OK)\n");
                            } else if (isRun) {
                                rep.append("   • 🟡 ").append(pkg).append(": Đang chạy nhưng CHƯA NẠP HOOK (Hãy tích chọn package này trong LSPosed rồi đóng & mở lại game 1 lần)\n");
                            } else {
                                rep.append("   • ⚪ ").append(pkg).append(": Đang tắt\n");
                            }
                        }
                    }

                    if (rootOk) {
                        List<RobloxFrameBroker.WindowCropBox> boxes =
                                RobloxFrameBroker.queryLiveVisibleRobloxBoundsRoot(Collections.<String>emptySet());
                        if (boxes.isEmpty()) {
                            rep.append("ℹ️ [3] Cửa sổ hiển thị: Hiện không có cửa sổ Roblox nào đang mở trên màn hình.\n");
                        } else {
                            rep.append("✅ [3] Cửa sổ hiển thị trực tiếp (Live Crop): ").append(boxes.size()).append(" cửa sổ\n");
                            for (RobloxFrameBroker.WindowCropBox b : boxes) {
                                rep.append("   • ").append(b.pkg).append(" -> khung [")
                                   .append(b.left).append(",").append(b.top).append("][")
                                   .append(b.right).append(",").append(b.bottom).append("]\n");
                            }
                        }
                    }

                    SharedPreferences prefs = PrefsHelper.getPrefs(MainActivity.this);
                    String token = prefs.getString("bot_token", "").trim();
                    if (token.isEmpty()) {
                        rep.append("⚠️ [4] Telegram Bot: Chưa nhập Bot Token.");
                    } else {
                        TelegramSender.UpdatesResponse me = TelegramSender.checkBotMe(token);
                        if (me.httpCode == 200) {
                            String botUser = "";
                            try {
                                JSONObject res = new JSONObject(me.body).optJSONObject("result");
                                if (res != null) botUser = "@" + res.optString("username", "");
                            } catch (Throwable ignored) {}
                            rep.append("✅ [4] Telegram Bot Token hợp lệ (").append(botUser).append(")");
                            if (!MonitorService.isRunning()) {
                                TelegramSender.UpdatesResponse probe = TelegramSender.getUpdates(token, -1L, 0);
                                if (probe != null && probe.httpCode == 409) {
                                    rep.append("\n   ❌ CẢNH BÁO 409: Bot này đang bị một app khác ('System Update') chiếm nhận tin nhắn! Hãy tạo Bot mới ở @BotFather.");
                                }
                            }
                        } else {
                            rep.append("❌ [4] Telegram Bot lỗi (HTTP ").append(me.httpCode).append("): Kiểm tra lại Token.");
                        }
                    }

                    lastDiagnosisReport = rep.toString();
                    DeviceInfoCollector.scanRunningRobloxWithRoot();
                    MonitorService.appendLog("Đã hoàn tất kiểm tra hệ thống tự động.");
                }
            }).start();
        }

        @JavascriptInterface
        public void applyRootTweaksNow(final int fps) {
            new Thread(new Runnable() {
                @Override
                public void run() {
                    int safeFps = Math.max(5, Math.min(120, fps));
                    String script =
                            "/system/bin/device_config set_sync_disabled_for_tests persistent >/dev/null 2>&1; "
                            + "/system/bin/device_config put activity_manager max_phantom_processes 2147483647 >/dev/null 2>&1; "
                            + "/system/bin/device_config put activity_manager use_compaction false >/dev/null 2>&1; "
                            + "settings put global cached_apps_freezer disabled >/dev/null 2>&1; "
                            + "settings put global enable_freeform_support 1 >/dev/null 2>&1; "
                            + "settings put global force_resizable_activities 1 >/dev/null 2>&1; "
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
                            + "for pkg in $(pm list packages | sed 's/^package://' | grep '^com\\.roblox\\.'); do "
                            + "  dumpsys deviceidle whitelist +$pkg >/dev/null 2>&1; "
                            + "  cmd appops set $pkg RUN_IN_BACKGROUND allow >/dev/null 2>&1; "
                            + "  cmd appops set $pkg RUN_ANY_IN_BACKGROUND allow >/dev/null 2>&1; "
                            + "  cmd appops set $pkg WAKE_LOCK allow >/dev/null 2>&1; "
                            + "  if [ -d \"/data/data/$pkg\" ]; then "
                            + "    u=$(stat -c '%u' \"/data/data/$pkg\"); g=$(stat -c '%g' \"/data/data/$pkg\"); "
                            + "    for rel in files/ClientSettings files/exe/ClientSettings; do "
                            + "      mkdir -p \"/data/data/$pkg/$rel\"; "
                            + "      printf '%s\\n' \"$JSON\" > \"/data/data/$pkg/$rel/ClientAppSettings.json\"; "
                            + "      chmod 0644 \"/data/data/$pkg/$rel/ClientAppSettings.json\"; "
                            + "    done; "
                            + "    chown -R $u:$g \"/data/data/$pkg/files\" 2>/dev/null; "
                            + "    applied=$((applied+1)); "
                            + "  fi; "
                            + "done; "
                            + "locked=0; "
                            + "for d in /proc/[0-9]*; do "
                            + "  [ -r \"$d/cmdline\" ] || continue; "
                            + "  p=$(tr '\\0' ' ' < \"$d/cmdline\" 2>/dev/null | awk '{print $1}'); "
                            + "  case \"$p\" in com.roblox.*) echo -900 > \"$d/oom_score_adj\" 2>/dev/null; locked=$((locked+1));; esac; "
                            + "done; "
                            + "echo \"OK: Đã tối ưu $applied package (${" + "safeFps" + "} FPS) & khoá OOM -900 cho $locked tiến trình.\"";

                    // Fix shell message interpolation cleanly
                    script = script.replace("${safeFps}", String.valueOf(safeFps));

                    Process proc = null;
                    try {
                        proc = Runtime.getRuntime().exec(new String[]{"su", "-c", script});
                        String outLine = "";
                        try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream()))) {
                            String l;
                            while ((l = br.readLine()) != null) {
                                outLine = l;
                            }
                        }
                        int code = proc.waitFor();
                        DeviceInfoCollector.scanRunningRobloxWithRoot();
                        if (code == 0 && !outLine.isEmpty()) {
                            MonitorService.appendLog(outLine);
                            toast(outLine);
                        } else {
                            MonitorService.appendLog("Không lấy được quyền Root (mã " + code + "). Hãy cấp quyền Root cho Roblox BG Keeper trong BakaSU/Magisk.");
                            toast("Hãy cấp quyền Root cho app trong BakaSU/Magisk!");
                        }
                    } catch (Throwable t) {
                        MonitorService.appendLog("Lỗi gọi Root: " + t.getMessage());
                    } finally {
                        if (proc != null) proc.destroy();
                    }
                }
            }).start();
        }
    }
}
