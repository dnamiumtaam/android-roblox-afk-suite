package com.astrix.bgkeeper;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.Typeface;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class RobloxFrameBroker {
    public static final int PORT = 44821;
    private static final int MAX_SESSIONS = 16;
    private static final int MAX_GRID_TABS = 10;

    public static final class TabFrame {
        public final String packageName;
        public final int pid;
        public final boolean isLive;
        public final String sourceTag;
        public final byte[] jpegBytes;

        public TabFrame(String packageName, int pid, boolean isLive, String sourceTag, byte[] jpegBytes) {
            this.packageName = packageName;
            this.pid = pid;
            this.isLive = isLive;
            this.sourceTag = sourceTag;
            this.jpegBytes = jpegBytes;
        }
    }

    public static final class WindowCropBox {
        public final String pkg;
        public final int left, top, right, bottom;

        public WindowCropBox(String pkg, int left, int top, int right, int bottom) {
            this.pkg = pkg;
            this.left = left;
            this.top = top;
            this.right = right;
            this.bottom = bottom;
        }
    }

    static final class RawScreenFrame {
        final int width;
        final int height;
        final int format;
        final int headerLen;
        final byte[] data;

        RawScreenFrame(int width, int height, int format, int headerLen, byte[] data) {
            this.width = width;
            this.height = height;
            this.format = format;
            this.headerLen = headerLen;
            this.data = data;
        }
    }

    private static final class ClientSession {
        final String packageName;
        final int pid;
        final Socket socket;
        final DataInputStream in;
        final DataOutputStream out;

        ClientSession(String packageName, int pid, Socket socket, DataInputStream in, DataOutputStream out) {
            this.packageName = packageName;
            this.pid = pid;
            this.socket = socket;
            this.in = in;
            this.out = out;
        }

        synchronized TabFrame requestSnap(int scalePct, int quality) {
            try {
                socket.setSoTimeout(4500);
                out.writeUTF("SNAP");
                out.writeInt(scalePct);
                out.writeInt(quality);
                out.flush();

                boolean hasFrame = in.readBoolean();
                boolean isLive = in.readBoolean();
                in.readInt();
                int len = in.readInt();
                byte[] data = null;
                if (hasFrame && len > 0 && len < 8 * 1024 * 1024) {
                    data = new byte[len];
                    in.readFully(data);
                }
                return new TabFrame(packageName, pid, isLive, "LIVE GPU", data);
            } catch (Throwable t) {
                closeQuietly();
                return null;
            }
        }

        void closeQuietly() {
            try { socket.close(); } catch (Throwable ignored) {}
        }
    }

    private static final Map<String, ClientSession> sessions = new ConcurrentHashMap<String, ClientSession>();
    private static volatile ServerSocket serverSocket;
    private static volatile String expectedBrokerToken = "";
    private static volatile long lastAuthWarnMs = 0L;

    private static final ExecutorService snapPool = new ThreadPoolExecutor(
            2, 10, 30L, TimeUnit.SECONDS,
            new LinkedBlockingQueue<Runnable>(32),
            new ThreadFactory() {
                @Override
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "BgKeeper-SnapWorker");
                    t.setDaemon(true);
                    return t;
                }
            });

    private static final Pattern WIN_HDR_PAT =
            Pattern.compile("Window\\{[^}]*\\s+(com\\.roblox\\.[a-zA-Z0-9._]+)(?:/|\\s|\\})");
    private static final Pattern SHOWN_FRAME_PAT =
            Pattern.compile("mShownFrame=\\[(-?\\d+(?:\\.\\d+)?),(-?\\d+(?:\\.\\d+)?)\\]\\[(-?\\d+(?:\\.\\d+)?),(-?\\d+(?:\\.\\d+)?)\\]");
    private static final Pattern FRAME_BRACKET_PAT =
            Pattern.compile("(?:\\bframe|mFrame|bounds)=\\[(-?\\d+),(-?\\d+)\\]\\[(-?\\d+),(-?\\d+)\\]");
    private static final Pattern RECT_PAREN_PAT =
            Pattern.compile("(?:mBounds|bounds|mLastNonFullscreenBounds)=Rect\\((-?\\d+),\\s*(-?\\d+)\\s*-\\s*(-?\\d+),\\s*(-?\\d+)\\)");
    private static final Pattern ACT_PKG_PAT =
            Pattern.compile("(com\\.roblox\\.[a-zA-Z0-9._]+)");

    private RobloxFrameBroker() {}

    public static void setExpectedToken(String token) {
        expectedBrokerToken = (token == null) ? "" : token.trim();
    }

    private static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) return false;
        return MessageDigest.isEqual(
                a.getBytes(StandardCharsets.UTF_8),
                b.getBytes(StandardCharsets.UTF_8)
        );
    }

    public static synchronized void ensureStarted() {
        if (serverSocket != null && !serverSocket.isClosed()) {
            return;
        }
        Thread acceptThread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    ServerSocket ss = new ServerSocket(PORT, 16, InetAddress.getByName("127.0.0.1"));
                    serverSocket = ss;
                    while (!ss.isClosed()) {
                        final Socket client = ss.accept();
                        handleIncoming(client);
                    }
                } catch (Throwable ignored) {
                }
            }
        }, "BgKeeper-FrameBroker");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    private static void logAuthRejectThrottled(String reason) {
        long now = System.currentTimeMillis();
        if (now - lastAuthWarnMs > 15000L) {
            lastAuthWarnMs = now;
            MonitorService.appendLog("Từ chối kết nối Hook (" + reason + "). Hãy kiểm tra quyền xposedsharedprefs trong LSPosed và mở lại game.");
        }
    }

    private static void handleIncoming(final Socket sock) {
        snapPool.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    sock.setTcpNoDelay(true);
                    sock.setSoTimeout(5000);
                    DataInputStream in = new DataInputStream(sock.getInputStream());
                    DataOutputStream out = new DataOutputStream(sock.getOutputStream());
                    String magic = in.readUTF();
                    String expectedTok = expectedBrokerToken;
                    if ("HELLO2".equals(magic)) {
                        String clientTok = in.readUTF();
                        if (!expectedTok.isEmpty() && !constantTimeEquals(expectedTok, clientTok)) {
                            logAuthRejectThrottled("sai broker_token");
                            sock.close();
                            return;
                        }
                    } else if ("HELLO".equals(magic)) {
                        if (!expectedTok.isEmpty()) {
                            logAuthRejectThrottled("client chưa đọc được broker_token");
                            sock.close();
                            return;
                        }
                    } else {
                        sock.close();
                        return;
                    }
                    String pkg = in.readUTF();
                    int pid = in.readInt();
                    if (pkg == null || !pkg.matches("^com\\.roblox\\.[a-zA-Z0-9._]+$") || pid <= 0) {
                        sock.close();
                        return;
                    }
                    pruneDeadSessions();
                    if (!sessions.containsKey(pkg) && sessions.size() >= MAX_SESSIONS) {
                        sock.close();
                        return;
                    }
                    sock.setSoTimeout(0);

                    ClientSession prev = sessions.put(pkg, new ClientSession(pkg, pid, sock, in, out));
                    if (prev != null) {
                        prev.closeQuietly();
                    }
                    MonitorService.appendLog("Đã kết nối Hook chụp trực tiếp từ: " + pkg + " (PID " + pid + ")");
                } catch (Throwable t) {
                    try { sock.close(); } catch (Throwable ignored) {}
                }
            }
        });
    }

    public static int getConnectedCount() {
        pruneDeadSessions();
        return sessions.size();
    }

    public static List<String> getConnectedPackages() {
        pruneDeadSessions();
        List<String> list = new ArrayList<String>(sessions.keySet());
        Collections.sort(list);
        return list;
    }

    private static void pruneDeadSessions() {
        for (Map.Entry<String, ClientSession> e : sessions.entrySet()) {
            ClientSession cs = e.getValue();
            if (cs == null || cs.socket.isClosed() || !cs.socket.isConnected()) {
                sessions.remove(e.getKey(), cs);
            }
        }
    }

    public static List<TabFrame> captureAllRobloxFrames(final int scalePct, final int quality, boolean allowLiveRootCropFallback) {
        ensureStarted();
        pruneDeadSessions();

        List<Future<TabFrame>> futures = new ArrayList<Future<TabFrame>>();
        final List<String> deadKeys = Collections.synchronizedList(new ArrayList<String>());

        for (final Map.Entry<String, ClientSession> entry : sessions.entrySet()) {
            final String key = entry.getKey();
            final ClientSession cs = entry.getValue();
            futures.add(snapPool.submit(new Callable<TabFrame>() {
                @Override
                public TabFrame call() {
                    TabFrame tf = cs.requestSnap(scalePct, quality);
                    if (tf == null) {
                        deadKeys.add(key);
                    }
                    return tf;
                }
            }));
        }

        List<TabFrame> results = new ArrayList<TabFrame>();
        Set<String> capturedPkgs = new HashSet<String>();

        for (Future<TabFrame> f : futures) {
            try {
                TabFrame tf = f.get(5000L, TimeUnit.MILLISECONDS);
                if (tf != null && tf.jpegBytes != null && tf.jpegBytes.length > 200) {
                    results.add(tf);
                    capturedPkgs.add(tf.packageName);
                }
            } catch (Throwable ignored) {
            }
        }

        for (String k : deadKeys) {
            sessions.remove(k);
        }

        if (allowLiveRootCropFallback) {
            List<TabFrame> liveCropped = captureLiveVisibleWindowsViaRoot(scalePct, quality, capturedPkgs);
            results.addAll(liveCropped);
        }

        Collections.sort(results, new Comparator<TabFrame>() {
            @Override
            public int compare(TabFrame a, TabFrame b) {
                return a.packageName.compareTo(b.packageName);
            }
        });
        return results;
    }

    /**
     * Fast raw `screencap` (RGBA/RGBX without CPU-heavy PNG compression), with
     * transparent fallback to `screencap -p` if the ROM uses an exotic format.
     */
    public static byte[] captureFullScreenJpegRoot(int scalePct, int jpegQuality) {
        int safeScale = Math.max(25, Math.min(100, scalePct));
        int safeQual = Math.max(30, Math.min(95, jpegQuality));

        // Fast path: raw framebuffer capture + direct downscale (zero full-res Bitmap allocation)
        RawScreenFrame raw = captureRawScreenRoot();
        if (raw != null) {
            Bitmap bmp = null;
            try {
                bmp = decodeRegionScaled(raw, 0, 0, raw.width, raw.height, safeScale);
                if (bmp != null) {
                    ByteArrayOutputStream jpgOut = new ByteArrayOutputStream(128 * 1024);
                    bmp.compress(Bitmap.CompressFormat.JPEG, safeQual, jpgOut);
                    byte[] jpg = jpgOut.toByteArray();
                    if (jpg.length > 200) {
                        return jpg;
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                if (bmp != null) bmp.recycle();
            }
        }

        // Fallback: screencap -p with inSampleSize downsampling
        Bitmap decoded = null;
        Bitmap scaled = null;
        try {
            byte[] pngBytes = RootShell.execBytes("screencap -p 2>/dev/null", 15L);
            if (pngBytes == null || pngBytes.length < 100) return null;

            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(pngBytes, 0, pngBytes.length, bounds);

            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
            if (safeScale <= 50 && bounds.outWidth > 480 && bounds.outHeight > 480) {
                opts.inSampleSize = (safeScale <= 25) ? 4 : 2;
            } else {
                opts.inSampleSize = 1;
            }

            decoded = BitmapFactory.decodeByteArray(pngBytes, 0, pngBytes.length, opts);
            if (decoded == null) return null;

            int[] targetSz = computeScaledSize(
                    bounds.outWidth > 0 ? bounds.outWidth : decoded.getWidth(),
                    bounds.outHeight > 0 ? bounds.outHeight : decoded.getHeight(),
                    safeScale);
            Bitmap target = decoded;
            if (Math.abs(decoded.getWidth() - targetSz[0]) > 4 || Math.abs(decoded.getHeight() - targetSz[1]) > 4) {
                scaled = Bitmap.createScaledBitmap(decoded, targetSz[0], targetSz[1], true);
                if (scaled != null) target = scaled;
            }

            ByteArrayOutputStream jpgOut = new ByteArrayOutputStream(128 * 1024);
            target.compress(Bitmap.CompressFormat.JPEG, safeQual, jpgOut);
            return jpgOut.toByteArray();
        } catch (Throwable t) {
            MonitorService.appendLog("Root screencap lỗi: " + t.getMessage());
            return null;
        } finally {
            if (scaled != null && scaled != decoded) scaled.recycle();
            if (decoded != null) decoded.recycle();
        }
    }

    static RawScreenFrame captureRawScreenRoot() {
        byte[] raw = RootShell.execBytes("screencap 2>/dev/null", 10L);
        return parseRawScreencap(raw);
    }

    static RawScreenFrame parseRawScreencap(byte[] raw) {
        if (raw == null || raw.length < 16) return null;
        int w = readLeInt(raw, 0);
        int h = readLeInt(raw, 4);
        int fmt = readLeInt(raw, 8);
        if (w < 64 || w > 8192 || h < 64 || h > 8192) return null;
        // Android PixelFormat: 1 = RGBA_8888, 2 = RGBX_8888
        if (fmt != 1 && fmt != 2) return null;

        long pixelBytes = (long) w * (long) h * 4L;
        int headerLen;
        if (raw.length == pixelBytes + 16L) {
            headerLen = 16; // Android 11+ (width, height, format, colorspace)
        } else if (raw.length == pixelBytes + 12L) {
            headerLen = 12; // Android 8-10 (width, height, format)
        } else {
            return null;
        }
        return new RawScreenFrame(w, h, fmt, headerLen, raw);
    }

    private static int readLeInt(byte[] b, int off) {
        return (b[off] & 0xFF)
                | ((b[off + 1] & 0xFF) << 8)
                | ((b[off + 2] & 0xFF) << 16)
                | ((b[off + 3] & 0xFF) << 24);
    }

    /**
     * Crops and scales a region directly from raw RGBA screencap bytes into a tightly
     * sized ARGB_8888 Bitmap, avoiding full-screen Bitmap allocation & PNG overhead.
     */
    static Bitmap decodeRegionScaled(RawScreenFrame rf, int left, int top, int right, int bottom, int scalePct) {
        int fw = rf.width;
        int fh = rf.height;
        int l = Math.max(0, Math.min(fw - 1, left));
        int t = Math.max(0, Math.min(fh - 1, top));
        int r = (right <= l) ? fw : Math.min(fw, right);
        int b = (bottom <= t) ? fh : Math.min(fh, bottom);
        int cw = r - l;
        int ch = b - t;
        if (cw < 48 || ch < 48) return null;

        int[] sz = computeScaledSize(cw, ch, scalePct);
        int dw = sz[0];
        int dh = sz[1];
        byte[] dst = new byte[dw * dh * 4];
        byte[] src = rf.data;
        int base = rf.headerLen;
        int strideBytes = fw * 4;

        if (dw == cw && dh == ch) {
            int rowBytes = cw * 4;
            for (int y = 0; y < ch; y++) {
                int srcOff = base + (t + y) * strideBytes + l * 4;
                int dstOff = y * rowBytes;
                System.arraycopy(src, srcOff, dst, dstOff, rowBytes);
                if (rf.format == 2) {
                    for (int p = dstOff + 3; p < dstOff + rowBytes; p += 4) {
                        dst[p] = (byte) 0xFF;
                    }
                }
            }
        } else if (cw * 10 >= dw * 14 && ch * 10 >= dh * 14) {
            // Fast 2x2 box average for sharper downscaled game text/UI
            int maxSx = l + cw - 2;
            int maxSy = t + ch - 2;
            int di = 0;
            for (int y = 0; y < dh; y++) {
                int sy = t + (int) (((long) y * ch) / dh);
                if (sy > maxSy) sy = maxSy;
                int row0 = base + sy * strideBytes;
                int row1 = row0 + strideBytes;
                for (int x = 0; x < dw; x++) {
                    int sx = l + (int) (((long) x * cw) / dw);
                    if (sx > maxSx) sx = maxSx;
                    int p00 = row0 + sx * 4;
                    int p01 = p00 + 4;
                    int p10 = row1 + sx * 4;
                    int p11 = p10 + 4;
                    dst[di] = (byte) (((src[p00] & 0xFF) + (src[p01] & 0xFF) + (src[p10] & 0xFF) + (src[p11] & 0xFF)) >>> 2);
                    dst[di + 1] = (byte) (((src[p00 + 1] & 0xFF) + (src[p01 + 1] & 0xFF) + (src[p10 + 1] & 0xFF) + (src[p11 + 1] & 0xFF)) >>> 2);
                    dst[di + 2] = (byte) (((src[p00 + 2] & 0xFF) + (src[p01 + 2] & 0xFF) + (src[p10 + 2] & 0xFF) + (src[p11 + 2] & 0xFF)) >>> 2);
                    dst[di + 3] = (byte) 0xFF;
                    di += 4;
                }
            }
        } else {
            int di = 0;
            for (int y = 0; y < dh; y++) {
                int sy = t + (int) (((long) y * ch) / dh);
                if (sy >= b) sy = b - 1;
                int rowOff = base + sy * strideBytes;
                for (int x = 0; x < dw; x++) {
                    int sx = l + (int) (((long) x * cw) / dw);
                    if (sx >= r) sx = r - 1;
                    int si = rowOff + sx * 4;
                    dst[di] = src[si];
                    dst[di + 1] = src[si + 1];
                    dst[di + 2] = src[si + 2];
                    dst[di + 3] = (byte) 0xFF;
                    di += 4;
                }
            }
        }

        Bitmap bmp = Bitmap.createBitmap(dw, dh, Bitmap.Config.ARGB_8888);
        if (bmp == null) return null;
        bmp.copyPixelsFromBuffer(ByteBuffer.wrap(dst));
        return bmp;
    }

    static int[] computeScaledSize(int srcW, int srcH, int scalePct) {
        int safeScale = Math.max(25, Math.min(100, scalePct));
        double factor = safeScale / 100.0;
        int dw = Math.max(1, (int) Math.round(srcW * factor));
        int dh = Math.max(1, (int) Math.round(srcH * factor));
        // Preserve aspect ratio if either side would become too tiny
        int minSide = Math.min(dw, dh);
        if (minSide < 160 && Math.min(srcW, srcH) >= 160) {
            double boost = 160.0 / Math.max(1, minSide);
            dw = Math.min(srcW, (int) Math.round(dw * boost));
            dh = Math.min(srcH, (int) Math.round(dh * boost));
        }
        return new int[]{Math.max(48, dw), Math.max(48, dh)};
    }

    /**
     * Fast 8x8 pixel probe (< 0.05ms) to reject solid-black or uninitialized uniform frames.
     */
    public static boolean isLikelyBlankBitmap(Bitmap bmp) {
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

    private static List<TabFrame> captureLiveVisibleWindowsViaRoot(int scalePct, int jpegQuality, Set<String> skipPkgs) {
        List<TabFrame> out = new ArrayList<TabFrame>();
        List<WindowCropBox> boxes = queryLiveVisibleRobloxBoundsRoot(skipPkgs);
        if (boxes.isEmpty()) {
            return out;
        }

        int safeScale = Math.max(25, Math.min(100, scalePct));
        int safeQual = Math.max(30, Math.min(95, jpegQuality));

        // Fast path: raw screencap + direct per-window region decode (no PNG overhead, no full Bitmap!)
        RawScreenFrame raw = captureRawScreenRoot();
        if (raw != null) {
            for (WindowCropBox box : boxes) {
                Bitmap target = null;
                try {
                    target = decodeRegionScaled(raw, box.left, box.top, box.right, box.bottom, safeScale);
                    if (target == null || isLikelyBlankBitmap(target)) continue;
                    ByteArrayOutputStream jpgOut = new ByteArrayOutputStream(96 * 1024);
                    target.compress(Bitmap.CompressFormat.JPEG, safeQual, jpgOut);
                    byte[] jpg = jpgOut.toByteArray();
                    if (jpg.length > 200) {
                        out.add(new TabFrame(box.pkg, 0, true, "LIVE CROP", jpg));
                    }
                } catch (Throwable ignored) {
                } finally {
                    if (target != null) target.recycle();
                }
            }
            return out;
        }

        // Fallback: screencap -p
        Bitmap fullScreen = null;
        try {
            byte[] png = RootShell.execBytes("screencap -p 2>/dev/null", 15L);
            if (png == null || png.length < 200) return out;

            fullScreen = BitmapFactory.decodeByteArray(png, 0, png.length);
            if (fullScreen == null) return out;

            int fw = fullScreen.getWidth();
            int fh = fullScreen.getHeight();

            for (WindowCropBox box : boxes) {
                int l = Math.max(0, Math.min(fw - 1, box.left));
                int t = Math.max(0, Math.min(fh - 1, box.top));
                int r = (box.right <= l) ? fw : Math.min(fw, box.right);
                int b = (box.bottom <= t) ? fh : Math.min(fh, box.bottom);
                int cw = r - l;
                int ch = b - t;
                if (cw < 48 || ch < 48) continue;

                Bitmap cropped = null;
                Bitmap scaled = null;
                try {
                    cropped = Bitmap.createBitmap(fullScreen, l, t, cw, ch);
                    if (cropped == null || isLikelyBlankBitmap(cropped)) continue;
                    Bitmap target = cropped;
                    if (safeScale < 100) {
                        int[] sz = computeScaledSize(cw, ch, safeScale);
                        scaled = Bitmap.createScaledBitmap(cropped, sz[0], sz[1], true);
                        if (scaled != null) target = scaled;
                    }
                    ByteArrayOutputStream jpgOut = new ByteArrayOutputStream(96 * 1024);
                    target.compress(Bitmap.CompressFormat.JPEG, safeQual, jpgOut);
                    byte[] jpg = jpgOut.toByteArray();
                    if (jpg.length > 200) {
                        out.add(new TabFrame(box.pkg, 0, true, "LIVE CROP", jpg));
                    }
                } catch (Throwable ignored) {
                } finally {
                    if (scaled != null && scaled != cropped) scaled.recycle();
                    if (cropped != null && cropped != fullScreen) cropped.recycle();
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (fullScreen != null) fullScreen.recycle();
        }
        return out;
    }

    public static List<WindowCropBox> queryLiveVisibleRobloxBoundsRoot(Set<String> skipPkgs) {
        try {
            // Validated for Android 12-16 & HyperOS: full `dumpsys window windows` + `dumpsys activity activities`
            String cmd = "dumpsys window windows 2>/dev/null | grep -E 'Window #|mViewVisibility=|mHasSurface=|mShownFrame=|Frames:|mFrame='; "
                    + "echo '===ACT==='; "
                    + "dumpsys activity activities 2>/dev/null | grep -E 'Task\\{|bounds=|mBounds=|mLastNonFullscreenBounds=|visible='";
            RootShell.ExecResult res = RootShell.execText(cmd, 10L);
            if (res.timedOut || res.output.isEmpty()) {
                return Collections.emptyList();
            }
            return parseVisibleRobloxBounds(res.output, skipPkgs);
        } catch (Throwable ignored) {
            return Collections.emptyList();
        }
    }

    static List<WindowCropBox> parseVisibleRobloxBounds(String dumpsysOutput, Set<String> skipPkgs) {
        List<WindowCropBox> list = new ArrayList<WindowCropBox>();
        if (dumpsysOutput == null || dumpsysOutput.isEmpty()) return list;
        Set<String> skip = (skipPkgs == null) ? Collections.<String>emptySet() : skipPkgs;
        Set<String> seen = new HashSet<String>();

        boolean inActSection = false;
        String curPkg = null;
        boolean curVis = false;
        boolean curSurf = false;
        boolean curHasShownFrame = false;
        int curL = 0, curT = 0, curR = 0, curB = 0;

        String[] lines = dumpsysOutput.split("\\r?\\n");
        for (String line : lines) {
            if (line.contains("===ACT===")) {
                flushWindowBox(list, seen, skip, curPkg, curVis && curSurf, curL, curT, curR, curB);
                inActSection = true;
                curPkg = null;
                curVis = false;
                curSurf = false;
                curHasShownFrame = false;
                curL = curT = curR = curB = 0;
                continue;
            }

            if (!inActSection) {
                if (line.contains("Window #")) {
                    flushWindowBox(list, seen, skip, curPkg, curVis && curSurf, curL, curT, curR, curB);
                    Matcher hm = WIN_HDR_PAT.matcher(line);
                    if (hm.find()) {
                        curPkg = hm.group(1);
                        curVis = false;
                        curSurf = false;
                        curHasShownFrame = false;
                        curL = curT = curR = curB = 0;
                    } else {
                        curPkg = null;
                    }
                } else if (curPkg != null) {
                    if (line.contains("mViewVisibility=0x0")) {
                        curVis = true;
                    }
                    if (line.contains("mHasSurface=true")) {
                        curSurf = true;
                    }
                    // Prefer mShownFrame (post-scale screen coords on HyperOS/MIUI freeform)
                    Matcher sm = SHOWN_FRAME_PAT.matcher(line);
                    if (sm.find()) {
                        int l = Math.round(Float.parseFloat(sm.group(1)));
                        int t = Math.round(Float.parseFloat(sm.group(2)));
                        int r = Math.round(Float.parseFloat(sm.group(3)));
                        int b = Math.round(Float.parseFloat(sm.group(4)));
                        if (r - l > 48 && b - t > 48) {
                            curL = Math.max(0, l);
                            curT = Math.max(0, t);
                            curR = r;
                            curB = b;
                            curHasShownFrame = true;
                        }
                    } else if (!curHasShownFrame) {
                        Matcher fm = FRAME_BRACKET_PAT.matcher(line);
                        if (fm.find()) {
                            int l = Integer.parseInt(fm.group(1));
                            int t = Integer.parseInt(fm.group(2));
                            int r = Integer.parseInt(fm.group(3));
                            int b = Integer.parseInt(fm.group(4));
                            if (r - l > 48 && b - t > 48) {
                                curL = Math.max(0, l);
                                curT = Math.max(0, t);
                                curR = r;
                                curB = b;
                            }
                        }
                    }
                }
            } else {
                if (line.contains("Task{")) {
                    // Flush previous task ONLY after reading all of its bounds lines
                    flushWindowBox(list, seen, skip, curPkg, curVis, curL, curT, curR, curB);

                    Matcher am = ACT_PKG_PAT.matcher(line);
                    curPkg = am.find() ? am.group(1) : null;
                    curVis = line.contains("visible=true");
                    curL = curT = curR = curB = 0;
                    if (curPkg != null) {
                        int[] rect = extractBoundsRect(line);
                        if (rect != null) {
                            curL = rect[0];
                            curT = rect[1];
                            curR = rect[2];
                            curB = rect[3];
                        }
                    }
                } else if (curPkg != null) {
                    if (line.contains("visible=true")) {
                        curVis = true;
                    } else if (line.contains("visible=false")) {
                        curVis = false;
                    }
                    int[] rect = extractBoundsRect(line);
                    if (rect != null) {
                        curL = rect[0];
                        curT = rect[1];
                        curR = rect[2];
                        curB = rect[3];
                    }
                }
            }
        }

        if (!inActSection) {
            flushWindowBox(list, seen, skip, curPkg, curVis && curSurf, curL, curT, curR, curB);
        } else {
            flushWindowBox(list, seen, skip, curPkg, curVis, curL, curT, curR, curB);
        }
        return list;
    }

    private static int[] extractBoundsRect(String line) {
        Matcher m = FRAME_BRACKET_PAT.matcher(line);
        if (!m.find()) {
            m = RECT_PAREN_PAT.matcher(line);
            if (!m.find()) return null;
        }
        int l = Integer.parseInt(m.group(1));
        int t = Integer.parseInt(m.group(2));
        int r = Integer.parseInt(m.group(3));
        int b = Integer.parseInt(m.group(4));
        if (r - l > 48 && b - t > 48) {
            return new int[]{Math.max(0, l), Math.max(0, t), r, b};
        }
        return null;
    }

    private static void flushWindowBox(
            List<WindowCropBox> list, Set<String> seen, Set<String> skip,
            String pkg, boolean visible, int l, int t, int r, int b) {
        if (pkg == null || !visible || skip.contains(pkg) || seen.contains(pkg)) {
            return;
        }
        seen.add(pkg);
        list.add(new WindowCropBox(pkg, l, t, r, b));
    }

    static int[] computeGridLayout(int frameCount, boolean portraitTiles) {
        int count = Math.max(1, Math.min(frameCount, MAX_GRID_TABS));
        int cols;
        if (count == 1) {
            cols = 1;
        } else if (count == 2) {
            cols = portraitTiles ? 2 : 1;
        } else if (count <= 6) {
            cols = 2;
        } else {
            cols = 3;
        }
        int rows = (count + cols - 1) / cols;

        int tileW;
        int tileImgH;
        if (portraitTiles) {
            tileW = (cols == 1) ? 540 : (cols == 2 ? 460 : 360);
            tileImgH = (tileW * 4) / 3;
        } else {
            tileW = (cols == 1) ? 960 : (cols == 2 ? 640 : 480);
            tileImgH = (tileW * 9) / 16;
        }
        return new int[]{count, cols, rows, tileW, tileImgH};
    }

    public static byte[] composeGridJpeg(List<TabFrame> frames, int jpegQuality) {
        if (frames == null || frames.isEmpty()) return null;

        // Detect dominant orientation (portrait vs landscape) from first frame without full decode
        boolean portraitTiles = false;
        try {
            BitmapFactory.Options probe = new BitmapFactory.Options();
            probe.inJustDecodeBounds = true;
            byte[] first = frames.get(0).jpegBytes;
            if (first != null && first.length > 0) {
                BitmapFactory.decodeByteArray(first, 0, first.length, probe);
                if (probe.outHeight > probe.outWidth && probe.outWidth > 0) {
                    portraitTiles = true;
                }
            }
        } catch (Throwable ignored) {
        }

        int[] layout = computeGridLayout(frames.size(), portraitTiles);
        int count = layout[0];
        int cols = layout[1];
        int rows = layout[2];
        int tileW = layout[3];
        int tileImgH = layout[4];
        int barH = 34;
        int pad = 8;

        int totalW = pad + cols * (tileW + pad);
        int totalH = pad + rows * (tileImgH + barH + pad);
        String nowClock = new SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(new Date());

        Bitmap canvasBmp = null;
        try {
            canvasBmp = Bitmap.createBitmap(totalW, totalH, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(canvasBmp);
            canvas.drawColor(0xFF0B101B);

            Paint barPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            Paint bmpPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
            Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            borderPaint.setStyle(Paint.Style.STROKE);
            borderPaint.setStrokeWidth(2f);
            borderPaint.setColor(0xFF1F2D4A);

            Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            textPaint.setColor(0xFFF1F5F9);
            textPaint.setTextSize(cols >= 3 ? 13.5f : 15.0f);
            textPaint.setTypeface(Typeface.DEFAULT_BOLD);

            for (int i = 0; i < count; i++) {
                TabFrame tf = frames.get(i);
                int col = i % cols;
                int row = i / cols;

                int x0 = pad + col * (tileW + pad);
                int y0 = pad + row * (tileImgH + barH + pad);

                barPaint.setColor(0xFF131B2E);
                canvas.drawRect(x0, y0, x0 + tileW, y0 + barH, barPaint);

                int dotColor = "LIVE GPU".equals(tf.sourceTag) ? 0xFF10B981
                        : ("LIVE CROP".equals(tf.sourceTag) ? 0xFF38BDF8 : 0xFFF59E0B);
                dotPaint.setColor(dotColor);
                canvas.drawRect(x0 + 10, y0 + 11, x0 + 22, y0 + 23, dotPaint);

                String pidPart = tf.pid > 0 ? (" [" + tf.pid + "]") : "";
                String shortPkg = tf.packageName.startsWith("com.roblox.")
                        ? tf.packageName.substring("com.roblox.".length()) : tf.packageName;
                String title = "#" + (i + 1) + " " + shortPkg + pidPart + " • " + tf.sourceTag + " • " + nowClock;
                int maxTitleChars = cols >= 3 ? 34 : 52;
                if (title.length() > maxTitleChars) {
                    title = title.substring(0, maxTitleChars - 1) + "…";
                }
                canvas.drawText(title, x0 + 28, y0 + 23, textPaint);

                Bitmap tileBmp = BitmapFactory.decodeByteArray(tf.jpegBytes, 0, tf.jpegBytes.length);
                barPaint.setColor(0xFF060911);
                canvas.drawRect(x0, y0 + barH, x0 + tileW, y0 + barH + tileImgH, barPaint);

                if (tileBmp != null) {
                    int sw = tileBmp.getWidth();
                    int sh = tileBmp.getHeight();
                    if (sw > 0 && sh > 0) {
                        float scale = Math.min((float) tileW / sw, (float) tileImgH / sh);
                        int dw = Math.round(sw * scale);
                        int dh = Math.round(sh * scale);
                        int dx = x0 + (tileW - dw) / 2;
                        int dy = y0 + barH + (tileImgH - dh) / 2;
                        canvas.drawBitmap(
                                tileBmp,
                                new Rect(0, 0, sw, sh),
                                new Rect(dx, dy, dx + dw, dy + dh),
                                bmpPaint
                        );
                    }
                    tileBmp.recycle();
                }

                canvas.drawRect(x0, y0, x0 + tileW, y0 + barH + tileImgH, borderPaint);
            }

            ByteArrayOutputStream out = new ByteArrayOutputStream(180 * 1024);
            canvasBmp.compress(Bitmap.CompressFormat.JPEG, Math.max(30, Math.min(95, jpegQuality)), out);
            return out.toByteArray();
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (canvasBmp != null) canvasBmp.recycle();
        }
    }
}
