package com.astrix.bgkeeper;

import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class TelegramCommandController {
    private final MonitorService service;
    private volatile boolean active = false;
    private Thread pollThread;
    private long nextUpdateOffset = 0L;

    public TelegramCommandController(MonitorService service) {
        this.service = service;
    }

    public synchronized void start() {
        if (active) return;
        active = true;
        pollThread = new Thread(new Runnable() {
            @Override
            public void run() {
                pollLoop();
            }
        }, "BgKeeper-TgCmdPoller");
        pollThread.setDaemon(true);
        pollThread.start();
    }

    public synchronized void stop() {
        active = false;
        TelegramSender.abortActivePoll();
        if (pollThread != null) {
            pollThread.interrupt();
            pollThread = null;
        }
    }

    public void wakeAndReload() {
        TelegramSender.abortActivePoll();
    }

    private void pollLoop() {
        String registeredForToken = "";
        boolean initializedOffset = false;
        boolean warned409 = false;

        while (active) {
            try {
                SharedPreferences prefs = PrefsHelper.getPrefs(service);
                boolean remoteEnabled = prefs.getBoolean("enable_remote_cmd", true);
                String token = prefs.getString("bot_token", "").trim();
                String authChatId = prefs.getString("chat_id", "").trim();

                if (!remoteEnabled || token.isEmpty() || authChatId.isEmpty()) {
                    Thread.sleep(4000L);
                    continue;
                }

                if (!token.equals(registeredForToken)) {
                    // Delete any active webhook so getUpdates works cleanly
                    deleteWebhookQuietly(token);
                    TelegramSender.registerBotCommands(token);
                    registeredForToken = token;
                    initializedOffset = false;
                    warned409 = false;
                }

                if (!initializedOffset) {
                    TelegramSender.UpdatesResponse initResp = TelegramSender.getUpdates(token, -1L, 1);
                    if (initResp != null && initResp.httpCode == 409) {
                        if (!warned409) {
                            warned409 = true;
                            MonitorService.appendLog("LỖI 409: Bot Token đang bị app khác ('System Update') chiếm quyền nhận lệnh! Hãy tạo Bot mới tại @BotFather.");
                        }
                        Thread.sleep(5000L);
                        continue;
                    }
                    if (initResp != null && initResp.httpCode == 200 && initResp.body != null && !initResp.body.isEmpty()) {
                        JSONObject root = new JSONObject(initResp.body);
                        JSONArray arr = root.optJSONArray("result");
                        if (arr != null && arr.length() > 0) {
                            JSONObject last = arr.optJSONObject(arr.length() - 1);
                            if (last != null) {
                                nextUpdateOffset = last.optLong("update_id", 0L) + 1L;
                            }
                        }
                        initializedOffset = true;
                    }
                }

                TelegramSender.UpdatesResponse upResp = TelegramSender.getUpdates(token, nextUpdateOffset, 20);
                if (upResp == null) {
                    Thread.sleep(2500L);
                    continue;
                }
                if (upResp.httpCode == 409) {
                    if (!warned409) {
                        warned409 = true;
                        MonitorService.appendLog("LỖI 409: Bot Token đang bị app khác chiếm getUpdates! Hãy gõ /exit trên Bot cũ hoặc tạo Bot mới ở @BotFather.");
                    }
                    Thread.sleep(5000L);
                    continue;
                }
                warned409 = false;
                String resp = upResp.body;
                if (resp == null || resp.isEmpty()) {
                    Thread.sleep(2500L);
                    continue;
                }

                JSONObject root = new JSONObject(resp);
                if (!root.optBoolean("ok", false)) {
                    Thread.sleep(3000L);
                    continue;
                }

                JSONArray results = root.optJSONArray("result");
                if (results == null) continue;

                for (int i = 0; i < results.length(); i++) {
                    JSONObject upd = results.optJSONObject(i);
                    if (upd == null) continue;
                    long uid = upd.optLong("update_id", 0L);
                    if (uid >= nextUpdateOffset) {
                        nextUpdateOffset = uid + 1L;
                    }
                    handleUpdate(upd, token, authChatId);
                }
            } catch (InterruptedException ie) {
                break;
            } catch (Throwable t) {
                try { Thread.sleep(3500L); } catch (InterruptedException ie) { break; }
            }
        }
    }

    private void handleUpdate(JSONObject upd, String token, String authChatId) {
        try {
            // 1. Inline button callback_query
            JSONObject cb = upd.optJSONObject("callback_query");
            if (cb != null) {
                String cbId = cb.optString("id", "");
                String data = cb.optString("data", "");
                JSONObject msg = cb.optJSONObject("message");
                JSONObject chat = msg != null ? msg.optJSONObject("chat") : null;
                String incomingChat = chat != null ? String.valueOf(chat.optLong("id", 0L)) : "";

                if (!authChatId.equals(incomingChat)) {
                    return; // Reject unauthorized chat
                }
                TelegramSender.answerCallbackQuery(token, cbId, "Đang thực thi: " + data);
                dispatchCallbackAction(data, token, authChatId);
                return;
            }

            // 2. Standard message / Reply keyboard button / Slash command
            JSONObject msg = upd.optJSONObject("message");
            if (msg == null) return;
            JSONObject chat = msg.optJSONObject("chat");
            String incomingChat = chat != null ? String.valueOf(chat.optLong("id", 0L)) : "";
            if (!authChatId.equals(incomingChat)) {
                MonitorService.appendLog("[TG] Bỏ qua lệnh từ Chat ID khác (" + incomingChat + " != " + authChatId + ")");
                return;
            }

            String text = msg.optString("text", "").trim();
            if (text.isEmpty()) return;

            MonitorService.appendLog("[Lệnh TG] " + text);
            dispatchCommand(text, token, authChatId);
        } catch (Throwable t) {
            MonitorService.appendLog("Lỗi xử lý lệnh TG: " + t.getMessage());
        }
    }

    private void dispatchCallbackAction(String data, String token, String chatId) {
        if (data == null || data.isEmpty()) return;
        MonitorService.appendLog("[Nút TG] " + data);
        if ("refresh_tabs".equals(data)) {
            sendTabsManager(token, chatId);
        } else if (data.startsWith("float:")) {
            handleTabControl("float", data.substring(6), null, token, chatId);
        } else if (data.startsWith("bf_restart:")) {
            handleTabControl("restart", data.substring(11), RobloxLauncher.BLOX_FRUITS_PLACE_ID, token, chatId);
        } else if (data.startsWith("bf:")) {
            handleTabControl("open", data.substring(3), RobloxLauncher.BLOX_FRUITS_PLACE_ID, token, chatId);
        } else if (data.startsWith("open:")) {
            handleTabControl("open", data.substring(5), null, token, chatId);
        } else if (data.startsWith("restart:")) {
            handleTabControl("restart", data.substring(8), null, token, chatId);
        } else if (data.startsWith("stop:")) {
            handleTabControl("stop", data.substring(5), null, token, chatId);
        } else if ("shot_grid".equals(data)) {
            service.triggerImmediateCapture("roblox_grid");
        }
    }

    private void dispatchCommand(String rawText, String token, String chatId) {
        // Map Reply Keyboard Vietnamese buttons to commands
        if (rawText.contains("Thu nhỏ cửa sổ") || rawText.contains("Xếp cửa sổ")) {
            handleTabControl("float", "all", null, token, chatId);
            return;
        }
        if (rawText.contains("Blox Fruits") && (rawText.contains("Mở") || rawText.contains("Vào") || rawText.contains("🍈"))) {
            handleTabControl("open", "all", RobloxLauncher.BLOX_FRUITS_PLACE_ID, token, chatId);
            return;
        }
        if (rawText.contains("Chụp 4 Tab")) {
            service.triggerImmediateCapture("roblox_grid");
            return;
        }
        if (rawText.contains("Chụp từng Tab")) {
            service.triggerImmediateCapture("roblox_each");
            return;
        }
        if (rawText.contains("Chụp toàn màn")) {
            service.triggerImmediateCapture("root");
            return;
        }
        if (rawText.contains("Thông tin máy")) {
            sendFullStatus(token, chatId);
            return;
        }
        if (rawText.contains("Quản lý Tab")) {
            sendTabsManager(token, chatId);
            return;
        }
        if (rawText.contains("Tối ưu RAM")) {
            SharedPreferences p = PrefsHelper.getPrefs(service);
            runRemoteFpsAndOomOptimize(p.getInt("target_fps", 12), token, chatId);
            return;
        }
        if (rawText.contains("Tạm dừng đẩy")) {
            service.setAutoPushPaused(true);
            TelegramSender.sendMessage(token, chatId, "⏸ <b>Đã tạm dừng</b> tự động gửi ảnh định kỳ.\n<i>(Bot vẫn thức 24/7 để nhận lệnh điều khiển từ xa — gõ /resume để bật lại).</i>");
            return;
        }
        if (rawText.contains("Tiếp tục đẩy")) {
            service.setAutoPushPaused(false);
            TelegramSender.sendMessage(token, chatId, "▶️ <b>Đã bật lại</b> tự động đẩy ảnh theo chu kỳ!");
            return;
        }

        String[] parts = rawText.split("\\s+", 3);
        String cmd = parts[0].toLowerCase(Locale.ROOT);
        int atIdx = cmd.indexOf('@');
        if (atIdx > 0) {
            cmd = cmd.substring(0, atIdx);
        }

        switch (cmd) {
            case "/start":
            case "/menu":
            case "/help":
                sendHelpMenu(token, chatId);
                break;

            case "/shot":
            case "/pic":
                service.triggerImmediateCapture("roblox_grid");
                break;

            case "/each":
                service.triggerImmediateCapture("roblox_each");
                break;

            case "/screen":
                service.triggerImmediateCapture("root");
                break;

            case "/status":
            case "/info":
                sendFullStatus(token, chatId);
                break;

            case "/tab":
            case "/tabs":
                sendTabsManager(token, chatId);
                break;

            case "/bf":
            case "/bloxfruits":
            case "/bloxfruit":
            case "/blf":
                handleBloxFruitsCommand(rawText, token, chatId);
                break;

            case "/float":
            case "/mini":
            case "/window":
                handleFloatCommand(parts, token, chatId);
                break;

            case "/open":
                handleTabControl("open", parts.length >= 2 ? parts[1] : "all",
                        parts.length >= 3 ? parts[2] : null, token, chatId);
                break;

            case "/openall":
                handleTabControl("open", "all", parts.length >= 2 ? parts[1] : null, token, chatId);
                break;

            case "/restart":
                handleTabControl("restart", parts.length >= 2 ? parts[1] : "all",
                        parts.length >= 3 ? parts[2] : null, token, chatId);
                break;

            case "/stopgame":
            case "/close":
                handleTabControl("stop", parts.length >= 2 ? parts[1] : "all", null, token, chatId);
                break;

            case "/join":
            case "/rejoin":
                if (parts.length < 3) {
                    TelegramSender.sendMessage(token, chatId,
                            "ℹ️ <b>Cú pháp:</b>\n<code>/join &lt;số_tab|all&gt; &lt;PlaceID_hoặc_Link_VIP&gt;</code>\n\nVí dụ:\n<code>/join 2 2753915549</code>\n<code>/join all https://www.roblox.com/share?code=...&amp;type=Server</code>");
                } else {
                    handleTabControl("restart", parts[1], parts[2], token, chatId);
                }
                break;

            case "/setplace":
                handleSetDefaultPlace(rawText, token, chatId);
                break;

            case "/fps":
                int fps = 12;
                if (parts.length >= 2) {
                    try { fps = Integer.parseInt(parts[1]); } catch (Throwable ignored) {}
                } else {
                    fps = PrefsHelper.getPrefs(service).getInt("target_fps", 12);
                }
                runRemoteFpsAndOomOptimize(fps, token, chatId);
                break;

            case "/interval":
                if (parts.length < 2) {
                    int cur = PrefsHelper.getPrefs(service).getInt("interval_sec", 30);
                    TelegramSender.sendMessage(token, chatId, "⏱ Chu kỳ hiện tại: <b>" + cur + " giây</b>.\nĐổi bằng lệnh: <code>/interval 20</code>");
                } else {
                    try {
                        int sec = Math.max(5, Math.min(86400, Integer.parseInt(parts[1])));
                        service.updateIntervalLive(sec);
                        TelegramSender.sendMessage(token, chatId, "✅ Đã cập nhật chu kỳ đẩy ảnh tự động thành <b>" + sec + " giây</b>!");
                    } catch (Throwable e) {
                        TelegramSender.sendMessage(token, chatId, "⚠️ Số giây không hợp lệ. Ví dụ: <code>/interval 30</code>");
                    }
                }
                break;

            case "/pause":
                service.setAutoPushPaused(true);
                TelegramSender.sendMessage(token, chatId, "⏸ <b>Đã tạm dừng</b> tự động gửi ảnh định kỳ. Gõ /resume để tiếp tục.");
                break;

            case "/resume":
                service.setAutoPushPaused(false);
                TelegramSender.sendMessage(token, chatId, "▶️ <b>Đã tiếp tục</b> tự động gửi ảnh định kỳ!");
                break;

            default:
                if (tryHandleNaturalBloxFruitsCommand(rawText, token, chatId)) {
                    break;
                }
                if (rawText.startsWith("/")) {
                    TelegramSender.sendMessage(token, chatId, "❓ Lệnh không nhận diện được. Gõ /menu để mở bảng điều khiển hoặc /bf để vào Blox Fruits.");
                }
                break;
        }
    }

    private void handleBloxFruitsCommand(String rawText, String token, String chatId) {
        String[] tokens = rawText.trim().split("\\s+");
        String action = "open";
        String targetSpec = "all";
        String placeArg = RobloxLauncher.BLOX_FRUITS_PLACE_ID;

        int i = 1;
        if (i < tokens.length) {
            String t1 = tokens[i].toLowerCase(Locale.ROOT);
            if ("restart".equals(t1) || "rejoin".equals(t1) || "rs".equals(t1)) {
                action = "restart";
                i++;
            }
        }
        if (i < tokens.length) {
            String tok = tokens[i].trim();
            String low = tok.toLowerCase(Locale.ROOT);
            if ("sea1".equals(low) || "s1".equals(low) || "sea2".equals(low) || "s2".equals(low)
                    || "sea3".equals(low) || "s3".equals(low) || "vip".equals(low)
                    || tok.startsWith("http://") || tok.startsWith("https://") || tok.startsWith("roblox://")) {
                placeArg = tok;
            } else {
                targetSpec = tok;
                i++;
                if (i < tokens.length) {
                    placeArg = tokens[i].trim();
                }
            }
        }
        handleTabControl(action, targetSpec, placeArg, token, chatId);
    }

    private void handleFloatCommand(String[] parts, String token, String chatId) {
        String arg = parts.length >= 2 ? parts[1].trim().toLowerCase(Locale.ROOT) : "all";
        if ("on".equals(arg) || "bat".equals(arg) || "bật".equals(arg)) {
            PrefsHelper.getPrefs(service).edit().putBoolean("auto_freeform_home", true).commit();
            TelegramSender.sendMessage(token, chatId, "🪟 <b>Đã BẬT</b> chế độ tự thu nhỏ thành cửa sổ nổi 2×2 trên màn hình chính khi mở Roblox.");
            return;
        }
        if ("off".equals(arg) || "tat".equals(arg) || "tắt".equals(arg)) {
            PrefsHelper.getPrefs(service).edit().putBoolean("auto_freeform_home", false).commit();
            TelegramSender.sendMessage(token, chatId, "📱 <b>Đã TẮT</b> tự thu nhỏ cửa sổ nổi (Roblox sẽ mở toàn màn hình).");
            return;
        }
        handleTabControl("float", arg, null, token, chatId);
    }

    private boolean tryHandleNaturalBloxFruitsCommand(String rawText, String token, String chatId) {
        if (rawText == null || rawText.startsWith("/")) return false;
        String low = rawText.toLowerCase(Locale.ROOT);
        if (low.contains("thu nhỏ") || low.contains("thu nho") || low.contains("cửa sổ nổi") || low.contains("cua so noi")) {
            String targetSpec = "all";
            Matcher m = Pattern.compile("\\b([1-9])\\b").matcher(low);
            StringBuilder nums = new StringBuilder();
            while (m.find()) {
                if (nums.length() > 0) nums.append(",");
                nums.append(m.group(1));
            }
            if (nums.length() > 0 && !low.contains("tất cả") && !low.contains("all")) {
                targetSpec = nums.toString();
            }
            handleTabControl("float", targetSpec, null, token, chatId);
            return true;
        }
        boolean mentionsBf = low.contains("blox fruit") || low.contains("bloxfruit")
                || low.contains("blox futf") || low.contains("bloxfutf")
                || low.contains("blox fut") || low.matches(".*\\bbf\\b.*");
        boolean mentionsAction = low.contains("mở") || low.contains("mo ") || low.startsWith("mo ")
                || low.contains("vào") || low.contains("vao ") || low.startsWith("vao ")
                || low.contains("open") || low.contains("join") || low.contains("chạy") || low.contains("chay ");
        if (!mentionsBf || !mentionsAction) {
            return false;
        }

        String action = (low.contains("restart") || low.contains("khởi động lại") || low.contains("rejoin"))
                ? "restart" : "open";
        String placeArg = RobloxLauncher.BLOX_FRUITS_PLACE_ID;
        if (low.contains("sea 2") || low.contains("sea2")) {
            placeArg = RobloxLauncher.BLOX_FRUITS_SEA2_ID;
        } else if (low.contains("sea 3") || low.contains("sea3")) {
            placeArg = RobloxLauncher.BLOX_FRUITS_SEA3_ID;
        }

        // Extract optional tab numbers (ignore sea 2/3 digits)
        String cleaned = low.replaceAll("sea\\s*[123]", " ");
        String targetSpec = "all";
        if (!cleaned.contains("tất cả") && !cleaned.contains("tat ca") && !cleaned.contains("all")) {
            Matcher m = Pattern.compile("\\b([1-9])\\b").matcher(cleaned);
            StringBuilder nums = new StringBuilder();
            while (m.find()) {
                if (nums.length() > 0) nums.append(",");
                nums.append(m.group(1));
            }
            if (nums.length() > 0) {
                targetSpec = nums.toString();
            }
        }
        handleTabControl(action, targetSpec, placeArg, token, chatId);
        return true;
    }

    private void sendHelpMenu(String token, String chatId) {
        String html = "<b>🎛 BẢNG ĐIỀU KHIỂN TỪ XA — ROBLOX BG KEEPER</b>\n\n"
                + "<b>🍈 Mở nhanh &amp; Tự vào Blox Fruits:</b>\n"
                + "• <code>/bf</code> hoặc <code>/bf all</code> — Mở tất cả 4 bản Roblox → tự vào Blox Fruits\n"
                + "• <code>/bf 2</code> hoặc <code>/bf 2,3,4</code> — Mở đúng bản chỉ định → Blox Fruits\n"
                + "• <code>/bf all sea2</code> | <code>/bf all sea3</code> — Vào thẳng Sea 2 / Sea 3\n"
                + "• <code>/bf restart all</code> — Khởi động lại tất cả → Blox Fruits\n"
                + "• <code>/float</code> | <code>/float on|off</code> — Thu nhỏ &amp; xếp lưới cửa sổ nổi 2×2 trên Home\n"
                + "• Hoặc nhắn trực tiếp: <i>\"mở roblox vào blox fruits\"</i> / <i>\"thu nhỏ cửa sổ\"</i>\n\n"
                + "<b>📸 Chụp &amp; Theo dõi:</b>\n"
                + "• /shot — Chụp ngay ảnh ghép lưới 4 tab Roblox\n"
                + "• /each — Chụp tách riêng từng ảnh mỗi tab\n"
                + "• /screen — Chụp toàn màn hình điện thoại\n"
                + "• /status — Báo cáo Pin, Nhiệt độ CPU/Pin, RAM, IP\n\n"
                + "<b>🎮 Điều khiển 4 Tab Roblox (Root):</b>\n"
                + "• /tabs — Xem &amp; bấm nút Mở / Vào BF / Restart / Tắt từng tab\n"
                + "• <code>/open 1</code> hoặc <code>/open all</code> — Mở tab\n"
                + "• <code>/restart 2</code> hoặc <code>/restart all</code> — Khởi động lại tab\n"
                + "• <code>/stopgame 3</code> hoặc <code>/stopgame all</code> — Đóng tab\n"
                + "• <code>/join &lt;số|all&gt; &lt;PlaceID|Link_VIP&gt;</code> — Vào thẳng game bất kỳ\n"
                + "• <code>/setplace &lt;PlaceID|Link_VIP|clear&gt;</code> — Lưu server mặc định\n\n"
                + "<b>⚙️ Hệ thống &amp; Tối ưu:</b>\n"
                + "• <code>/fps 12</code> — Hạ FPS FastFlags &amp; khoá OOM -900\n"
                + "• <code>/interval 30</code> — Đổi chu kỳ tự gửi (giây)\n"
                + "• /pause | /resume — Tạm dừng / Bật lại tự gửi ảnh";

        String replyKeyboard = "{"
                + "\"keyboard\":["
                + "[{\"text\":\"🍈 Mở All → Blox Fruits\"},{\"text\":\"🪟 Thu nhỏ cửa sổ\"}],"
                + "[{\"text\":\"🎮 Quản lý Tab\"},{\"text\":\"📸 Chụp 4 Tab\"}],"
                + "[{\"text\":\"🖼 Chụp từng Tab\"},{\"text\":\"📊 Thông tin máy\"}],"
                + "[{\"text\":\"⚡ Tối ưu RAM/OOM\"},{\"text\":\"📱 Chụp toàn màn\"}],"
                + "[{\"text\":\"⏸ Tạm dừng đẩy\"},{\"text\":\"▶ Tiếp tục đẩy\"}]"
                + "],"
                + "\"resize_keyboard\":true,"
                + "\"is_persistent\":true"
                + "}";

        TelegramSender.sendMessageWithMarkup(token, chatId, html, replyKeyboard);
    }

    private void sendFullStatus(String token, String chatId) {
        SharedPreferences p = PrefsHelper.getPrefs(service);
        DeviceInfoCollector.Snapshot snap = DeviceInfoCollector.collect(service, true);
        String base = DeviceInfoCollector.toTelegramHtml(snap, p.getString("device_tag", ""));
        String place = p.getString("default_place_url", "");
        String extra = "\n\n⚙️ <b>Cấu hình dịch vụ:</b>\n"
                + "• Tự động gửi: <b>" + (service.isAutoPushPaused() ? "⏸ Đang tạm dừng" : ("▶️ Mỗi " + p.getInt("interval_sec", 30) + "s")) + "</b>\n"
                + "• Chế độ ảnh: <code>" + PrefsHelper.escapeHtml(p.getString("capture_mode", "roblox_grid")) + "</code>\n"
                + "• Tab kết nối Hook: <b>" + RobloxFrameBroker.getConnectedCount() + " tab</b>\n"
                + "• Server mặc định: <code>" + (place.isEmpty() ? "(Chưa đặt)" : PrefsHelper.escapeHtml(place)) + "</code>";
        TelegramSender.sendMessage(token, chatId, base + extra);
    }

    private void deleteWebhookQuietly(String token) {
        try {
            java.net.URL u = new java.net.URL("https://api.telegram.org/bot" + token + "/deleteWebhook");
            javax.net.ssl.HttpsURLConnection c = (javax.net.ssl.HttpsURLConnection) u.openConnection();
            c.setConnectTimeout(8000);
            c.setReadTimeout(8000);
            c.getResponseCode();
            c.disconnect();
        } catch (Throwable ignored) {
        }
    }

    private Map<String, String> queryRunningRobloxMapRoot() {
        Map<String, String> map = new HashMap<String, String>();
        Process p = null;
        try {
            String cmd = "for d in /proc/[0-9]*; do "
                    + "[ -r \"$d/cmdline\" ] || continue; "
                    + "pkg=$(tr '\\0' ' ' < \"$d/cmdline\" 2>/dev/null | awk '{print $1}'); "
                    + "case \"$pkg\" in com.roblox.*) "
                    + "  case \"$pkg\" in *:*) continue ;; esac; "
                    + "  pid=${d#/proc/}; "
                    + "  rss=$(awk '/VmRSS/{printf \"%.0f\", $2/1024}' \"$d/status\" 2>/dev/null); "
                    + "  oom=$(cat \"$d/oom_score_adj\" 2>/dev/null); "
                    + "  echo \"$pkg|PID:$pid • ${rss:-0}MB • OOM:${oom:-0}\";; "
                    + "esac; done";
            p = Runtime.getRuntime().exec(new String[]{"su", "-c", cmd});
            try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                String line;
                while ((line = br.readLine()) != null) {
                    int idx = line.indexOf('|');
                    if (idx > 0) {
                        map.put(line.substring(0, idx).trim(), line.substring(idx + 1).trim());
                    }
                }
            }
            p.waitFor();
        } catch (Throwable ignored) {
        } finally {
            if (p != null) p.destroy();
        }
        return map;
    }

    private void sendTabsManager(String token, String chatId) {
        List<RobloxLauncher.RobloxApp> installed = RobloxLauncher.getSortedInstalledRobloxApps(service);
        Map<String, String> running = queryRunningRobloxMapRoot();
        SharedPreferences prefs = PrefsHelper.getPrefs(service);
        String defPlace = prefs.getString("default_place_url", "");

        if (installed.isEmpty()) {
            TelegramSender.sendMessage(token, chatId, "⚠️ Không tìm thấy bản Roblox (`com.roblox.*`) nào được cài trên máy.");
            return;
        }

        StringBuilder sb = new StringBuilder();
        sb.append("<b>🎮 QUẢN LÝ CÁC TAB ROBLOX (").append(running.size()).append("/").append(installed.size()).append(" ĐANG CHẠY)</b>\n");
        if (!defPlace.isEmpty()) {
            sb.append("🔗 Server mặc định: <code>").append(PrefsHelper.escapeHtml(defPlace)).append("</code>\n");
        }
        sb.append("\n");

        JSONArray rows = new JSONArray();
        for (int i = 0; i < installed.size(); i++) {
            RobloxLauncher.RobloxApp app = installed.get(i);
            int num = app.index;
            String runInfo = running.get(app.packageName);
            if (runInfo != null) {
                sb.append("<b>#").append(num).append(" ").append(PrefsHelper.escapeHtml(app.label))
                  .append("</b> 🟢 <code>").append(PrefsHelper.escapeHtml(app.packageName))
                  .append("</code>\n   └ <code>").append(PrefsHelper.escapeHtml(runInfo)).append("</code>\n");
            } else {
                sb.append("<b>#").append(num).append(" ").append(PrefsHelper.escapeHtml(app.label))
                  .append("</b> ⚪ <code>").append(PrefsHelper.escapeHtml(app.packageName))
                  .append("</code> (Đang tắt)\n");
            }

            try {
                JSONArray row = new JSONArray();
                row.put(new JSONObject().put("text", "▶ #" + num).put("callback_data", "open:" + num));
                row.put(new JSONObject().put("text", "🍈 BF #" + num).put("callback_data", "bf:" + num));
                row.put(new JSONObject().put("text", "🔄 #" + num).put("callback_data", "restart:" + num));
                row.put(new JSONObject().put("text", "🛑 #" + num).put("callback_data", "stop:" + num));
                rows.put(row);
            } catch (Throwable ignored) {}
        }

        try {
            JSONArray bfRow = new JSONArray();
            bfRow.put(new JSONObject().put("text", "🍈 Mở All → Blox Fruits").put("callback_data", "bf:all"));
            bfRow.put(new JSONObject().put("text", "🪟 Xếp cửa sổ Home").put("callback_data", "float:all"));
            rows.put(bfRow);

            JSONArray allRow = new JSONArray();
            allRow.put(new JSONObject().put("text", "🚀 Mở tất cả").put("callback_data", "open:all"));
            allRow.put(new JSONObject().put("text", "🔄 Restart tất cả").put("callback_data", "restart:all"));
            allRow.put(new JSONObject().put("text", "🛑 Tắt tất cả").put("callback_data", "stop:all"));
            rows.put(allRow);

            JSONArray utilRow = new JSONArray();
            utilRow.put(new JSONObject().put("text", "📸 Chụp 4 Tab").put("callback_data", "shot_grid"));
            utilRow.put(new JSONObject().put("text", "↻ Làm mới").put("callback_data", "refresh_tabs"));
            rows.put(utilRow);

            JSONObject markup = new JSONObject().put("inline_keyboard", rows);
            TelegramSender.sendMessageWithMarkup(token, chatId, sb.toString(), markup.toString());
        } catch (Throwable t) {
            TelegramSender.sendMessage(token, chatId, sb.toString());
        }
    }

    private void handleSetDefaultPlace(String rawText, String token, String chatId) {
        String[] parts = rawText.split("\\s+", 2);
        SharedPreferences prefs = PrefsHelper.getPrefs(service);
        if (parts.length < 2 || parts[1].trim().isEmpty()) {
            String cur = prefs.getString("default_place_url", "");
            TelegramSender.sendMessage(token, chatId,
                    "🔗 Server mặc định hiện tại: <code>" + (cur.isEmpty() ? "(Trống)" : PrefsHelper.escapeHtml(cur))
                    + "</code>\n\nĐặt mới: <code>/setplace 2753915549</code> (Blox Fruits) hoặc dán link VIP server.\nXoá: <code>/setplace clear</code>");
            return;
        }
        String arg = parts[1].trim();
        if ("clear".equalsIgnoreCase(arg) || "off".equalsIgnoreCase(arg)) {
            prefs.edit().putString("default_place_url", "").commit();
            TelegramSender.sendMessage(token, chatId, "✅ Đã xoá PlaceID / Link VIP mặc định.");
            return;
        }
        String validUri = RobloxLauncher.resolvePlaceOrPreset(arg, "");
        if (validUri == null) {
            TelegramSender.sendMessage(token, chatId, "⚠️ Định dạng không hợp lệ. Hãy nhập số PlaceID (VD: <code>2753915549</code>), <code>bf</code> hoặc link <code>https://www.roblox.com/...</code>");
            return;
        }
        prefs.edit().putString("default_place_url", arg).commit();
        TelegramSender.sendMessage(token, chatId, "✅ Đã lưu server mặc định:\n<code>" + PrefsHelper.escapeHtml(arg) + "</code>\nTừ giờ lệnh Mở / Restart tab sẽ tự vào thẳng server này!");
    }

    private void handleTabControl(String action, String targetSpec, String customPlaceOrUrl, String token, String chatId) {
        RobloxLauncher.ActionResult res = RobloxLauncher.executeAction(service, action, targetSpec, customPlaceOrUrl);
        if (res.ok) {
            String verb = "stop".equals(action) ? "🛑 Đã tắt"
                    : ("float".equals(action) ? "🪟 Đã thu nhỏ thành cửa sổ nổi trên Home cho"
                    : ("restart".equals(action) ? "🔄 Đã khởi động lại" : "▶️ Đã mở"));
            StringBuilder msg = new StringBuilder();
            msg.append("<b>").append(verb).append(" ").append(res.targets.size()).append(" bản Roblox:</b>\n");
            for (RobloxLauncher.RobloxApp app : res.targets) {
                msg.append("• <b>#").append(app.index).append(" ").append(PrefsHelper.escapeHtml(app.label))
                   .append("</b> (<code>").append(PrefsHelper.escapeHtml(app.packageName)).append("</code>)\n");
            }
            if (!"stop".equals(action) && res.deepLinkUri != null) {
                msg.append("🍈 Tự động vào: <b>").append(PrefsHelper.escapeHtml(RobloxLauncher.describeTargetGame(res.deepLinkUri))).append("</b>\n");
                msg.append("🔗 <code>").append(PrefsHelper.escapeHtml(res.deepLinkUri)).append("</code>\n");
            }
            if (res.freeformApplied) {
                msg.append("🪟 Đã sắp xếp dạng <b>cửa sổ nổi 2×2</b> trên màn hình chính.");
            }
            TelegramSender.sendMessage(token, chatId, msg.toString());
        } else {
            TelegramSender.sendMessage(token, chatId, "⚠️ " + PrefsHelper.escapeHtml(res.message));
        }
    }

    private void runRemoteFpsAndOomOptimize(int fps, String token, String chatId) {
        int safeFps = Math.max(5, Math.min(120, fps));
        PrefsHelper.getPrefs(service).edit().putInt("target_fps", safeFps).commit();

        String script =
                "/system/bin/device_config set_sync_disabled_for_tests persistent >/dev/null 2>&1; "
                + "/system/bin/device_config put activity_manager max_phantom_processes 2147483647 >/dev/null 2>&1; "
                + "/system/bin/device_config put activity_manager use_compaction false >/dev/null 2>&1; "
                + "settings put global cached_apps_freezer disabled >/dev/null 2>&1; "
                + "JSON='{\"DFIntTaskSchedulerTargetFps\":" + safeFps + ","
                + "\"FFlagDebugDisableTelemetryEphemeralCounter\":true,"
                + "\"FFlagDebugDisableTelemetryEventIngest\":true,"
                + "\"FIntRomarkStartWithGraphicQualityLevel\":1,"
                + "\"DFFlagTextureQualityOverrideEnabled\":true,"
                + "\"DFIntTextureQualityOverride\":0,"
                + "\"FIntFRMMinGrassDistance\":0,"
                + "\"FIntFRMMaxGrassDistance\":0,"
                + "\"FFlagGlobalWindRendering\":false}'; "
                + "applied=0; "
                + "for pkg in $(pm list packages | sed 's/^package://' | grep '^com\\.roblox\\.'); do "
                + "  dumpsys deviceidle whitelist +$pkg >/dev/null 2>&1; "
                + "  cmd appops set $pkg RUN_IN_BACKGROUND allow >/dev/null 2>&1; "
                + "  cmd appops set $pkg RUN_ANY_IN_BACKGROUND allow >/dev/null 2>&1; "
                + "  if [ -d \"/data/data/$pkg\" ]; then "
                + "    u=$(stat -c '%u' \"/data/data/$pkg\"); g=$(stat -c '%g' \"/data/data/$pkg\"); "
                + "    for rel in files/ClientSettings files/exe/ClientSettings; do "
                + "      mkdir -p \"/data/data/$pkg/$rel\"; "
                + "      printf '%s\\n' \"$JSON\" > \"/data/data/$pkg/$rel/ClientAppSettings.json\"; "
                + "      chmod 0644 \"/data/data/$pkg/$rel/ClientAppSettings.json\"; "
                + "    done; "
                + "    chown -R $u:$g \"/data/data/$pkg/files\" 2>/dev/null; "
                + "    applied=$((applied+1)); "
                + "  fi; "
                + "done; "
                + "locked=0; "
                + "for d in /proc/[0-9]*; do "
                + "  [ -r \"$d/cmdline\" ] || continue; "
                + "  p=$(tr '\\0' ' ' < \"$d/cmdline\" 2>/dev/null | awk '{print $1}'); "
                + "  case \"$p\" in com.roblox.*) echo -900 > \"$d/oom_score_adj\" 2>/dev/null; locked=$((locked+1));; esac; "
                + "done; "
                + "echo \"$applied|$locked\"";

        Process p = null;
        try {
            p = Runtime.getRuntime().exec(new String[]{"su", "-c", script});
            String line = "";
            try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                String l;
                while ((l = br.readLine()) != null) line = l.trim();
            }
            int code = p.waitFor();
            if (code == 0 && line.contains("|")) {
                String[] sp = line.split("\\|");
                TelegramSender.sendMessage(token, chatId,
                        "⚡ <b>Đã tối ưu hệ thống thành công!</b>\n"
                        + "• Cấu hình FastFlags (<b>" + safeFps + " FPS</b> + Low RAM): <b>" + sp[0] + " bản Roblox</b>\n"
                        + "• Đã khoá <code>oom_score_adj = -900</code>: <b>" + sp[1] + " tiến trình đang chạy</b>\n"
                        + "• Đã tắt Cached App Freezer &amp; giới hạn Phantom Process.");
            } else {
                TelegramSender.sendMessage(token, chatId, "⚠️ Không thể thực thi tối ưu qua Root (mã " + code + ").");
            }
        } catch (Throwable t) {
            TelegramSender.sendMessage(token, chatId, "⚠️ Lỗi: " + PrefsHelper.escapeHtml(t.getMessage()));
        } finally {
            if (p != null) p.destroy();
        }
    }
}
