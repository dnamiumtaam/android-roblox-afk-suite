package android.app;

import android.content.Context;
import android.content.Intent;
import android.os.Parcelable;

public final class PendingIntent implements Parcelable {
    public static final int FLAG_UPDATE_CURRENT = 134217728;
    public static final int FLAG_IMMUTABLE = 67108864;
    public static PendingIntent getActivity(Context context, int requestCode, Intent intent, int flags) { return null; }
}
