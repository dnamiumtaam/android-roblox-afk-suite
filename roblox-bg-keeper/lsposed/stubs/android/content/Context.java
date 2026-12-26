package android.content;

import android.content.pm.PackageManager;
import android.content.res.Resources;

public abstract class Context {
    public static final int MODE_PRIVATE = 0;
    public static final String POWER_SERVICE = "power";
    public static final String ACTIVITY_SERVICE = "activity";
    public static final String NOTIFICATION_SERVICE = "notification";
    public static final String MEDIA_PROJECTION_SERVICE = "media_projection";
    public static final String WINDOW_SERVICE = "window";

    public abstract Context getApplicationContext();
    public abstract Object getSystemService(String name);
    public abstract String getPackageName();
    public abstract SharedPreferences getSharedPreferences(String name, int mode);
    public abstract Intent registerReceiver(BroadcastReceiver receiver, IntentFilter filter);
    public abstract ComponentName startService(Intent service);
    public abstract ComponentName startForegroundService(Intent service);
    public abstract boolean stopService(Intent name);
    public abstract int checkSelfPermission(String permission);
    public abstract PackageManager getPackageManager();
    public abstract Resources getResources();
}
