package com.astrix.bgkeeper;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;

public final class BootUpdateReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) return;
        String action = intent.getAction();
        if (!"android.intent.action.MY_PACKAGE_REPLACED".equals(action)
                && !"android.intent.action.BOOT_COMPLETED".equals(action)) {
            return;
        }
        try {
            SharedPreferences prefs = PrefsHelper.getPrefs(context);
            boolean wanted = prefs.getBoolean("service_wanted", false);
            String token = prefs.getString("bot_token", "");
            String chat = prefs.getString("chat_id", "");
            String mode = prefs.getString("capture_mode", "roblox_grid");

            if (wanted && !token.isEmpty() && !chat.isEmpty() && !"mediaprojection".equals(mode)) {
                Intent svc = new Intent(context, MonitorService.class);
                svc.setAction(MonitorService.ACTION_START);
                if (Build.VERSION.SDK_INT >= 26) {
                    context.startForegroundService(svc);
                } else {
                    context.startService(svc);
                }
                MonitorService.appendLog("Tự động khôi phục dịch vụ nền sau khi cập nhật / khởi động máy.");
            }
        } catch (Throwable ignored) {
        }
    }
}
