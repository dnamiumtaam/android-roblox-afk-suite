package android.content.pm;

import java.util.List;

public abstract class PackageManager {
    public static final int PERMISSION_GRANTED = 0;
    public abstract List<PackageInfo> getInstalledPackages(int flags);
}
