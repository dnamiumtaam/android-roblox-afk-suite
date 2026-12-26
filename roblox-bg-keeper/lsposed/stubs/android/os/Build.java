package android.os;

public final class Build {
    public static final String MANUFACTURER = nonConst();
    public static final String MODEL = nonConst();
    public static final String DEVICE = nonConst();
    public static final String BRAND = nonConst();
    public static final String PRODUCT = nonConst();

    public static final class VERSION {
        public static final String RELEASE = nonConst();
        public static final int SDK_INT = nonConstInt();
    }

    private static String nonConst() { return String.valueOf(""); }
    private static int nonConstInt() { return Integer.valueOf(34); }
}
