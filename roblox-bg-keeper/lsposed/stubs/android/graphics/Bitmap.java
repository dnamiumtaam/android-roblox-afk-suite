package android.graphics;

import java.io.OutputStream;
import java.nio.Buffer;

public final class Bitmap {
    public enum Config {
        ALPHA_8, RGB_565, ARGB_4444, ARGB_8888
    }
    public enum CompressFormat {
        JPEG, PNG, WEBP
    }
    public static Bitmap createBitmap(int width, int height, Config config) { return null; }
    public static Bitmap createBitmap(Bitmap source, int x, int y, int width, int height) { return null; }
    public static Bitmap createScaledBitmap(Bitmap src, int dstWidth, int dstHeight, boolean filter) { return null; }
    public void copyPixelsFromBuffer(Buffer src) {}
    public boolean compress(CompressFormat format, int quality, OutputStream stream) { return false; }
    public int getWidth() { return 0; }
    public int getHeight() { return 0; }
    public int getPixel(int x, int y) { return 0; }
    public boolean isRecycled() { return false; }
    public void recycle() {}
}
