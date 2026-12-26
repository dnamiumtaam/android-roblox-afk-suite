package android.app;

import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.Resources;
import android.os.IBinder;

public abstract class Service extends Context {
    public static final int START_STICKY = 1;
    public static final int START_NOT_STICKY = 2;

    public void onCreate() {}
    public int onStartCommand(Intent intent, int flags, int startId) { return START_STICKY; }
    public void onDestroy() {}
    public abstract IBinder onBind(Intent intent);
    public final void startForeground(int id, Notification notification) {}
    public final void startForeground(int id, Notification notification, int foregroundServiceType) {}
    public final void stopForeground(boolean removeNotification) {}
    public final void stopSelf() {}

    @Override public Context getApplicationContext() { return null; }
    @Override public Object getSystemService(String name) { return null; }
    @Override public String getPackageName() { return null; }
    @Override public SharedPreferences getSharedPreferences(String name, int mode) { return null; }
    @Override public Intent registerReceiver(BroadcastReceiver receiver, IntentFilter filter) { return null; }
    @Override public ComponentName startService(Intent service) { return null; }
    @Override public ComponentName startForegroundService(Intent service) { return null; }
    @Override public boolean stopService(Intent name) { return false; }
    @Override public int checkSelfPermission(String permission) { return 0; }
    @Override public PackageManager getPackageManager() { return null; }
    @Override public Resources getResources() { return null; }
}
