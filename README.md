# Android Roblox AFK Suite

Bộ công cụ treo nhiều tab Roblox chạy ngầm trên Android (Root + Magisk/KernelSU + LSPosed), gồm 2 thành phần chính:

1. **[`roblox-bg-keeper`](./roblox-bg-keeper/)** — Module LSPosed + Ứng dụng bảng điều khiển + Module Magisk/KernelSU giúp giữ nhiều bản Roblox chạy ngầm, chụp riêng từng cửa sổ Roblox, tối ưu FPS/RAM và điều khiển từ xa qua Telegram Bot.
2. **[`hyperfreeform`](./hyperfreeform/)** — Module LSPosed mở khóa giới hạn số lượng cửa sổ nổi (Freeform) trên Xiaomi HyperOS / Android 16 (nâng giới hạn lên tối đa 10 cửa sổ cùng lúc).

> Tải file cài đặt đóng gói sẵn (APK & Magisk ZIP) tại trang **[Releases](../../releases)**.

---

## 1. Roblox BG Keeper (`roblox-bg-keeper`)

### Thành phần
- **LSPosed Module & Control App (`roblox-bg-lsposed.apk`, `com.astrix.bgkeeper` v2.8.0)**:
  - Hook lifecycle các bản Roblox (`com.roblox.*` — bản gốc, VNG và các bản clone `clien2..4`, `client1..4`, `clienb..d`) để giữ trạng thái hoạt động khi thoát ra nền / thu nhỏ cửa sổ nổi.
  - Chụp trực tiếp frame của từng cửa sổ Roblox qua `PixelCopy` (tự lọc ảnh đen) và fallback raw framebuffer `screencap` cực nhanh (ghép lưới động 1–10 tab hoặc gửi album `sendMediaGroup`, tự retry khi lỗi mạng/429) kèm thông số pin, nhiệt độ, RAM, trạng thái tiến trình về Telegram.
  - Giao diện cấu hình WebView (`assets/panel.html`) mở trực tiếp từ launcher icon **Roblox BG Keeper**.
  - Điều khiển 2 chiều qua Telegram Bot:
    - `/menu` — Mở bảng nút điều khiển nhanh.
    - `/bf [1..4|all] [sea2|sea3|link]` — Mở các bản Roblox và tự vào thẳng Blox Fruits.
    - `/float [1..4|all|on|off]` — Thu nhỏ & xếp cửa sổ nổi (freeform) lên màn hình chính.
    - `/tabs` — Quản lý Bật / Vào Blox Fruits / Restart / Tắt từng tab.
    - `/shot` · `/each` · `/screen` — Chụp ảnh lưới 4 tab, chụp riêng từng tab hoặc toàn màn hình.
    - `/status` — Xem Pin, Nhiệt độ, RAM và danh sách tiến trình Roblox.
    - `/join <số|all> <placeId|link>` & `/setplace` — Vào game bất kỳ hoặc lưu PlaceID / VIP Server mặc định.
    - `/fps <số>` — Áp dụng cấu hình giới hạn FPS / Low-RAM & khóa `oom_score_adj=-900`.
    - `/interval <giây>` · `/pause` · `/resume` — Chỉnh chu kỳ / tạm dừng / tiếp tục gửi báo cáo định kỳ.
- **Magisk / KernelSU Module (`roblox-bg-keeper-magisk.zip`, v1.1.0)**:
  - Tắt Android 12+ Phantom Process Killer và Android 11+ Cached App Freezer / Compaction.
  - Bật `enable_freeform_support`, `force_resizable_activities`, `enable_non_resizable_multi_window`.
  - Whitelist Doze + cấp `RUN_IN_BACKGROUND` / `RUN_ANY_IN_BACKGROUND` / `WAKE_LOCK` cho các package khớp `magisk/packages.conf`.
  - Daemon **C11 native (`bin/bgkeeperd`, `aarch64`)** quét `/proc` trực tiếp bằng syscall không fork subshell mỗi 15 giây để khóa `oom_score_adj = -900` và giải phóng cgroup freezer (tự fallback về shell trên kiến trúc khác).
  - Kèm script `magisk/apply_lowram.sh [fps]` ghi `ClientAppSettings.json` giảm tải đồ họa & giới hạn FPS (mặc định 12 FPS).

### Cài đặt nhanh
1. Flash `roblox-bg-keeper-magisk.zip` trong Magisk / KernelSU / APatch.
2. Cài `roblox-bg-lsposed.apk`.
3. Mở **LSPosed Manager** → bật module **Roblox BG Keeper** → chọn scope gồm các bản Roblox đã cài trên máy.
4. Khởi động lại máy, mở ứng dụng **Roblox BG Keeper**, nhập `Bot Token` và `Chat ID` Telegram để kích hoạt giám sát & điều khiển từ xa.

---

## 2. HyperFreeform (`hyperfreeform`)

### Chức năng
- Module LSPosed (`HyperFreeform.apk`, `vn.astrix.hyperfreeform` v1.0) hook trực tiếp `system_server` (`android`) trên Xiaomi HyperOS:
  - `com.android.server.wm.MiuiFreeFormStackDisplayStrategy`: nâng `mDefaultMaxFreeformCount`, `mDefaultMaxGameFreeformCount` và `getMaxMiuiFreeFormStackCount` lên `10`, ngăn đẩy/đóng cửa sổ cũ trong `onMiuiFreeFormStasckAdded`.
  - `com.android.server.wm.MiuiFreeFormManagerService`: trả về `null` trong `getReplaceFreeForm` khi số cửa sổ nổi hiện tại `<= 10`.

### Cài đặt nhanh
1. Cài `HyperFreeform.apk`.
2. Mở **LSPosed Manager** → bật module **HyperFreeform** → chọn scope **System Framework (`android`)**.
3. Khởi động lại máy để áp dụng giới hạn 10 cửa sổ nổi.

---

## Build từ mã nguồn (trên Android / Termux)

Yêu cầu cài sẵn: `javac` (JDK 8+), `d8`, `aapt`, `zipalign`, `apksigner`, `keytool`, `zip` và truy cập được `/system/framework/framework-res.apk` (hoặc truyền biến môi trường `FRAMEWORK_RES=/path/to/android.jar`).

```bash
# Build Roblox BG Keeper (LSPosed APK + Magisk ZIP)
cd roblox-bg-keeper
chmod +x build_all.sh
./build_all.sh
# Output: roblox-bg-keeper/dist/roblox-bg-lsposed.apk & roblox-bg-keeper-magisk.zip

# Build HyperFreeform (LSPosed APK)
cd ../hyperfreeform
chmod +x build.sh
./build.sh
# Output: hyperfreeform/dist/HyperFreeform.apk
```

Có thể tùy chỉnh keystore ký APK bằng biến môi trường: `KEYSTORE`, `KS_PASS`, `KS_ALIAS`.

## Cấu trúc thư mục

```text
android-roblox-afk-suite/
├── README.md
├── .gitignore
├── roblox-bg-keeper/
│   ├── build_all.sh
│   ├── lsposed/        # AndroidManifest, assets (panel.html, xposed_init), res, src, stubs
│   └── magisk/         # module.prop, packages.conf, bgkeeperd.c, service.sh, apply_lowram.sh
└── hyperfreeform/
    ├── build.sh
    ├── AndroidManifest.xml
    ├── assets/         # xposed_init
    ├── src/            # HookInit.java
    └── stubs/          # Xposed API compileOnly stubs
```
