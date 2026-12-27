# KhoPhim — Cloudstream Extension Provider

Extension độc lập dành cho **Cloudstream 3**, tích hợp trực tiếp **KhoPhim Publisher API v1** (`https://kp.streamhub.solutions/publisher`, tài liệu chính thức tại `https://khophim.top/tai-lieu-api`).

- **Độc lập hoàn toàn:** Build thành gói `KhoPhim.cs3` riêng biệt, không phụ thuộc và không yêu cầu cài đặt `Nguồn C`, `KKPhim` hay `VSMOV`.
- **Đầy đủ 8 danh mục trang chủ chuẩn:** Phim lẻ, Phim bộ, TV Shows, Hoạt hình, Phim Việt Nam, Phim Trung Quốc, Phim Hàn Quốc, Phim Âu Mỹ.
- **Hỗ trợ đa âm thanh & mùa phim:** Tự động phân tách tab `Lồng tiếng`, `Thuyết minh`, `Phụ đề` (Vietsub), giữ nguyên `episode_label`, sắp xếp theo `order_index` và hiển thị các mùa khác (`other_seasons`) ở mục đề xuất.
- **Embed Resolver & Stream Proxy chuyên biệt:** Tự động lấy `embed_url` ký mới khi phát (không giữ link hết hạn 5 phút), giải mã playlist `ENC1:` (`SHA-256` + XOR), bóc tách segment PNG `tsXd` / `OBF1` và tự động failover sang luồng MPEG-TS sạch (`clean` / `b2`) hoặc HTTPS trực tiếp khi truyền hình ảnh qua Chromecast (`isCasting = true`).

---

## 1. Hướng dẫn Cài đặt trên Cloudstream

### Cách 1: Cài từ kho lưu trữ Lotus Stream (Khuyên dùng)

1. Mở ứng dụng **Cloudstream** → **Cài đặt** (*Settings*) → **Tiện ích mở rộng** (*Extensions*) → **Thêm kho lưu trữ** (*Add repository*).
2. Nhập đường dẫn kho lưu trữ:

```text
https://raw.githubusercontent.com/khanh71/cs3/main/repo.json
```

3. Mở kho **Lotus Stream**, tìm **KhoPhim** và bấm **Tải xuống** để cài đặt riêng nguồn `KhoPhim`.

### Cách 2: Cài đặt trực tiếp từ file `KhoPhim.cs3` cục bộ

1. Build hoặc tải file `KhoPhim/build/KhoPhim.cs3`.
2. Chép file `KhoPhim.cs3` vào điện thoại / Android TV.
3. Mở file bằng **Cloudstream** (hoặc dùng trình quản lý plugin cục bộ của Cloudstream) để cài đặt độc lập.

---

## 2. Cấu hình API Key (Tuỳ chọn)

Mặc định, extension tự động phát hiện và sử dụng khóa công khai (`pk_live_*`) được công bố trên trang tài liệu chính thức `https://khophim.top/tai-lieu-api` mà **không hardcode khóa bí mật trong mã nguồn**.

Nếu bạn có khóa Publisher API riêng:

- **Trong ứng dụng Cloudstream (Runtime):**
  Vào **Cài đặt** → **Tiện ích mở rộng** → bấm biểu tượng **⚙️ Cài đặt** bên cạnh plugin **KhoPhim** → nhập `Publisher API Key` (và `API Base URL` nếu cần) → bấm **Lưu**. Khóa được lưu cục bộ trong `SharedPreferences` riêng của ứng dụng.
- **Khi tự build từ mã nguồn (Build-time — không commit vào Git):**
  Cấu hình một trong các cách sau:
  - Thêm vào `local.properties` (đã nằm trong `.gitignore`):
    ```properties
    khophim.api.key=pk_live_your_key_here
    ```
  - Hoặc truyền biến môi trường `KHOPHIM_API_KEY` / `PUBLISHER_API_KEY`.
  - Hoặc truyền tham số Gradle `-PkhophimApiKey=...`.

---

## 3. Lệnh Build & Kiểm thử Độc lập

Chạy tại thư mục gốc repository:

```powershell
# Chỉ build riêng file KhoPhim.cs3
.\gradlew.bat :KhoPhim:make --no-daemon

# Chạy bộ kiểm thử tích hợp & playback của KhoPhim
.\gradlew.bat :KhoPhim:testDebugUnitTest --no-daemon

# Build toàn bộ các nguồn và cập nhật build/plugins.json
.\gradlew.bat make makePluginsJson --no-daemon
```

Sau khi build thành công, file cài đặt nằm tại: `KhoPhim/build/KhoPhim.cs3`.
