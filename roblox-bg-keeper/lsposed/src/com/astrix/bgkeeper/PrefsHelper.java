package com.astrix.bgkeeper;

import android.content.Context;
import android.content.SharedPreferences;

import java.security.SecureRandom;

public final class PrefsHelper {
    public static final String PREF_NAME = "bgkeeper_prefs";
    public static final String PRIVATE_PREF_NAME = "bgkeeper_private_prefs";
    public static final String KEY_BROKER_TOKEN = "broker_token";
    private static final int MODE_WORLD_READABLE = 1;

    private static final String[] PRIVATE_STRING_KEYS = new String[]{
            "bot_token", "chat_id", "device_tag", "capture_mode", "default_place_url"
    };
    private static final String[] PRIVATE_INT_KEYS = new String[]{
            "target_fps", "interval_sec", "img_scale_pct", "jpeg_quality"
    };
    private static final String[] PRIVATE_BOOL_KEYS = new String[]{
            "include_device_info", "enable_remote_cmd", "auto_freeform_home", "service_wanted"
    };

    private static volatile boolean migratedPrivate = false;

    private PrefsHelper() {}

    /**
     * World-readable preferences (via LSPosed xposedsharedprefs) used ONLY for
     * non-sensitive Xposed hook flags and internal loopback broker handshake token.
     */
    @SuppressWarnings("deprecation")
    public static SharedPreferences getXposedPrefs(Context ctx) {
        try {
            return ctx.getSharedPreferences(PREF_NAME, MODE_WORLD_READABLE);
        } catch (Throwable ignored) {
            return ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        }
    }

    /**
     * Strictly MODE_PRIVATE preferences for sensitive app config (bot_token, chat_id, etc.).
     * Automatically migrates and scrubs legacy keys from the world-readable Xposed prefs file.
     */
    public static SharedPreferences getPrivatePrefs(Context ctx) {
        SharedPreferences priv = ctx.getSharedPreferences(PRIVATE_PREF_NAME, Context.MODE_PRIVATE);
        if (!migratedPrivate) {
            synchronized (PrefsHelper.class) {
                if (!migratedPrivate) {
                    migrateSensitiveKeysIfNeeded(ctx, priv);
                    migratedPrivate = true;
                }
            }
        }
        return priv;
    }

    private static void migrateSensitiveKeysIfNeeded(Context ctx, SharedPreferences priv) {
        try {
            SharedPreferences legacy = getXposedPrefs(ctx);
            boolean hasAnyLegacy = false;
            for (String k : PRIVATE_STRING_KEYS) {
                if (legacy.contains(k)) { hasAnyLegacy = true; break; }
            }
            if (!hasAnyLegacy) {
                for (String k : PRIVATE_INT_KEYS) {
                    if (legacy.contains(k)) { hasAnyLegacy = true; break; }
                }
            }
            if (!hasAnyLegacy) {
                for (String k : PRIVATE_BOOL_KEYS) {
                    if (legacy.contains(k)) { hasAnyLegacy = true; break; }
                }
            }
            if (!hasAnyLegacy) {
                return;
            }

            SharedPreferences.Editor privEd = priv.edit();
            SharedPreferences.Editor legEd = legacy.edit();
            boolean changedPriv = false;

            for (String k : PRIVATE_STRING_KEYS) {
                if (legacy.contains(k)) {
                    if (!priv.contains(k)) {
                        privEd.putString(k, legacy.getString(k, ""));
                        changedPriv = true;
                    }
                    legEd.remove(k);
                }
            }
            for (String k : PRIVATE_INT_KEYS) {
                if (legacy.contains(k)) {
                    if (!priv.contains(k)) {
                        privEd.putInt(k, legacy.getInt(k, 0));
                        changedPriv = true;
                    }
                    legEd.remove(k);
                }
            }
            for (String k : PRIVATE_BOOL_KEYS) {
                if (legacy.contains(k)) {
                    if (!priv.contains(k)) {
                        privEd.putBoolean(k, legacy.getBoolean(k, false));
                        changedPriv = true;
                    }
                    legEd.remove(k);
                }
            }

            if (changedPriv) {
                privEd.commit();
            }
            legEd.commit();
        } catch (Throwable ignored) {
        }
    }

    public static synchronized String ensureBrokerToken(Context ctx) {
        SharedPreferences xp = getXposedPrefs(ctx);
        String tok = xp.getString(KEY_BROKER_TOKEN, "");
        if (tok != null && tok.length() >= 24) {
            return tok;
        }
        byte[] rnd = new byte[16];
        new SecureRandom().nextBytes(rnd);
        StringBuilder sb = new StringBuilder(32);
        for (byte b : rnd) {
            int v = b & 0xFF;
            if (v < 16) sb.append('0');
            sb.append(Integer.toHexString(v));
        }
        tok = sb.toString();
        xp.edit().putString(KEY_BROKER_TOKEN, tok).commit();
        return tok;
    }

    /**
     * Backward-compatible alias returning private app preferences.
     */
    public static SharedPreferences getPrefs(Context ctx) {
        return getPrivatePrefs(ctx);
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
