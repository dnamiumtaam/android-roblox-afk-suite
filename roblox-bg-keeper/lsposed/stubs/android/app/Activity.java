package android.app;

import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.Resources;
import android.os.Bundle;
import android.view.View;
import android.view.Window;

public class Activity extends Context {
    public static final int RESULT_OK = -1;
    boolean mCalled;

    protected void onCreate(Bundle savedInstanceState) {}
    protected void onDestroy() {}
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {}
    public final void requestPermissions(String[] permissions, int requestCode) {}
    public void startActivityForResult(Intent intent, int requestCode) {}
    public void setContentView(View view) {}
    public Window getWindow() { return null; }
    public boolean isFinishing() { return false; }
    public final void runOnUiThread(Runnable action) {}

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
