package android.content;

import android.os.Parcelable;

public class Intent implements Parcelable {
    public static final String ACTION_BATTERY_CHANGED = "android.intent.action.BATTERY_CHANGED";
    public Intent() {}
    public Intent(String action) {}
    public Intent(Context packageContext, Class<?> cls) {}
    public String getAction() { return null; }
    public Intent setAction(String action) { return this; }
    public Intent putExtra(String name, int value) { return this; }
    public Intent putExtra(String name, String value) { return this; }
    public Intent putExtra(String name, Parcelable value) { return this; }
    public int getIntExtra(String name, int defaultValue) { return defaultValue; }
    public String getStringExtra(String name) { return null; }
    public <T extends Parcelable> T getParcelableExtra(String name) { return null; }
}
