package android.hardware.display;

public final class VirtualDisplay {
    public static abstract class Callback {
        public void onPaused() {}
        public void onResumed() {}
        public void onStopped() {}
    }
    public void release() {}
}
