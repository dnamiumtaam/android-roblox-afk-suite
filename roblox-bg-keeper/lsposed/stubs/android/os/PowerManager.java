package android.os;

public final class PowerManager {
    public static final int PARTIAL_WAKE_LOCK = 1;
    public final class WakeLock {
        public void setReferenceCounted(boolean value) {}
        public void acquire() {}
        public void release() {}
        public boolean isHeld() { return false; }
    }
    public WakeLock newWakeLock(int levelAndFlags, String tag) { return null; }
}
