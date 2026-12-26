package android.view;

import android.graphics.Bitmap;

public class TextureView extends View {
    public boolean isAvailable() { return false; }
    public Bitmap getBitmap(int width, int height) { return null; }
}
