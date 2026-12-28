package com.astrix.bgkeeper;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.net.ssl.HttpsURLConnection;

public final class TelegramSender {
    private static final int MAX_SEND_ATTEMPTS = 3;
    private static final Pattern RETRY_AFTER_PAT = Pattern.compile("\"retry_after\"\\s*:\\s*(\\d+)");

    private TelegramSender() {}

    public static final class SendResult {
        public final boolean ok;
        public final String detail;

        public SendResult(boolean ok, String detail) {
            this.ok = ok;
            this.detail = detail;
        }
    }

    public static final class PhotoItem {
        public final byte[] jpegBytes;
        public final String htmlCaption;
        public final String filename;

        public PhotoItem(byte[] jpegBytes, String htmlCaption, String filename) {
            this.jpegBytes = jpegBytes;
            this.htmlCaption = htmlCaption;
            this.filename = (filename == null || filename.isEmpty()) ? "screen.jpg" : filename;
        }
    }

    public static SendResult sendPhoto(String botToken, String chatId, byte[] jpegBytes, String htmlCaption) {
        if (botToken == null || botToken.trim().isEmpty() || chatId == null || chatId.trim().isEmpty()) {
            return new SendResult(false, "Chưa nhập Bot Token hoặc Chat ID");
        }
        if (jpegBytes == null || jpegBytes.length == 0) {
            return new SendResult(false, "Dữ liệu ảnh trống");
        }

        boolean useHtml = true;
        SendResult last = new SendResult(false, "Lỗi không xác định");
        for (int attempt = 1; attempt <= MAX_SEND_ATTEMPTS; attempt++) {
            AttemptOutcome out = sendPhotoOnce(botToken.trim(), chatId.trim(), jpegBytes, htmlCaption, useHtml);
            if (out.ok) {
                return new SendResult(true, "Đã gửi ảnh (" + (jpegBytes.length / 1024) + " KB)");
            }
            last = new SendResult(false, out.detail);

            // Auto-fallback to plain text caption if Telegram rejects HTML entities
            if (useHtml && out.httpCode == 400 && out.rawBody != null
                    && out.rawBody.toLowerCase(Locale.ROOT).contains("parse entities")) {
                useHtml = false;
                continue;
            }
            if (attempt < MAX_SEND_ATTEMPTS && out.retryable) {
                sleepBackoff(attempt, out.retryAfterSec);
                continue;
            }
            break;
        }
        return last;
    }

    /**
     * Sends 2..10 tab screenshots together in a single Telegram album (sendMediaGroup)
     * to avoid chat spam and HTTP 429 rate limits.
     */
    public static SendResult sendMediaGroup(String botToken, String chatId, List<PhotoItem> items) {
        if (botToken == null || botToken.trim().isEmpty() || chatId == null || chatId.trim().isEmpty()) {
            return new SendResult(false, "Chưa nhập Bot Token hoặc Chat ID");
        }
        if (items == null || items.isEmpty()) {
            return new SendResult(false, "Danh sách ảnh trống");
        }
        if (items.size() == 1) {
            PhotoItem only = items.get(0);
            return sendPhoto(botToken, chatId, only.jpegBytes, only.htmlCaption);
        }

        int count = Math.min(items.size(), 10);
        long totalBytes = 0L;
        for (int i = 0; i < count; i++) {
            PhotoItem it = items.get(i);
            if (it != null && it.jpegBytes != null) totalBytes += it.jpegBytes.length;
        }

        boolean useHtml = true;
        SendResult last = new SendResult(false, "Lỗi gửi album");
        for (int attempt = 1; attempt <= MAX_SEND_ATTEMPTS; attempt++) {
            AttemptOutcome out = sendMediaGroupOnce(botToken.trim(), chatId.trim(), items, count, useHtml);
            if (out.ok) {
                return new SendResult(true, "Đã gửi album " + count + " ảnh (" + (totalBytes / 1024L) + " KB)");
            }
            last = new SendResult(false, out.detail);

            if (useHtml && out.httpCode == 400 && out.rawBody != null
                    && out.rawBody.toLowerCase(Locale.ROOT).contains("parse entities")) {
                useHtml = false;
                continue;
            }
            if (attempt < MAX_SEND_ATTEMPTS && out.retryable) {
                sleepBackoff(attempt, out.retryAfterSec);
                continue;
            }
            break;
        }
        return last;
    }

    private static final class AttemptOutcome {
        final boolean ok;
        final int httpCode;
        final boolean retryable;
        final int retryAfterSec;
        final String detail;
        final String rawBody;

        AttemptOutcome(boolean ok, int httpCode, boolean retryable, int retryAfterSec, String detail, String rawBody) {
            this.ok = ok;
            this.httpCode = httpCode;
            this.retryable = retryable;
            this.retryAfterSec = retryAfterSec;
            this.detail = detail;
            this.rawBody = rawBody;
        }
    }

    private static AttemptOutcome sendPhotoOnce(
            String token, String chatId, byte[] jpegBytes, String htmlCaption, boolean useHtml) {
        String boundary = "----BgKeeperBoundary" + System.nanoTime();
        HttpsURLConnection conn = null;
        try {
            String safeCaption = useHtml
                    ? truncateTelegramHtmlSafely(htmlCaption, 1000)
                    : stripHtmlTags(truncatePlainText(htmlCaption, 1000));

            ByteArrayOutputStream payloadBuf = new ByteArrayOutputStream(jpegBytes.length + 2048);
            DataOutputStream out = new DataOutputStream(payloadBuf);
            writeFormField(out, boundary, "chat_id", chatId);
            if (useHtml) {
                writeFormField(out, boundary, "parse_mode", "HTML");
            }
            if (!safeCaption.isEmpty()) {
                writeFormField(out, boundary, "caption", safeCaption);
            }
            out.writeBytes("--" + boundary + "\r\n");
            out.writeBytes("Content-Disposition: form-data; name=\"photo\"; filename=\"screen.jpg\"\r\n");
            out.writeBytes("Content-Type: image/jpeg\r\n\r\n");
            out.write(jpegBytes);
            out.writeBytes("\r\n--" + boundary + "--\r\n");
            out.flush();
            byte[] payload = payloadBuf.toByteArray();

            URL url = new URL("https://api.telegram.org/bot" + token + "/sendPhoto");
            conn = (HttpsURLConnection) url.openConnection();
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(25000);
            conn.setDoOutput(true);
            conn.setUseCaches(false);
            conn.setRequestMethod("POST");
            conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
            conn.setFixedLengthStreamingMode(payload.length);

            try (OutputStream os = conn.getOutputStream()) {
                os.write(payload);
                os.flush();
            }

            int code = conn.getResponseCode();
            String resp = readStream(code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream());
            if (code >= 200 && code < 300) {
                return new AttemptOutcome(true, code, false, 0, "OK", resp);
            }
            boolean retryable = (code == 429 || code >= 500);
            int retryAfter = (code == 429) ? parseRetryAfterSec(resp) : 0;
            return new AttemptOutcome(false, code, retryable, retryAfter, "HTTP " + code + ": " + trimError(resp), resp);
        } catch (Throwable t) {
            return new AttemptOutcome(false, -1, true, 0, "Lỗi mạng: " + t.getMessage(), "");
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static AttemptOutcome sendMediaGroupOnce(
            String token, String chatId, List<PhotoItem> items, int count, boolean useHtml) {
        String boundary = "----BgKeeperAlbum" + System.nanoTime();
        HttpsURLConnection conn = null;
        try {
            StringBuilder mediaJson = new StringBuilder("[");
            int approxBytes = 4096;
            int validIdx = 0;

            for (int i = 0; i < count; i++) {
                PhotoItem item = items.get(i);
                if (item == null || item.jpegBytes == null || item.jpegBytes.length == 0) continue;
                approxBytes += item.jpegBytes.length + 512;
                if (validIdx > 0) mediaJson.append(",");
                String attachName = "photo" + validIdx;
                mediaJson.append("{\"type\":\"photo\",\"media\":\"attach://").append(attachName).append("\"");
                String cap = useHtml
                        ? truncateTelegramHtmlSafely(item.htmlCaption, 1000)
                        : stripHtmlTags(truncatePlainText(item.htmlCaption, 1000));
                if (!cap.isEmpty()) {
                    mediaJson.append(",\"caption\":\"").append(PrefsHelper.escapeJson(cap)).append("\"");
                    if (useHtml) {
                        mediaJson.append(",\"parse_mode\":\"HTML\"");
                    }
                }
                mediaJson.append("}");
                validIdx++;
            }
            mediaJson.append("]");

            if (validIdx == 0) {
                return new AttemptOutcome(false, 0, false, 0, "Không có ảnh hợp lệ", "");
            }

            ByteArrayOutputStream payloadBuf = new ByteArrayOutputStream(approxBytes);
            DataOutputStream out = new DataOutputStream(payloadBuf);
            writeFormField(out, boundary, "chat_id", chatId);
            writeFormField(out, boundary, "media", mediaJson.toString());

            int partIdx = 0;
            for (int i = 0; i < count; i++) {
                PhotoItem item = items.get(i);
                if (item == null || item.jpegBytes == null || item.jpegBytes.length == 0) continue;
                String attachName = "photo" + partIdx;
                String fname = item.filename.replace("\"", "_");
                out.writeBytes("--" + boundary + "\r\n");
                out.writeBytes("Content-Disposition: form-data; name=\"" + attachName + "\"; filename=\"" + fname + "\"\r\n");
                out.writeBytes("Content-Type: image/jpeg\r\n\r\n");
                out.write(item.jpegBytes);
                out.writeBytes("\r\n");
                partIdx++;
            }
            out.writeBytes("--" + boundary + "--\r\n");
            out.flush();
            byte[] payload = payloadBuf.toByteArray();

            URL url = new URL("https://api.telegram.org/bot" + token + "/sendMediaGroup");
            conn = (HttpsURLConnection) url.openConnection();
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(35000);
            conn.setDoOutput(true);
            conn.setUseCaches(false);
            conn.setRequestMethod("POST");
            conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
            conn.setFixedLengthStreamingMode(payload.length);

            try (OutputStream os = conn.getOutputStream()) {
                os.write(payload);
                os.flush();
            }

            int code = conn.getResponseCode();
            String resp = readStream(code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream());
            if (code >= 200 && code < 300) {
                return new AttemptOutcome(true, code, false, 0, "OK", resp);
            }
            boolean retryable = (code == 429 || code >= 500);
            int retryAfter = (code == 429) ? parseRetryAfterSec(resp) : 0;
            return new AttemptOutcome(false, code, retryable, retryAfter, "HTTP " + code + ": " + trimError(resp), resp);
        } catch (Throwable t) {
            return new AttemptOutcome(false, -1, true, 0, "Lỗi mạng: " + t.getMessage(), "");
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    public static SendResult sendMessage(String botToken, String chatId, String htmlText) {
        return sendMessageWithMarkup(botToken, chatId, htmlText, null);
    }

    public static SendResult sendMessageWithMarkup(String botToken, String chatId, String htmlText, String replyMarkupJson) {
        if (botToken == null || botToken.trim().isEmpty() || chatId == null || chatId.trim().isEmpty()) {
            return new SendResult(false, "Chưa nhập Bot Token hoặc Chat ID");
        }
        boolean useHtml = true;
        SendResult last = new SendResult(false, "Lỗi gửi tin nhắn");
        for (int attempt = 1; attempt <= MAX_SEND_ATTEMPTS; attempt++) {
            AttemptOutcome out = sendMessageOnce(botToken.trim(), chatId.trim(), htmlText, replyMarkupJson, useHtml);
            if (out.ok) {
                return new SendResult(true, "Đã gửi tin nhắn Telegram");
            }
            last = new SendResult(false, out.detail);
            if (useHtml && out.httpCode == 400 && out.rawBody != null
                    && out.rawBody.toLowerCase(Locale.ROOT).contains("parse entities")) {
                useHtml = false;
                continue;
            }
            if (attempt < MAX_SEND_ATTEMPTS && out.retryable) {
                sleepBackoff(attempt, out.retryAfterSec);
                continue;
            }
            break;
        }
        return last;
    }

    private static AttemptOutcome sendMessageOnce(
            String token, String chatId, String htmlText, String replyMarkupJson, boolean useHtml) {
        HttpsURLConnection conn = null;
        try {
            URL url = new URL("https://api.telegram.org/bot" + token + "/sendMessage");
            conn = (HttpsURLConnection) url.openConnection();
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(20000);
            conn.setDoOutput(true);
            conn.setRequestMethod("POST");
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8");

            String textToSend = useHtml
                    ? (htmlText == null ? "" : htmlText)
                    : stripHtmlTags(htmlText == null ? "" : htmlText);

            StringBuilder body = new StringBuilder();
            body.append("chat_id=").append(URLEncoder.encode(chatId, "UTF-8"))
                .append("&disable_web_page_preview=true")
                .append("&text=").append(URLEncoder.encode(textToSend, "UTF-8"));
            if (useHtml) {
                body.append("&parse_mode=HTML");
            }
            if (replyMarkupJson != null && !replyMarkupJson.isEmpty()) {
                body.append("&reply_markup=").append(URLEncoder.encode(replyMarkupJson, "UTF-8"));
            }

            byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
            conn.setFixedLengthStreamingMode(payload.length);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(payload);
                os.flush();
            }

            int code = conn.getResponseCode();
            String resp = readStream(code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream());
            if (code >= 200 && code < 300) {
                return new AttemptOutcome(true, code, false, 0, "OK", resp);
            }
            boolean retryable = (code == 429 || code >= 500);
            int retryAfter = (code == 429) ? parseRetryAfterSec(resp) : 0;
            return new AttemptOutcome(false, code, retryable, retryAfter, "HTTP " + code + ": " + trimError(resp), resp);
        } catch (Throwable t) {
            return new AttemptOutcome(false, -1, true, 0, "Lỗi mạng: " + t.getMessage(), "");
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    public static void answerCallbackQuery(String botToken, String callbackId, String text) {
        if (botToken == null || callbackId == null || callbackId.isEmpty()) return;
        HttpsURLConnection conn = null;
        try {
            URL url = new URL("https://api.telegram.org/bot" + botToken.trim() + "/answerCallbackQuery");
            conn = (HttpsURLConnection) url.openConnection();
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(10000);
            conn.setDoOutput(true);
            conn.setRequestMethod("POST");
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8");
            String body = "callback_query_id=" + URLEncoder.encode(callbackId, "UTF-8")
                    + "&text=" + URLEncoder.encode(text == null ? "OK" : text, "UTF-8");
            byte[] payload = body.getBytes(StandardCharsets.UTF_8);
            conn.setFixedLengthStreamingMode(payload.length);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(payload);
                os.flush();
            }
            conn.getResponseCode();
        } catch (Throwable ignored) {
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    public static final class UpdatesResponse {
        public final int httpCode;
        public final String body;

        public UpdatesResponse(int httpCode, String body) {
            this.httpCode = httpCode;
            this.body = body;
        }
    }

    private static volatile HttpsURLConnection activePollConn;

    public static void abortActivePoll() {
        HttpsURLConnection c = activePollConn;
        if (c != null) {
            try { c.disconnect(); } catch (Throwable ignored) {}
        }
    }

    public static UpdatesResponse checkBotMe(String botToken) {
        if (botToken == null || botToken.trim().isEmpty()) {
            return new UpdatesResponse(0, "Empty token");
        }
        HttpsURLConnection conn = null;
        try {
            URL url = new URL("https://api.telegram.org/bot" + botToken.trim() + "/getMe");
            conn = (HttpsURLConnection) url.openConnection();
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(10000);
            conn.setRequestMethod("GET");
            int code = conn.getResponseCode();
            String body = readStream(code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream());
            return new UpdatesResponse(code, body);
        } catch (Throwable t) {
            return new UpdatesResponse(-1, t.getMessage());
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    public static UpdatesResponse getUpdates(String botToken, long offset, int timeoutSec) {
        if (botToken == null || botToken.trim().isEmpty()) return null;
        HttpsURLConnection conn = null;
        try {
            String u = "https://api.telegram.org/bot" + botToken.trim()
                    + "/getUpdates?offset=" + offset
                    + "&timeout=" + timeoutSec
                    + "&allowed_updates=" + URLEncoder.encode("[\"message\",\"callback_query\"]", "UTF-8");
            conn = (HttpsURLConnection) new URL(u).openConnection();
            activePollConn = conn;
            conn.setConnectTimeout(15000);
            conn.setReadTimeout((timeoutSec + 10) * 1000);
            conn.setRequestMethod("GET");
            int code = conn.getResponseCode();
            String body = readStream(code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream());
            return new UpdatesResponse(code, body);
        } catch (Throwable ignored) {
        } finally {
            if (activePollConn == conn) activePollConn = null;
            if (conn != null) conn.disconnect();
        }
        return null;
    }

    public static void registerBotCommands(String botToken) {
        if (botToken == null || botToken.trim().isEmpty()) return;
        HttpsURLConnection conn = null;
        try {
            String cmds = "["
                    + "{\"command\":\"menu\",\"description\":\"Mở bảng nút điều khiển từ xa\"},"
                    + "{\"command\":\"bf\",\"description\":\"Mở Roblox & tự vào Blox Fruits: /bf [1..4|all] [sea2|sea3|link]\"},"
                    + "{\"command\":\"float\",\"description\":\"Thu nhỏ & xếp cửa sổ nổi trên Home: /float [1..4|all|on|off]\"},"
                    + "{\"command\":\"tabs\",\"description\":\"Quản lý Bật / Vào BF / Restart / Tắt từng tab\"},"
                    + "{\"command\":\"shot\",\"description\":\"Chụp ngay ảnh lưới các tab Roblox\"},"
                    + "{\"command\":\"each\",\"description\":\"Chụp riêng từng ảnh mỗi tab Roblox (Album)\"},"
                    + "{\"command\":\"screen\",\"description\":\"Chụp toàn màn hình điện thoại\"},"
                    + "{\"command\":\"status\",\"description\":\"Xem Pin, Nhiệt độ, RAM & tiến trình\"},"
                    + "{\"command\":\"join\",\"description\":\"Vào game bất kỳ: /join <số|all> <placeId|link>\"},"
                    + "{\"command\":\"setplace\",\"description\":\"Lưu PlaceID / Link VIP mặc định\"},"
                    + "{\"command\":\"fps\",\"description\":\"Giới hạn FPS & khoá OOM -900: /fps 12\"},"
                    + "{\"command\":\"interval\",\"description\":\"Đổi chu kỳ gửi ảnh (giây): /interval 30\"},"
                    + "{\"command\":\"pause\",\"description\":\"Tạm dừng tự động gửi ảnh định kỳ\"},"
                    + "{\"command\":\"resume\",\"description\":\"Tiếp tục tự động gửi ảnh định kỳ\"}"
                    + "]";
            URL url = new URL("https://api.telegram.org/bot" + botToken.trim() + "/setMyCommands");
            conn = (HttpsURLConnection) url.openConnection();
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(10000);
            conn.setDoOutput(true);
            conn.setRequestMethod("POST");
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8");
            String body = "commands=" + URLEncoder.encode(cmds, "UTF-8");
            byte[] payload = body.getBytes(StandardCharsets.UTF_8);
            conn.setFixedLengthStreamingMode(payload.length);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(payload);
                os.flush();
            }
            conn.getResponseCode();
        } catch (Throwable ignored) {
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    static int parseRetryAfterSec(String body) {
        if (body == null || body.isEmpty()) return 0;
        Matcher m = RETRY_AFTER_PAT.matcher(body);
        if (m.find()) {
            try {
                return Math.max(1, Math.min(15, Integer.parseInt(m.group(1))));
            } catch (Throwable ignored) {
            }
        }
        return 0;
    }

    private static void sleepBackoff(int attempt, int retryAfterSec) {
        long ms = retryAfterSec > 0 ? (retryAfterSec * 1000L + 200L) : (attempt == 1 ? 1000L : 2500L);
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private static void writeFormField(DataOutputStream out, String boundary, String name, String value) throws Exception {
        out.writeBytes("--" + boundary + "\r\n");
        out.writeBytes("Content-Disposition: form-data; name=\"" + name + "\"\r\n");
        out.writeBytes("Content-Type: text/plain; charset=UTF-8\r\n\r\n");
        out.write(value.getBytes(StandardCharsets.UTF_8));
        out.writeBytes("\r\n");
    }

    private static String readStream(InputStream in) {
        if (in == null) return "";
        try (ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) != -1) {
                bos.write(buf, 0, n);
            }
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static String trimError(String s) {
        if (s == null) return "";
        s = s.replace('\n', ' ').trim();
        return s.length() > 140 ? s.substring(0, 140) + "..." : s;
    }

    private static String truncatePlainText(String s, int maxLen) {
        if (s == null) return "";
        return s.length() <= maxLen ? s : (s.substring(0, Math.max(0, maxLen - 3)) + "...");
    }

    private static String stripHtmlTags(String html) {
        if (html == null || html.isEmpty()) return "";
        return html.replaceAll("<[^>]+>", "")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&amp;", "&");
    }

    /**
     * Truncates Telegram HTML safely without cutting inside tags or HTML entities,
     * and closes any still-open tags so Telegram never rejects the caption with HTTP 400.
     */
    static String truncateTelegramHtmlSafely(String html, int maxLen) {
        if (html == null) return "";
        if (html.length() <= maxLen) return html;

        int softLimit = Math.max(0, maxLen - 32);
        StringBuilder out = new StringBuilder(maxLen);
        List<String> openTags = new ArrayList<String>();
        int i = 0;
        int n = html.length();

        while (i < n && out.length() < softLimit) {
            char c = html.charAt(i);
            if (c == '<') {
                int close = html.indexOf('>', i + 1);
                if (close < 0) break;
                String tag = html.substring(i, close + 1);
                if (out.length() + tag.length() > softLimit) break;
                out.append(tag);

                String inner = tag.substring(1, tag.length() - 1).trim();
                if (!inner.isEmpty() && !inner.endsWith("/")) {
                    if (inner.startsWith("/")) {
                        String closingName = inner.substring(1).trim().toLowerCase(Locale.ROOT);
                        for (int k = openTags.size() - 1; k >= 0; k--) {
                            if (openTags.get(k).equals(closingName)) {
                                openTags.remove(k);
                                break;
                            }
                        }
                    } else {
                        int sp = inner.indexOf(' ');
                        String name = (sp > 0 ? inner.substring(0, sp) : inner).toLowerCase(Locale.ROOT);
                        if (!name.isEmpty()) {
                            openTags.add(name);
                        }
                    }
                }
                i = close + 1;
            } else if (c == '&') {
                int semi = html.indexOf(';', i + 1);
                if (semi > i && semi - i <= 10) {
                    String ent = html.substring(i, semi + 1);
                    if (out.length() + ent.length() > softLimit) break;
                    out.append(ent);
                    i = semi + 1;
                } else {
                    out.append(c);
                    i++;
                }
            } else {
                out.append(c);
                i++;
            }
        }

        out.append("...");
        for (int k = openTags.size() - 1; k >= 0; k--) {
            out.append("</").append(openTags.get(k)).append(">");
        }
        return out.toString();
    }
}
