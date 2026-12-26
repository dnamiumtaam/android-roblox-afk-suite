package android.view;

import android.graphics.Bitmap;
import android.os.Handler;

public final class PixelCopy {
    public static final int SUCCESS = 0;
    public interface OnPixelCopyFinishedListener {
        void onPixelCopyFinished(int copyResult);
    }
    public static void request(Surface source, Bitmap dest, OnPixelCopyFinishedListener listener, Handler listenerThread) {}
    public static void request(SurfaceView source, Bitmap dest, OnPixelCopyFinishedListener listener, Handler listenerThread) {}
    public static void request(Window source, Bitmap dest, OnPixelCopyFinishedListener listener, Handler listenerThread) {}
}
