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
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class RobloxFrameBroker {
    public static final int PORT = 44821;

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
                socket.setSoTimeout(3800);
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

    private static final int MAX_SESSIONS = 16;
    private static final Map<String, ClientSession> sessions = new ConcurrentHashMap<String, ClientSession>();
    private static volatile ServerSocket serverSocket;
    private static volatile String expectedBrokerToken = "";
    private static final ExecutorService snapPool = Executors.newCachedThreadPool();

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

    private static void handleIncoming(final Socket sock) {
        new Thread(new Runnable() {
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
                            sock.close();
                            return;
                        }
                    } else if ("HELLO".equals(magic)) {
                        if (!expectedTok.isEmpty()) {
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
        }, "BgKeeper-Handshake").start();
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
                TabFrame tf = f.get(4200, TimeUnit.MILLISECONDS);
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

    private static List<TabFrame> captureLiveVisibleWindowsViaRoot(int scalePct, int jpegQuality, Set<String> skipPkgs) {
        List<TabFrame> out = new ArrayList<TabFrame>();
        List<WindowCropBox> boxes = queryLiveVisibleRobloxBoundsRoot(skipPkgs);
        if (boxes.isEmpty()) {
            return out;
        }

        Bitmap fullScreen = null;
        try {
            byte[] png = RootShell.execBytes("screencap -p 2>/dev/null", 15L);
            if (png == null || png.length < 200) return out;

            fullScreen = BitmapFactory.decodeByteArray(png, 0, png.length);
            if (fullScreen == null) return out;

            int fw = fullScreen.getWidth();
            int fh = fullScreen.getHeight();
            int safeScale = Math.max(25, Math.min(100, scalePct));
            int safeQual = Math.max(30, Math.min(95, jpegQuality));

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
                    Bitmap target = cropped;
                    if (safeScale < 100) {
                        int nw = Math.max(240, (cw * safeScale) / 100);
                        int nh = Math.max(160, (ch * safeScale) / 100);
                        scaled = Bitmap.createScaledBitmap(cropped, nw, nh, true);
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
        List<WindowCropBox> list = new ArrayList<WindowCropBox>();
        Set<String> seen = new HashSet<String>();
        try {
            // Validated for Android 12-16: full `dumpsys window windows` + `dumpsys activity activities` (no line truncation!)
            String cmd = "dumpsys window windows 2>/dev/null | grep -E 'Window #|mViewVisibility=|mHasSurface=|Frames:|mFrame='; "
                    + "echo '===ACT==='; "
                    + "dumpsys activity activities 2>/dev/null | grep -E 'Task\\{|bounds=|mBounds=|visible='";
            RootShell.ExecResult res = RootShell.execText(cmd, 10L);
            if (res.timedOut || res.output.isEmpty()) {
                return list;
            }

            Pattern winHdrPat = Pattern.compile("Window\\{[^}]*\\s+(com\\.roblox\\.[a-zA-Z0-9._]+)(?:/|\\s|\\})");
            Pattern frameBracketPat = Pattern.compile("(?:\\bframe|mFrame|bounds)=\\[(-?\\d+),(-?\\d+)\\]\\[(-?\\d+),(-?\\d+)\\]");
            Pattern rectParenPat = Pattern.compile("Rect\\((-?\\d+),\\s*(-?\\d+)\\s*-\\s*(-?\\d+),\\s*(-?\\d+)\\)");
            Pattern actPkgPat = Pattern.compile("(com\\.roblox\\.[a-zA-Z0-9._]+)");

            boolean inActSection = false;
            String curPkg = null;
            boolean curVis = false;
            boolean curSurf = false;
            int curL = 0, curT = 0, curR = 0, curB = 0;

            String[] lines = res.output.split("\\r?\\n");
            for (String line : lines) {
                if (line.contains("===ACT===")) {
                    if (curPkg != null && curVis && curSurf && !skipPkgs.contains(curPkg) && !seen.contains(curPkg)) {
                        seen.add(curPkg);
                        list.add(new WindowCropBox(curPkg, curL, curT, curR, curB));
                    }
                    inActSection = true;
                    curPkg = null;
                    continue;
                }

                if (!inActSection) {
                    if (line.contains("Window #")) {
                        if (curPkg != null && curVis && curSurf && !skipPkgs.contains(curPkg) && !seen.contains(curPkg)) {
                            seen.add(curPkg);
                            list.add(new WindowCropBox(curPkg, curL, curT, curR, curB));
                        }
                        Matcher hm = winHdrPat.matcher(line);
                        if (hm.find()) {
                            curPkg = hm.group(1);
                            curVis = false;
                            curSurf = false;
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
                        Matcher fm = frameBracketPat.matcher(line);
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
                } else {
                    if (line.contains("Task{")) {
                        Matcher am = actPkgPat.matcher(line);
                        curPkg = am.find() ? am.group(1) : null;
                        curVis = line.contains("visible=true");
                        curL = curT = curR = curB = 0;
                        Matcher bm = frameBracketPat.matcher(line);
                        if (bm.find()) {
                            curL = Math.max(0, Integer.parseInt(bm.group(1)));
                            curT = Math.max(0, Integer.parseInt(bm.group(2)));
                            curR = Integer.parseInt(bm.group(3));
                            curB = Integer.parseInt(bm.group(4));
                        }
                        if (curPkg != null && curVis && !skipPkgs.contains(curPkg) && !seen.contains(curPkg)) {
                            seen.add(curPkg);
                            list.add(new WindowCropBox(curPkg, curL, curT, curR, curB));
                            curPkg = null;
                        }
                    } else if (curPkg != null) {
                        if (line.contains("visible=true")) curVis = true;
                        Matcher bm = frameBracketPat.matcher(line);
                        if (!bm.find()) bm = rectParenPat.matcher(line);
                        if (bm.find()) {
                            curL = Math.max(0, Integer.parseInt(bm.group(1)));
                            curT = Math.max(0, Integer.parseInt(bm.group(2)));
                            curR = Integer.parseInt(bm.group(3));
                            curB = Integer.parseInt(bm.group(4));
                        }
                        if (curVis && !skipPkgs.contains(curPkg) && !seen.contains(curPkg)) {
                            seen.add(curPkg);
                            list.add(new WindowCropBox(curPkg, curL, curT, curR, curB));
                            curPkg = null;
                        }
                    }
                }
            }
            if (!inActSection && curPkg != null && curVis && curSurf && !skipPkgs.contains(curPkg) && !seen.contains(curPkg)) {
                seen.add(curPkg);
                list.add(new WindowCropBox(curPkg, curL, curT, curR, curB));
            }
        } catch (Throwable ignored) {
        }
        return list;
    }

    public static byte[] composeGridJpeg(List<TabFrame> frames, int jpegQuality) {
        if (frames == null || frames.isEmpty()) return null;

        int count = Math.min(frames.size(), 4);
        int cols = (count == 1) ? 1 : (count == 2 ? 1 : 2);
        int rows = (count == 1) ? 1 : 2;

        int tileW = (cols == 1) ? 960 : 640;
        int tileImgH = (cols == 1) ? 540 : 360;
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
            Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            borderPaint.setStyle(Paint.Style.STROKE);
            borderPaint.setStrokeWidth(2f);
            borderPaint.setColor(0xFF1F2D4A);

            Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            textPaint.setColor(0xFFF1F5F9);
            textPaint.setTextSize(15.5f);
            textPaint.setTypeface(Typeface.DEFAULT_BOLD);

            for (int i = 0; i < count; i++) {
                TabFrame tf = frames.get(i);
                int col = i % cols;
                int row = i / cols;

                int x0 = pad + col * (tileW + pad);
                int y0 = pad + row * (tileImgH + barH + pad);

                barPaint.setColor(0xFF131B2E);
                canvas.drawRect(x0, y0, x0 + tileW, y0 + barH, barPaint);

                dotPaint.setColor(0xFF10B981);
                canvas.drawRect(x0 + 10, y0 + 11, x0 + 22, y0 + 23, dotPaint);

                String pidPart = tf.pid > 0 ? (" [" + tf.pid + "]") : "";
                String title = "#" + (i + 1) + " " + tf.packageName + pidPart + " • " + tf.sourceTag + " • " + nowClock;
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
                                null
                        );
                    }
                    tileBmp.recycle();
                }

                canvas.drawRect(x0, y0, x0 + tileW, y0 + barH + tileImgH, borderPaint);
            }

            ByteArrayOutputStream out = new ByteArrayOutputStream(180 * 1024);
            canvasBmp.compress(Bitmap.CompressFormat.JPEG, jpegQuality, out);
            return out.toByteArray();
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (canvasBmp != null) canvasBmp.recycle();
        }
    }
}
