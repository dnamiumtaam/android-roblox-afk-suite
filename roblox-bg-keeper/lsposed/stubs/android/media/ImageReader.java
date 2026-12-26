package android.media;

import android.view.Surface;

public class ImageReader implements AutoCloseable {
    public static ImageReader newInstance(int width, int height, int format, int maxImages) { return null; }
    public Surface getSurface() { return null; }
    public Image acquireLatestImage() { return null; }
    @Override public void close() {}
}
