package com.astrix.bgkeeper;

import android.app.Activity;
import android.content.Context;
import android.graphics.Bitmap;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.PowerManager;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;
import android.view.PixelCopy;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XSharedPreferences;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public final class BgKeeperModule implements IXposedHookLoadPackage {
    private static final String TAG = "BgKeeper";
    private static final String MODULE_PKG = "com.astrix.bgkeeper";

    private static final class LifecycleState {
        boolean started;
        boolean resumed;
        boolean isGameViewport;
    }

    private static final class CaptureCandidate {
        final Surface surface;
        final Window window;
        final int width;
        final int height;
        final long area;

        CaptureCandidate(Surface surface, Window window, int width, int height) {
            this.surface = surface;
            this.window = window;
            this.width = width;
            this.height = height;
            this.area = (long) width * (long) height;
        }
    }

    private final Map<Activity, LifecycleState> activityStates =
            Collections.synchronizedMap(new WeakHashMap<Activity, LifecycleState>());
    private final Set<Activity> liveActivities =
            Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<Activity, Boolean>()));
    private final Set<Class<?>> hookedActivityClasses =
            Collections.synchronizedSet(new HashSet<Class<?>>());

    private volatile PowerManager.WakeLock wakeLock;
    private Field mCalledField;

    private final AtomicBoolean frameAgentStarted = new AtomicBoolean(false);
    private HandlerThread pixelCopyThread;
    private Handler pixelCopyHandler;
    private Handler mainHandler;

    private XSharedPreferences xPrefs;
    private volatile long lastPrefReloadMs = 0L;
    private volatile boolean cfgKeepLifecycle = true;
    private volatile boolean cfgKeepFocus = true;
    private volatile boolean cfgKeepWakeLock = true;
    private volatile boolean cfgKeepScreenOn = false;
    private volatile String cfgBrokerToken = "";

    private void refreshConfigIfNeeded() {
        long now = System.currentTimeMillis();
        if (now - lastPrefReloadMs < 3000L) {
            return;
        }
        lastPrefReloadMs = now;
        try {
            if (xPrefs == null) {
                xPrefs = new XSharedPreferences(MODULE_PKG, PrefsHelper.PREF_NAME);
            } else {
                xPrefs.reload();
            }
            cfgKeepLifecycle = xPrefs.getBoolean("keep_lifecycle", true);
            cfgKeepFocus = xPrefs.getBoolean("keep_focus", true);
            cfgKeepWakeLock = xPrefs.getBoolean("keep_wakelock", true);
            cfgKeepScreenOn = xPrefs.getBoolean("keep_screen_on", false);
            cfgBrokerToken = xPrefs.getString(PrefsHelper.KEY_BROKER_TOKEN, "");
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void handleLoadPackage(final XC_LoadPackage.LoadPackageParam lpparam) {
        if ("android".equals(lpparam.packageName) || MODULE_PKG.equals(lpparam.packageName)) {
            return;
        }
        final boolean isMainProcess = (lpparam.processName == null)
                || lpparam.processName.equals(lpparam.packageName);

        try {
            mCalledField = Activity.class.getDeclaredField("mCalled");
            mCalledField.setAccessible(true);
        } catch (Throwable t) {
            Log.w(TAG, "Direct mCalled lookup fallback to XposedHelpers: " + t.getMessage());
        }

        refreshConfigIfNeeded();
        hookBaseActivityAndViews(lpparam.packageName, isMainProcess);
        Log.i(TAG, "Initialized BgKeeper v2.8.0 in package: " + lpparam.packageName + " (main=" + isMainProcess + ")");
    }

    private void markActivityCalled(Object activity) {
        try {
            if (mCalledField != null) {
                mCalledField.setBoolean(activity, true);
                return;
            }
        } catch (Throwable ignored) {
        }
        try {
            XposedHelpers.setBooleanField(activity, "mCalled", true);
        } catch (Throwable t) {
            Log.w(TAG, "Unable to set Activity.mCalled", t);
        }
    }

    private LifecycleState getState(Activity activity) {
        synchronized (activityStates) {
            LifecycleState s = activityStates.get(activity);
            if (s == null) {
                s = new LifecycleState();
                activityStates.put(activity, s);
            }
            return s;
        }
    }

    private boolean checkAndMarkGameViewport(Activity act) {
        if (act == null) return false;
        LifecycleState st = getState(act);
        if (st.isGameViewport) return true;
        try {
            Window w = act.getWindow();
            View decor = (w != null) ? w.getDecorView() : null;
            if (decor != null && containsGameSurface(decor)) {
                st.isGameViewport = true;
                return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private boolean containsGameSurface(View v) {
        if (v instanceof SurfaceView || v instanceof TextureView) {
            return true;
        }
        if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            int n = vg.getChildCount();
            for (int i = 0; i < n; i++) {
                View c = vg.getChildAt(i);
                if (c != null && containsGameSurface(c)) return true;
            }
        }
        return false;
    }

    private void startFrameAgentIfNeeded(final String packageName) {
        if (!frameAgentStarted.compareAndSet(false, true)) {
            return;
        }
        mainHandler = new Handler(Looper.getMainLooper());
        pixelCopyThread = new HandlerThread("BgKeeper-PixelCopy");
        pixelCopyThread.start();
        pixelCopyHandler = new Handler(pixelCopyThread.getLooper());

        Thread socketWorker = new Thread(new Runnable() {
            @Override
            public void run() {
                long backoffMs = 3000L;
                while (true) {
                    Socket sock = null;
                    boolean connectedOk = false;
                    try {
                        lastPrefReloadMs = 0L;
                        refreshConfigIfNeeded();
                        sock = new Socket("127.0.0.1", RobloxFrameBroker.PORT);
                        sock.setTcpNoDelay(true);
                        DataOutputStream out = new DataOutputStream(sock.getOutputStream());
                        DataInputStream in = new DataInputStream(sock.getInputStream());

                        String tok = cfgBrokerToken;
                        if (tok != null && !tok.isEmpty()) {
                            out.writeUTF("HELLO2");
                            out.writeUTF(tok);
                        } else {
                            out.writeUTF("HELLO");
                        }
                        out.writeUTF(packageName);
                        out.writeInt(Process.myPid());
                        out.flush();
                        connectedOk = true;
                        backoffMs = 3000L;

                        while (!sock.isClosed()) {
                            String cmd = in.readUTF();
                            if ("SNAP".equals(cmd)) {
                                int scalePct = in.readInt();
                                int quality = in.readInt();

                                byte[] liveJpeg = captureRobloxViewportLive(scalePct, quality);
                                if (liveJpeg != null && liveJpeg.length > 0) {
                                    out.writeBoolean(true);
                                    out.writeBoolean(true);
                                    out.writeInt(0);
                                    out.writeInt(liveJpeg.length);
                                    out.write(liveJpeg);
                                } else {
                                    out.writeBoolean(false);
                                    out.writeBoolean(false);
                                    out.writeInt(0);
                                    out.writeInt(0);
                                }
                                out.flush();
                            }
                        }
                    } catch (Throwable ignored) {
                    } finally {
                        if (sock != null) {
                            try { sock.close(); } catch (Throwable ignored) {}
                        }
                    }
                    try {
                        Thread.sleep(backoffMs);
                    } catch (InterruptedException ignored) {
                    }
                    if (!connectedOk) {
                        backoffMs = Math.min(12000L, backoffMs + 2000L);
                    }
                }
            }
        }, "BgKeeper-FrameClient");
        socketWorker.setDaemon(true);
        socketWorker.start();
    }

    private byte[] captureRobloxViewportLive(final int scalePct, final int jpegQuality) {
        final int safeScale = Math.max(25, Math.min(100, scalePct));
        final int safeQual = Math.max(30, Math.min(95, jpegQuality));
        final long deadlineMs = SystemClock.elapsedRealtime() + 2800L;

        final List<CaptureCandidate> candidates = new ArrayList<CaptureCandidate>();
        final List<byte[]> textureDirectResult = new ArrayList<byte[]>(1);
        final CountDownLatch uiLatch = new CountDownLatch(1);

        Runnable uiInspector = new Runnable() {
            @Override
            public void run() {
                try {
                    List<Activity> snapshot;
                    synchronized (liveActivities) {
                        snapshot = new ArrayList<Activity>(liveActivities);
                    }
                    List<View> decorViews = new ArrayList<View>(snapshot.size());
                    boolean foundSurface = false;
                    for (Activity act : snapshot) {
                        if (act == null || act.isFinishing()) continue;
                        Window win = act.getWindow();
                        if (win == null) continue;
                        View decor = win.getDecorView();
                        if (decor == null) continue;
                        decorViews.add(decor);

                        int before = candidates.size();
                        collectValidSurfaces(decor, candidates);
                        if (candidates.size() > before) {
                            foundSurface = true;
                        }

                        if (decor.getWidth() > 48 && decor.getHeight() > 48) {
                            candidates.add(new CaptureCandidate(null, win, decor.getWidth(), decor.getHeight()));
                        }
                    }

                    // TextureView fallback only after inspecting all activities for a SurfaceView
                    if (!foundSurface && textureDirectResult.isEmpty()) {
                        TextureView bestTv = null;
                        long bestArea = 0L;
                        for (View decor : decorViews) {
                            TextureView tv = findLargestTextureView(decor);
                            if (tv != null && tv.isAvailable() && tv.getWidth() > 48 && tv.getHeight() > 48) {
                                long area = (long) tv.getWidth() * (long) tv.getHeight();
                                if (bestTv == null || area > bestArea) {
                                    bestTv = tv;
                                    bestArea = area;
                                }
                            }
                        }
                        if (bestTv != null) {
                            int[] sz = computeScaledSize(bestTv.getWidth(), bestTv.getHeight(), safeScale);
                            Bitmap bmp = bestTv.getBitmap(sz[0], sz[1]);
                            if (bmp != null) {
                                try {
                                    if (!isLikelyBlankBitmap(bmp)) {
                                        ByteArrayOutputStream bos = new ByteArrayOutputStream(96 * 1024);
                                        bmp.compress(Bitmap.CompressFormat.JPEG, safeQual, bos);
                                        if (bos.size() > 200) {
                                            textureDirectResult.add(bos.toByteArray());
                                        }
                                    }
                                } finally {
                                    bmp.recycle();
                                }
                            }
                        }
                    }
                } catch (Throwable ignored) {
                } finally {
                    uiLatch.countDown();
                }
            }
        };

        if (Looper.getMainLooper() != null && mainHandler != null) {
            mainHandler.post(uiInspector);
            try {
                uiLatch.await(800L, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ignored) {
            }
        } else {
            uiInspector.run();
        }

        if (!textureDirectResult.isEmpty()) {
            return textureDirectResult.get(0);
        }
        if (candidates.isEmpty()) {
            return null;
        }

        // Prefer SurfaceView surfaces (ordered largest area first) before Window fallback
        Collections.sort(candidates, new Comparator<CaptureCandidate>() {
            @Override
            public int compare(CaptureCandidate a, CaptureCandidate b) {
                boolean aIsSurf = (a.surface != null);
                boolean bIsSurf = (b.surface != null);
                if (aIsSurf != bIsSurf) return aIsSurf ? -1 : 1;
                return Long.compare(b.area, a.area);
            }
        });

        int tried = 0;
        for (CaptureCandidate cand : candidates) {
            if (tried >= 3) break;
            long remainingMs = deadlineMs - SystemClock.elapsedRealtime();
            if (remainingMs < 250L) break;
            long waitMs = Math.min(1200L, remainingMs);

            int[] sz = computeScaledSize(cand.width, cand.height, safeScale);
            byte[] jpg;
            if (cand.surface != null) {
                if (!cand.surface.isValid()) continue;
                tried++;
                jpg = pixelCopySurfaceToJpeg(cand.surface, sz[0], sz[1], safeQual, waitMs);
            } else {
                tried++;
                jpg = pixelCopyWindowToJpeg(cand.window, sz[0], sz[1], safeQual, waitMs);
            }
            if (jpg != null && jpg.length > 200) {
                return jpg;
            }
        }
        return null;
    }

    private static int[] computeScaledSize(int srcW, int srcH, int scalePct) {
        double factor = scalePct / 100.0;
        int dw = Math.max(1, (int) Math.round(srcW * factor));
        int dh = Math.max(1, (int) Math.round(srcH * factor));
        int minSide = Math.min(dw, dh);
        if (minSide < 160 && Math.min(srcW, srcH) >= 160) {
            double boost = 160.0 / Math.max(1, minSide);
            dw = Math.min(srcW, (int) Math.round(dw * boost));
            dh = Math.min(srcH, (int) Math.round(dh * boost));
        }
        return new int[]{Math.max(48, dw), Math.max(48, dh)};
    }

    private static boolean isLikelyBlankBitmap(Bitmap bmp) {
        if (bmp == null || bmp.isRecycled()) return true;
        int w = bmp.getWidth();
        int h = bmp.getHeight();
        if (w < 16 || h < 16) return true;

        final int grid = 8;
        int firstRgb = 0;
        boolean hasFirst = false;
        boolean allSame = true;
        boolean allNearBlack = true;

        for (int gy = 0; gy < grid; gy++) {
            int y = ((gy * 2 + 1) * h) / (grid * 2);
            if (y >= h) y = h - 1;
            for (int gx = 0; gx < grid; gx++) {
                int x = ((gx * 2 + 1) * w) / (grid * 2);
                if (x >= w) x = w - 1;
                int px = bmp.getPixel(x, y);
                int r = (px >>> 16) & 0xFF;
                int g = (px >>> 8) & 0xFF;
                int b = px & 0xFF;
                int rgb = px & 0x00FFFFFF;

                if (r > 10 || g > 10 || b > 10) {
                    allNearBlack = false;
                }
                if (!hasFirst) {
                    firstRgb = rgb;
                    hasFirst = true;
                } else if (allSame) {
                    int fr = (firstRgb >>> 16) & 0xFF;
                    int fg = (firstRgb >>> 8) & 0xFF;
                    int fb = firstRgb & 0xFF;
                    if (Math.abs(r - fr) > 4 || Math.abs(g - fg) > 4 || Math.abs(b - fb) > 4) {
                        allSame = false;
                    }
                }
                if (!allNearBlack && !allSame) {
                    return false;
                }
            }
        }
        return allNearBlack || allSame;
    }

    private void collectValidSurfaces(View v, List<CaptureCandidate> out) {
        if (v instanceof SurfaceView) {
            SurfaceView sv = (SurfaceView) v;
            int w = sv.getWidth();
            int h = sv.getHeight();
            if (w > 48 && h > 48) {
                SurfaceHolder holder = sv.getHolder();
                Surface surf = (holder != null) ? holder.getSurface() : null;
                if (surf != null && surf.isValid()) {
                    out.add(new CaptureCandidate(surf, null, w, h));
                }
            }
            return;
        }
        if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            int count = vg.getChildCount();
            for (int i = 0; i < count; i++) {
                View c = vg.getChildAt(i);
                if (c != null) collectValidSurfaces(c, out);
            }
        }
    }

    private TextureView findLargestTextureView(View root) {
        if (root instanceof TextureView) return (TextureView) root;
        TextureView best = null;
        long bestArea = 0L;
        if (root instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) root;
            int n = vg.getChildCount();
            for (int i = 0; i < n; i++) {
                View child = vg.getChildAt(i);
                if (child == null) continue;
                TextureView cand = findLargestTextureView(child);
                if (cand != null) {
                    long area = (long) Math.max(1, cand.getWidth()) * Math.max(1, cand.getHeight());
                    if (best == null || area > bestArea) {
                        best = cand;
                        bestArea = area;
                    }
                }
            }
        }
        return best;
    }

    private byte[] pixelCopySurfaceToJpeg(Surface surface, int w, int h, int quality, long waitMs) {
        Bitmap bmp = null;
        try {
            bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            final CountDownLatch latch = new CountDownLatch(1);
            final AtomicInteger status = new AtomicInteger(-1);
            PixelCopy.request(surface, bmp, new PixelCopy.OnPixelCopyFinishedListener() {
                @Override
                public void onPixelCopyFinished(int copyResult) {
                    status.set(copyResult);
                    latch.countDown();
                }
            }, pixelCopyHandler);

            if (latch.await(waitMs, TimeUnit.MILLISECONDS)
                    && status.get() == PixelCopy.SUCCESS
                    && !isLikelyBlankBitmap(bmp)) {
                ByteArrayOutputStream bos = new ByteArrayOutputStream(96 * 1024);
                bmp.compress(Bitmap.CompressFormat.JPEG, quality, bos);
                return bos.toByteArray();
            }
        } catch (Throwable ignored) {
        } finally {
            if (bmp != null) bmp.recycle();
        }
        return null;
    }

    private byte[] pixelCopyWindowToJpeg(Window win, int w, int h, int quality, long waitMs) {
        Bitmap bmp = null;
        try {
            bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            final CountDownLatch latch = new CountDownLatch(1);
            final AtomicInteger status = new AtomicInteger(-1);
            PixelCopy.request(win, bmp, new PixelCopy.OnPixelCopyFinishedListener() {
                @Override
                public void onPixelCopyFinished(int copyResult) {
                    status.set(copyResult);
                    latch.countDown();
                }
            }, pixelCopyHandler);

            if (latch.await(waitMs, TimeUnit.MILLISECONDS)
                    && status.get() == PixelCopy.SUCCESS
                    && !isLikelyBlankBitmap(bmp)) {
                ByteArrayOutputStream bos = new ByteArrayOutputStream(96 * 1024);
                bmp.compress(Bitmap.CompressFormat.JPEG, quality, bos);
                return bos.toByteArray();
            }
        } catch (Throwable ignored) {
        } finally {
            if (bmp != null) bmp.recycle();
        }
        return null;
    }

    private void applyScreenAndWakePolicy(Activity act) {
        refreshConfigIfNeeded();
        try {
            Window w = act.getWindow();
            if (w != null) {
                if (cfgKeepScreenOn) {
                    w.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                } else {
                    w.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                }
            }
        } catch (Throwable ignored) {
        }

        if (!cfgKeepWakeLock) {
            if (wakeLock != null) {
                try {
                    if (wakeLock.isHeld()) wakeLock.release();
                } catch (Throwable ignored) {}
            }
            return;
        }
        if (wakeLock != null) {
            try {
                if (!wakeLock.isHeld()) wakeLock.acquire();
                return;
            } catch (Throwable ignored) {}
        }
        try {
            Context appCtx = act.getApplicationContext();
            PowerManager pm = (PowerManager) appCtx.getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                PowerManager.WakeLock wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "bgkeeper:keepalive");
                wl.setReferenceCounted(false);
                wl.acquire();
                wakeLock = wl;
            }
        } catch (Throwable ignored) {
        }
    }

    private void hookBaseActivityAndViews(final String packageName, final boolean isMainProcess) {
        XposedHelpers.findAndHookMethod(Activity.class, "onCreate", Bundle.class, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                Activity act = (Activity) param.thisObject;
                liveActivities.add(act);
                hookConcreteActivityLifecycle(act.getClass());
                if (isMainProcess) {
                    startFrameAgentIfNeeded(packageName);
                }
            }

            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                Activity act = (Activity) param.thisObject;
                checkAndMarkGameViewport(act);
                applyScreenAndWakePolicy(act);
            }
        });

        XposedHelpers.findAndHookMethod(Activity.class, "onDestroy", new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                Activity act = (Activity) param.thisObject;
                liveActivities.remove(act);
                activityStates.remove(act);
            }
        });

        // Window Focus & Android 10-16 Multi-Resume TopResumed hooks
        XposedHelpers.findAndHookMethod(Activity.class, "onWindowFocusChanged", boolean.class, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                refreshConfigIfNeeded();
                if (cfgKeepFocus) param.args[0] = Boolean.TRUE;
            }
        });

        XposedHelpers.findAndHookMethod(Activity.class, "hasWindowFocus", new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                refreshConfigIfNeeded();
                if (cfgKeepFocus) param.setResult(Boolean.TRUE);
            }
        });

        try {
            XposedHelpers.findAndHookMethod(Activity.class, "onTopResumedActivityChanged", boolean.class, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    refreshConfigIfNeeded();
                    if (cfgKeepFocus || cfgKeepLifecycle) param.args[0] = Boolean.TRUE;
                }
            });
            XposedHelpers.findAndHookMethod(Activity.class, "performTopResumedActivityChanged", boolean.class, String.class, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    refreshConfigIfNeeded();
                    if (cfgKeepFocus || cfgKeepLifecycle) param.args[0] = Boolean.TRUE;
                }
            });
        } catch (Throwable ignored) {}

        try {
            XposedHelpers.findAndHookMethod(Activity.class, "isResumed", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    Activity act = (Activity) param.thisObject;
                    if (cfgKeepLifecycle && !act.isFinishing()) {
                        LifecycleState st = getState(act);
                        if (st.isGameViewport && st.resumed) {
                            param.setResult(Boolean.TRUE);
                        }
                    }
                }
            });
        } catch (Throwable ignored) {}

        // Block Android 10-16 Application.ActivityLifecycleCallbacks pause/stop dispatches for game viewport Activity
        String[] pauseStopDispatches = new String[]{
                "dispatchActivityPrePaused", "dispatchActivityPaused", "dispatchActivityPostPaused",
                "dispatchActivityPreStopped", "dispatchActivityStopped", "dispatchActivityPostStopped"
        };
        for (String dmName : pauseStopDispatches) {
            try {
                XposedHelpers.findAndHookMethod(Activity.class, dmName, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        Activity act = (Activity) param.thisObject;
                        if (cfgKeepLifecycle && !act.isFinishing() && checkAndMarkGameViewport(act)) {
                            param.setResult(null);
                        }
                    }
                });
            } catch (Throwable ignored) {}
        }

        XposedHelpers.findAndHookMethod(View.class, "onWindowFocusChanged", boolean.class, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (cfgKeepFocus) param.args[0] = Boolean.TRUE;
            }
        });

        XposedHelpers.findAndHookMethod(View.class, "dispatchWindowFocusChanged", boolean.class, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (cfgKeepFocus) param.args[0] = Boolean.TRUE;
            }
        });
    }

    private Method findMostDerivedLifecycleMethod(Class<?> startClass, String methodName, Class<?>... paramTypes) {
        Class<?> curr = startClass;
        while (curr != null && curr != Activity.class && curr != Object.class) {
            try {
                Method m = curr.getDeclaredMethod(methodName, paramTypes);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) {
                curr = curr.getSuperclass();
            }
        }
        return null;
    }

    private void hookConcreteActivityLifecycle(Class<?> actClass) {
        if (!hookedActivityClasses.add(actClass)) {
            return;
        }

        Method onFocusMethod = findMostDerivedLifecycleMethod(actClass, "onWindowFocusChanged", boolean.class);
        if (onFocusMethod != null) {
            XposedBridge.hookMethod(onFocusMethod, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    refreshConfigIfNeeded();
                    if (cfgKeepFocus) param.args[0] = Boolean.TRUE;
                }
            });
        }

        Method onTopResumedMethod = findMostDerivedLifecycleMethod(actClass, "onTopResumedActivityChanged", boolean.class);
        if (onTopResumedMethod != null) {
            XposedBridge.hookMethod(onTopResumedMethod, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    refreshConfigIfNeeded();
                    if (cfgKeepFocus || cfgKeepLifecycle) param.args[0] = Boolean.TRUE;
                }
            });
        }

        Method onStartMethod = findMostDerivedLifecycleMethod(actClass, "onStart");
        if (onStartMethod != null) {
            XposedBridge.hookMethod(onStartMethod, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    refreshConfigIfNeeded();
                    Activity act = (Activity) param.thisObject;
                    liveActivities.add(act);
                    LifecycleState st = getState(act);
                    if (cfgKeepLifecycle && st.isGameViewport && st.started && !act.isFinishing()) {
                        markActivityCalled(act);
                        param.setResult(null);
                    } else {
                        st.started = true;
                    }
                }
            });
        }

        Method onResumeMethod = findMostDerivedLifecycleMethod(actClass, "onResume");
        if (onResumeMethod != null) {
            XposedBridge.hookMethod(onResumeMethod, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    Activity act = (Activity) param.thisObject;
                    liveActivities.add(act);
                    checkAndMarkGameViewport(act);
                    applyScreenAndWakePolicy(act);
                    LifecycleState st = getState(act);
                    if (cfgKeepLifecycle && st.isGameViewport && st.resumed && !act.isFinishing()) {
                        markActivityCalled(act);
                        param.setResult(null);
                    } else {
                        st.resumed = true;
                    }
                }

                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    checkAndMarkGameViewport((Activity) param.thisObject);
                }
            });
        }

        Method onRestartMethod = findMostDerivedLifecycleMethod(actClass, "onRestart");
        if (onRestartMethod != null) {
            XposedBridge.hookMethod(onRestartMethod, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    refreshConfigIfNeeded();
                    Activity act = (Activity) param.thisObject;
                    LifecycleState st = getState(act);
                    if (cfgKeepLifecycle && st.isGameViewport && st.started && !act.isFinishing()) {
                        markActivityCalled(act);
                        param.setResult(null);
                    }
                }
            });
        }

        Method onPauseMethod = findMostDerivedLifecycleMethod(actClass, "onPause");
        if (onPauseMethod != null) {
            XposedBridge.hookMethod(onPauseMethod, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    refreshConfigIfNeeded();
                    Activity act = (Activity) param.thisObject;
                    boolean isGame = checkAndMarkGameViewport(act);
                    LifecycleState st = getState(act);
                    if (act.isFinishing() || !cfgKeepLifecycle || !isGame) {
                        st.resumed = false;
                        return;
                    }
                    if (st.resumed) {
                        markActivityCalled(act);
                        param.setResult(null);
                    }
                }
            });
        }

        Method onStopMethod = findMostDerivedLifecycleMethod(actClass, "onStop");
        if (onStopMethod != null) {
            XposedBridge.hookMethod(onStopMethod, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    refreshConfigIfNeeded();
                    Activity act = (Activity) param.thisObject;
                    boolean isGame = checkAndMarkGameViewport(act);
                    LifecycleState st = getState(act);
                    if (act.isFinishing() || !cfgKeepLifecycle || !isGame) {
                        st.started = false;
                        return;
                    }
                    if (st.started) {
                        markActivityCalled(act);
                        param.setResult(null);
                    }
                }
            });
        }
    }
}
