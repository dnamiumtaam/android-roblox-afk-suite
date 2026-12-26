package com.astrix.bgkeeper;

import android.content.Context;
import android.content.SharedPreferences;

public final class PrefsHelper {
    public static final String PREF_NAME = "bgkeeper_prefs";
    private static final int MODE_WORLD_READABLE = 1;

    private PrefsHelper() {}

    @SuppressWarnings("deprecation")
    public static SharedPreferences getPrefs(Context ctx) {
        try {
            return ctx.getSharedPreferences(PREF_NAME, MODE_WORLD_READABLE);
        } catch (Throwable ignored) {
            return ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        }
    }

    @SuppressWarnings("deprecation")
    public static boolean isLSPosedActive(Context ctx) {
        try {
            ctx.getSharedPreferences(PREF_NAME, MODE_WORLD_READABLE);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static String escapeJson(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) {
                        sb.append(' ');
                    } else {
                        sb.append(c);
                    }
            }
        }
        return sb.toString();
    }

    public static String escapeHtml(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;");
    }
}
