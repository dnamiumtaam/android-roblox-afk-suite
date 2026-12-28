package android.graphics;

public class Paint {
    public static final int ANTI_ALIAS_FLAG = 1;
    public static final int FILTER_BITMAP_FLAG = 2;
    public enum Style {
        FILL, STROKE, FILL_AND_STROKE
    }
    public Paint() {}
    public Paint(int flags) {}
    public void setColor(int color) {}
    public void setTextSize(float textSize) {}
    public Typeface setTypeface(Typeface typeface) { return typeface; }
    public void setStyle(Style style) {}
    public void setStrokeWidth(float width) {}
}
