package android.app;

import android.os.Parcelable;

public class ActivityManager {
    public static class MemoryInfo implements Parcelable {
        public long availMem;
        public long totalMem;
        public boolean lowMemory;
    }
    public void getMemoryInfo(MemoryInfo outInfo) {}
}
