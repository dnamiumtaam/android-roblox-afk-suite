package com.astrix.bgkeeper;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.DisplayMetrics;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

public final class MonitorService extends Service {
    public static final String ACTION_START = "com.astrix.bgkeeper.ACTION_START";
    public static final String ACTION_STOP = "com.astrix.bgkeeper.ACTION_STOP";
    public static final String ACTION_TEST_ONCE = "com.astrix.bgkeeper.ACTION_TEST_ONCE";

    private static final String CHANNEL_ID = "bgkeeper_monitor_channel";
    private static final int NOTIF_ID = 4401;
    private static final int PIXEL_FORMAT_RGBA_8888 = 1;
    private static final int VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR = 16;

    private static volatile boolean running = false;
    private static volatile int sentCount = 0;
    private static final List<String> recentLogs = new ArrayList<String>();

    private ScheduledExecutorService executor;
    private ScheduledFuture<?> loopFuture;
    private TelegramCommandController commandController;
    private volatile boolean autoPushPaused = false;
    private HandlerThread captureThread;
    private Handler captureHandler;

    private MediaProjection mediaProjection;
    private VirtualDisplay virtualDisplay;
    private ImageReader imageReader;
    private int captureW;
    private int captureH;
    private int captureDpi;
    private volatile byte[] lastProjectionJpeg;
    private volatile long lastProjectionTsMs = 0L;
    private final AtomicBoolean manualCaptureQueued = new AtomicBoolean(false);
    private PowerManager.WakeLock serviceWakeLock;

    public static boolean isRunning() {
        return running;
    }

    public static int getSentCount() {
        return sentCount;
    }

    public static synchronized void appendLog(String msg) {
        String ts = new SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(new Date());
        recentLogs.add(0, "[" + ts + "] " + msg);
        while (recentLogs.size() > 35) {
            recentLogs.remove(recentLogs.size() - 1);
        }
    }

    public static synchronized String getLogsJson() {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < recentLogs.size(); i++) {
            if (i > 0) sb.append(",");
            sb.append("\"").append(PrefsHelper.escapeJson(recentLogs.get(i))).append("\"");
        }
        sb.append("]");
        return sb.toString();
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
        RobloxFrameBroker.setExpectedToken(PrefsHelper.ensureBrokerToken(this));
        RobloxFrameBroker.ensureStarted();
        executor = Executors.newSingleThreadScheduledExecutor();
        commandController = new TelegramCommandController(this);
        captureThread = new HandlerThread("BgKeeperCaptureThread");
        captureThread.start();
        captureHandler = new Handler(captureThread.getLooper());
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : ACTION_START;

        if (ACTION_STOP.equals(action)) {
            PrefsHelper.getPrefs(this).edit().putBoolean("service_wanted", false).commit();
            appendLog("Đã dừng dịch vụ theo dõi Telegram.");
            stopSelfCleanly();
            return START_NOT_STICKY;
        }

        if (ACTION_TEST_ONCE.equals(action)) {
            if (!running) {
                startForegroundCompat("Đang gửi bản tin thử nghiệm...", false);
            }
            executor.execute(new Runnable() {
                @Override
                public void run() {
                    performPushTick(true, null);
                    if (!running) {
                        stopForeground(true);
                        stopSelf();
                    }
                }
            });
            return running ? START_STICKY : START_NOT_STICKY;
        }

        SharedPreferences prefs = PrefsHelper.getPrefs(this);
        prefs.edit().putBoolean("service_wanted", true).commit();
        String mode = prefs.getString("capture_mode", "roblox_grid");
        int intervalSec = Math.max(5, prefs.getInt("interval_sec", 30));

        boolean useMediaProj = "mediaprojection".equals(mode)
                && intent != null
                && intent.getParcelableExtra("mp_data") != null;

        startForegroundCompat("Đang chạy nền • Chu kỳ " + intervalSec + "s", useMediaProj);
        acquireServiceWakeLock();

        if (useMediaProj) {
            int mpCode = intent.getIntExtra("mp_code", 0);
            Intent mpData = intent.getParcelableExtra("mp_data");
            setupMediaProjection(mpCode, mpData);
        } else if ("mediaprojection".equals(mode) && mediaProjection == null) {
            appendLog("Chưa có quyền MediaProjection, vui lòng bấm Bắt đầu từ trong app.");
        }

        running = true;
        autoPushPaused = false;
        commandController.start();
        commandController.wakeAndReload();
        schedulePeriodicPush(intervalSec, mode);

        return START_STICKY;
    }

    private synchronized void schedulePeriodicPush(int intervalSec, String mode) {
        if (loopFuture != null) {
            loopFuture.cancel(false);
        }
        appendLog("Đang chạy nền (mỗi " + intervalSec + "s | chế độ: " + mode + " | Lệnh từ xa: Bật).");
        loopFuture = executor.scheduleWithFixedDelay(new Runnable() {
            @Override
            public void run() {
                if (!autoPushPaused) {
                    performPushTick(false, null);
                }
            }
        }, 1L, intervalSec, TimeUnit.SECONDS);
    }

    public void triggerImmediateCapture(final String overrideMode) {
        if (executor == null) return;
        if (!manualCaptureQueued.compareAndSet(false, true)) {
            return;
        }
        executor.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    performPushTick(true, overrideMode);
                } finally {
                    manualCaptureQueued.set(false);
                }
            }
        });
    }

    public void setAutoPushPaused(boolean paused) {
        this.autoPushPaused = paused;
        appendLog(paused ? "Đã tạm dừng tự gửi ảnh định kỳ (vẫn nhận lệnh TG)." : "Đã tiếp tục tự gửi ảnh định kỳ.");
    }

    public boolean isAutoPushPaused() {
        return autoPushPaused;
    }

    public void updateIntervalLive(int newIntervalSec) {
        int safe = Math.max(5, Math.min(86400, newIntervalSec));
        SharedPreferences prefs = PrefsHelper.getPrefs(this);
        prefs.edit().putInt("interval_sec", safe).commit();
        if (running) {
            schedulePeriodicPush(safe, prefs.getString("capture_mode", "roblox_grid"));
            updateNotificationText("Đang chạy nền • Chu kỳ mới " + safe + "s");
        }
    }

    private void startForegroundCompat(String text, boolean isMediaProjection) {
        Notification notif = buildNotification(text);
        if (Build.VERSION.SDK_INT >= 29) {
            int fgsType = isMediaProjection
                    ? ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                    : ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC;
            startForeground(NOTIF_ID, notif, fgsType);
        } else {
            startForeground(NOTIF_ID, notif);
        }
    }

    private void updateNotificationText(String text) {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.notify(NOTIF_ID, buildNotification(text));
            }
        } catch (Throwable ignored) {
        }
    }

    private Notification buildNotification(String statusText) {
        Intent openIntent = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(
                this, 0, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);

        // 0x0108009b = android.R.drawable.sym_def_app_icon fallback or app icon
        int iconRes = getApplicationInfoSafeIcon();
        b.setContentTitle("Roblox BG Keeper • Telegram Live")
         .setContentText(statusText)
         .setSmallIcon(iconRes)
         .setContentIntent(pi)
         .setOngoing(true);
        return b.build();
    }

    private int getApplicationInfoSafeIcon() {
        try {
            int id = getResources().getIdentifier("ic_launcher", "drawable", getPackageName());
            if (id != 0) return id;
        } catch (Throwable ignored) {
        }
        return 17301651; // android.R.drawable.sym_def_app_icon
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                NotificationChannel ch = new NotificationChannel(
                        CHANNEL_ID, "Roblox BG Keeper Monitor", NotificationManager.IMPORTANCE_LOW);
                nm.createNotificationChannel(ch);
            }
        }
    }

    private void acquireServiceWakeLock() {
        try {
            if (serviceWakeLock != null && serviceWakeLock.isHeld()) return;
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                PowerManager.WakeLock wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "bgkeeper:monitor");
                wl.setReferenceCounted(false);
                wl.acquire();
                serviceWakeLock = wl;
            }
        } catch (Throwable ignored) {
        }
    }

    private void setupMediaProjection(int resultCode, Intent resultData) {
        releaseProjection();
        try {
            MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
            if (mpm == null) return;
            mediaProjection = mpm.getMediaProjection(resultCode, resultData);
            if (mediaProjection == null) {
                appendLog("Không khởi tạo được MediaProjection.");
                return;
            }

            // Mandatory on Android 14+ before createVirtualDisplay
            mediaProjection.registerCallback(new MediaProjection.Callback() {
                @Override
                public void onStop() {
                    appendLog("Phiên MediaProjection đã dừng từ hệ thống.");
                    releaseProjection();
                }
            }, captureHandler);

            DisplayMetrics dm = getResources().getDisplayMetrics();
            SharedPreferences prefs = PrefsHelper.getPrefs(this);
            int scalePct = Math.max(25, Math.min(100, prefs.getInt("img_scale_pct", 60)));

            captureW = Math.max(320, (dm.widthPixels * scalePct) / 100);
            captureH = Math.max(320, (dm.heightPixels * scalePct) / 100);
            if ((captureW & 1) == 1) captureW++;
            if ((captureH & 1) == 1) captureH++;
            captureDpi = dm.densityDpi;

            imageReader = ImageReader.newInstance(captureW, captureH, PIXEL_FORMAT_RGBA_8888, 2);
            virtualDisplay = mediaProjection.createVirtualDisplay(
                    "BgKeeperScreen",
                    captureW, captureH, captureDpi,
                    VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    imageReader.getSurface(),
                    null,
                    captureHandler
            );
            appendLog("MediaProjection sẵn sàng (" + captureW + "x" + captureH + ").");
        } catch (Throwable t) {
            appendLog("Lỗi MediaProjection: " + t.getMessage());
        }
    }

    private void performPushTick(boolean isManualTest, String overrideMode) {
        try {
            SharedPreferences prefs = PrefsHelper.getPrefs(this);
            String token = prefs.getString("bot_token", "");
            String chatId = prefs.getString("chat_id", "");
            String mode = (overrideMode != null && !overrideMode.isEmpty())
                    ? overrideMode
                    : prefs.getString("capture_mode", "roblox_grid");
            boolean includeInfo = prefs.getBoolean("include_device_info", true);
            int scalePct = Math.max(25, Math.min(100, prefs.getInt("img_scale_pct", 60)));
            int jpegQuality = Math.max(30, Math.min(95, prefs.getInt("jpeg_quality", 75)));
            String customTitle = prefs.getString("device_tag", "");

            boolean useRootInfo = "root".equals(mode) || "roblox_grid".equals(mode) || "roblox_each".equals(mode);
            String caption = "";
            if (includeInfo || "info".equals(mode)) {
                DeviceInfoCollector.Snapshot snap = DeviceInfoCollector.collect(this, useRootInfo);
                caption = DeviceInfoCollector.toTelegramHtml(snap, customTitle);
            }

            if ("info".equals(mode)) {
                TelegramSender.SendResult res = TelegramSender.sendMessage(token, chatId, caption);
                recordResult(res, isManualTest);
                return;
            }

            if ("roblox_grid".equals(mode)) {
                List<RobloxFrameBroker.TabFrame> frames =
                        RobloxFrameBroker.captureAllRobloxFrames(scalePct, jpegQuality, true);
                if (!frames.isEmpty()) {
                    byte[] gridJpeg = RobloxFrameBroker.composeGridJpeg(frames, jpegQuality);
                    if (gridJpeg != null && gridJpeg.length > 0) {
                        TelegramSender.SendResult res = TelegramSender.sendPhoto(token, chatId, gridJpeg, caption);
                        recordResult(res, isManualTest);
                        return;
                    }
                }
                String noTabMsg = (caption.isEmpty() ? "<b>📡 Roblox BG Keeper</b>\n" : (caption + "\n\n"))
                        + "ℹ️ <i>Roblox đang thu ẩn hoàn toàn dưới nền (tạm ngắt vẽ GPU). Hãy để các tab ở dạng Cửa sổ nổi (Freeform) để xem ảnh chuyển động thời gian thực.</i>";
                TelegramSender.SendResult res = TelegramSender.sendMessage(token, chatId, noTabMsg);
                recordResult(res, isManualTest);
                if (res.ok) {
                    appendLog("Roblox đang ẩn nền (0 khung hình vẽ mới) -> Đã gửi thông tin máy.");
                }
                return;
            }

            if ("roblox_each".equals(mode)) {
                List<RobloxFrameBroker.TabFrame> frames =
                        RobloxFrameBroker.captureAllRobloxFrames(scalePct, jpegQuality, true);
                if (!frames.isEmpty()) {
                    if (frames.size() >= 2) {
                        List<TelegramSender.PhotoItem> album = new ArrayList<TelegramSender.PhotoItem>(frames.size());
                        for (int i = 0; i < frames.size() && i < 10; i++) {
                            RobloxFrameBroker.TabFrame tf = frames.get(i);
                            String pidInfo = tf.pid > 0 ? ("PID " + tf.pid + " • ") : "";
                            String tabHeader = "<b>🎮 Tab #" + (i + 1) + ":</b> <code>"
                                    + PrefsHelper.escapeHtml(tf.packageName) + "</code> (" + pidInfo
                                    + PrefsHelper.escapeHtml(tf.sourceTag) + ")";
                            String itemCap = (i == 0 && !caption.isEmpty()) ? (tabHeader + "\n\n" + caption) : tabHeader;
                            album.add(new TelegramSender.PhotoItem(tf.jpegBytes, itemCap, "tab_" + (i + 1) + ".jpg"));
                        }
                        TelegramSender.SendResult albumRes = TelegramSender.sendMediaGroup(token, chatId, album);
                        if (albumRes.ok) {
                            recordResult(albumRes, isManualTest);
                            return;
                        }
                        appendLog("Gửi album lỗi (" + albumRes.detail + ") -> chuyển sang gửi từng ảnh...");
                    }

                    for (int i = 0; i < frames.size(); i++) {
                        RobloxFrameBroker.TabFrame tf = frames.get(i);
                        String pidInfo = tf.pid > 0 ? ("PID " + tf.pid + " • ") : "";
                        String tabHeader = "<b>🎮 Tab #" + (i + 1) + ":</b> <code>"
                                + PrefsHelper.escapeHtml(tf.packageName) + "</code> (" + pidInfo
                                + PrefsHelper.escapeHtml(tf.sourceTag) + ")";
                        String itemCap = (i == 0 && !caption.isEmpty()) ? (tabHeader + "\n\n" + caption) : tabHeader;
                        TelegramSender.SendResult res = TelegramSender.sendPhoto(token, chatId, tf.jpegBytes, itemCap);
                        recordResult(res, isManualTest);
                        if (i < frames.size() - 1) {
                            try { Thread.sleep(350L); } catch (InterruptedException ignored) { break; }
                        }
                    }
                    return;
                }
                String noTabMsg = (caption.isEmpty() ? "<b>📡 Roblox BG Keeper</b>\n" : (caption + "\n\n"))
                        + "ℹ️ <i>Roblox đang thu ẩn hoàn toàn dưới nền (tạm ngắt vẽ GPU). Hãy mở dạng Cửa sổ nổi để lấy ảnh thời gian thực.</i>";
                TelegramSender.SendResult res = TelegramSender.sendMessage(token, chatId, noTabMsg);
                recordResult(res, isManualTest);
                if (res.ok) {
                    appendLog("Roblox đang ẩn nền -> Đã gửi thông tin máy.");
                }
                return;
            }

            byte[] jpegBytes = null;
            if ("root".equals(mode)) {
                jpegBytes = captureViaRootScreencap(scalePct, jpegQuality);
            } else if ("mediaprojection".equals(mode)) {
                jpegBytes = captureViaMediaProjection(jpegQuality);
            }

            if (jpegBytes != null && jpegBytes.length > 0) {
                TelegramSender.SendResult res = TelegramSender.sendPhoto(token, chatId, jpegBytes, caption);
                recordResult(res, isManualTest);
            } else {
                String fallbackMsg = (caption.isEmpty() ? "<b>📡 Roblox BG Keeper</b>\n" : (caption + "\n\n"))
                        + "⚠️ <i>Không chụp được khung hình (" + PrefsHelper.escapeHtml(mode)
                        + "). Kiểm tra quyền Root hoặc cấp lại quyền ghi màn hình.</i>";
                TelegramSender.SendResult res = TelegramSender.sendMessage(token, chatId, fallbackMsg);
                recordResult(res, isManualTest);
                if (res.ok) {
                    appendLog("Chụp ảnh trống -> Đã gửi thông tin máy dự phòng.");
                }
            }
        } catch (Throwable t) {
            appendLog("Lỗi chu kỳ gửi: " + t.getMessage());
        }
    }

    private void recordResult(TelegramSender.SendResult res, boolean isManualTest) {
        if (res.ok) {
            sentCount++;
            String msg = (isManualTest ? "[Test] " : "") + res.detail + " (#" + sentCount + ")";
            appendLog(msg);
            if (running) {
                updateNotificationText("Đã gửi #" + sentCount + " • " + res.detail);
            }
        } else {
            appendLog((isManualTest ? "[Test Lỗi] " : "[Lỗi] ") + res.detail);
        }
    }

    private byte[] captureViaRootScreencap(int scalePct, int jpegQuality) {
        return RobloxFrameBroker.captureFullScreenJpegRoot(scalePct, jpegQuality);
    }

    private byte[] captureViaMediaProjection(int jpegQuality) {
        if (imageReader == null) return null;
        Image img = null;
        Bitmap padded = null;
        Bitmap cropped = null;
        try {
            for (int attempt = 0; attempt < 5; attempt++) {
                img = imageReader.acquireLatestImage();
                if (img != null) break;
                Thread.sleep(100L);
            }
            if (img == null) {
                // Static screen produces no new buffer; reuse last valid frame if fresh (< 10 min)
                byte[] cached = lastProjectionJpeg;
                if (cached != null && cached.length > 200
                        && (SystemClock.elapsedRealtime() - lastProjectionTsMs) < 600_000L) {
                    return cached;
                }
                return null;
            }

            int w = img.getWidth();
            int h = img.getHeight();
            Image.Plane[] planes = img.getPlanes();
            if (planes == null || planes.length == 0) return null;

            ByteBuffer buffer = planes[0].getBuffer();
            int pixelStride = planes[0].getPixelStride();
            int rowStride = planes[0].getRowStride();
            int rowPadding = rowStride - pixelStride * w;

            padded = Bitmap.createBitmap(
                    w + Math.max(0, rowPadding / pixelStride),
                    h,
                    Bitmap.Config.ARGB_8888
            );
            buffer.rewind();
            padded.copyPixelsFromBuffer(buffer);

            Bitmap target = padded;
            if (padded.getWidth() > w) {
                cropped = Bitmap.createBitmap(padded, 0, 0, w, h);
                target = cropped;
            }

            if (RobloxFrameBroker.isLikelyBlankBitmap(target)) {
                byte[] cached = lastProjectionJpeg;
                if (cached != null && cached.length > 200
                        && (SystemClock.elapsedRealtime() - lastProjectionTsMs) < 600_000L) {
                    return cached;
                }
                return null;
            }

            ByteArrayOutputStream jpgOut = new ByteArrayOutputStream(128 * 1024);
            target.compress(Bitmap.CompressFormat.JPEG, jpegQuality, jpgOut);
            byte[] jpg = jpgOut.toByteArray();
            if (jpg.length > 200) {
                lastProjectionJpeg = jpg;
                lastProjectionTsMs = SystemClock.elapsedRealtime();
            }
            return jpg;
        } catch (Throwable t) {
            appendLog("MediaProjection lỗi khung hình: " + t.getMessage());
            return null;
        } finally {
            if (img != null) {
                try { img.close(); } catch (Throwable ignored) {}
            }
            if (cropped != null && cropped != padded) cropped.recycle();
            if (padded != null) padded.recycle();
        }
    }

    private void releaseProjection() {
        lastProjectionJpeg = null;
        lastProjectionTsMs = 0L;
        try {
            if (virtualDisplay != null) {
                virtualDisplay.release();
                virtualDisplay = null;
            }
        } catch (Throwable ignored) {}
        try {
            if (imageReader != null) {
                imageReader.close();
                imageReader = null;
            }
        } catch (Throwable ignored) {}
        try {
            if (mediaProjection != null) {
                mediaProjection.stop();
                mediaProjection = null;
            }
        } catch (Throwable ignored) {}
    }

    private void stopSelfCleanly() {
        running = false;
        if (commandController != null) {
            commandController.stop();
        }
        if (loopFuture != null) {
            loopFuture.cancel(true);
            loopFuture = null;
        }
        releaseProjection();
        if (serviceWakeLock != null) {
            try {
                if (serviceWakeLock.isHeld()) serviceWakeLock.release();
            } catch (Throwable ignored) {}
        }
        stopForeground(true);
        stopSelf();
    }

    @Override
    public void onDestroy() {
        running = false;
        if (commandController != null) commandController.stop();
        if (loopFuture != null) loopFuture.cancel(true);
        releaseProjection();
        if (executor != null) executor.shutdownNow();
        if (captureThread != null) captureThread.quitSafely();
        if (serviceWakeLock != null) {
            try {
                if (serviceWakeLock.isHeld()) serviceWakeLock.release();
            } catch (Throwable ignored) {}
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
