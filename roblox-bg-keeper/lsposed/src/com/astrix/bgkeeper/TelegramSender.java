package com.astrix.bgkeeper;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.InputStream;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import javax.net.ssl.HttpsURLConnection;

public final class TelegramSender {
    private TelegramSender() {}

    public static final class SendResult {
        public final boolean ok;
        public final String detail;

        public SendResult(boolean ok, String detail) {
            this.ok = ok;
            this.detail = detail;
        }
    }

    public static SendResult sendPhoto(String botToken, String chatId, byte[] jpegBytes, String htmlCaption) {
        if (botToken == null || botToken.trim().isEmpty() || chatId == null || chatId.trim().isEmpty()) {
            return new SendResult(false, "Chưa nhập Bot Token hoặc Chat ID");
        }
        String boundary = "----BgKeeperBoundary" + System.currentTimeMillis();
        HttpsURLConnection conn = null;
        try {
            URL url = new URL("https://api.telegram.org/bot" + botToken.trim() + "/sendPhoto");
            conn = (HttpsURLConnection) url.openConnection();
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(25000);
            conn.setDoOutput(true);
            conn.setUseCaches(false);
            conn.setRequestMethod("POST");
            conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);

            String safeCaption = truncateTelegramHtmlSafely(htmlCaption, 1000);

            try (DataOutputStream out = new DataOutputStream(conn.getOutputStream())) {
                writeFormField(out, boundary, "chat_id", chatId.trim());
                writeFormField(out, boundary, "parse_mode", "HTML");
                if (!safeCaption.isEmpty()) {
                    writeFormField(out, boundary, "caption", safeCaption);
                }

                out.writeBytes("--" + boundary + "\r\n");
                out.writeBytes("Content-Disposition: form-data; name=\"photo\"; filename=\"screen.jpg\"\r\n");
                out.writeBytes("Content-Type: image/jpeg\r\n\r\n");
                out.write(jpegBytes);
                out.writeBytes("\r\n--" + boundary + "--\r\n");
                out.flush();
            }

            int code = conn.getResponseCode();
            String resp = readStream(code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream());
            if (code >= 200 && code < 300) {
                return new SendResult(true, "Đã gửi ảnh (" + (jpegBytes.length / 1024) + " KB)");
            }
            return new SendResult(false, "HTTP " + code + ": " + trimError(resp));
        } catch (Throwable t) {
            return new SendResult(false, "Lỗi mạng: " + t.getMessage());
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
        HttpsURLConnection conn = null;
        try {
            URL url = new URL("https://api.telegram.org/bot" + botToken.trim() + "/sendMessage");
            conn = (HttpsURLConnection) url.openConnection();
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(20000);
            conn.setDoOutput(true);
            conn.setRequestMethod("POST");
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8");

            StringBuilder body = new StringBuilder();
            body.append("chat_id=").append(URLEncoder.encode(chatId.trim(), "UTF-8"))
                .append("&parse_mode=HTML")
                .append("&disable_web_page_preview=true")
                .append("&text=").append(URLEncoder.encode(htmlText == null ? "" : htmlText, "UTF-8"));
            if (replyMarkupJson != null && !replyMarkupJson.isEmpty()) {
                body.append("&reply_markup=").append(URLEncoder.encode(replyMarkupJson, "UTF-8"));
            }

            byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
            conn.getOutputStream().write(payload);
            conn.getOutputStream().flush();

            int code = conn.getResponseCode();
            String resp = readStream(code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream());
            if (code >= 200 && code < 300) {
                return new SendResult(true, "Đã gửi tin nhắn Telegram");
            }
            return new SendResult(false, "HTTP " + code + ": " + trimError(resp));
        } catch (Throwable t) {
            return new SendResult(false, "Lỗi mạng: " + t.getMessage());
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
            conn.getOutputStream().write(body.getBytes(StandardCharsets.UTF_8));
            conn.getOutputStream().flush();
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
                    + "{\"command\":\"shot\",\"description\":\"Chụp ngay ảnh lưới 4 tab Roblox\"},"
                    + "{\"command\":\"each\",\"description\":\"Chụp riêng từng ảnh mỗi tab Roblox\"},"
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
            conn.getOutputStream().write(body.getBytes(StandardCharsets.UTF_8));
            conn.getOutputStream().flush();
            conn.getResponseCode();
        } catch (Throwable ignored) {
        } finally {
            if (conn != null) conn.disconnect();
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
