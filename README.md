# Cloudstream Extension — Nguồn C (`NguonCProvider`)

Extension chính thức cho **Cloudstream 3** giúp duyệt, tìm kiếm và phát trực tiếp kho phim Vietsub, Thuyết minh, Lồng tiếng từ **Nguồn C** (`https://phim.nguonc.com`) thông qua REST API chính thức (`https://phim.nguonc.com/api`).

- **Tên hiển thị trên Cloudstream:** `Nguồn C`
- **Ngôn ngữ:** Tiếng Việt (`vi`)
- **Loại Provider:** Direct Provider (`Movie`, `TvSeries`, `Anime`, `AnimeMovie`, `AsianDrama`)
- **Định dạng đóng gói:** `.cs3` (`requiresResources = false`, tương thích Android 5.0+ / API 21+, Android TV, Google TV, Fire TV)

---

## 1. Cấu trúc dự án

```text
cloudstream-nguonc/
├── build.gradle.kts                  # Cấu hình Cloudstream Gradle Plugin & Kotlin 2.3.0
├── settings.gradle.kts               # Khai báo module NguonCProvider
├── repo.json                         # Manifest kho cài đặt Cloudstream Repository
├── dist/
│   ├── NguonCProvider.cs3            # Bản build .cs3 sẵn sàng cài đặt
│   └── plugins.json                  # Metadata plugin sinh từ Gradle
├── TEST_REPORT.md                    # Báo cáo kiểm thử thực tế & giới hạn kỹ thuật
└── NguonCProvider/
    ├── build.gradle.kts              # Cấu hình metadata extension Nguồn C
    └── src/
        ├── main/
        │   ├── AndroidManifest.xml
        │   └── kotlin/com/nguonc/
        │       ├── NguonCPlugin.kt   # Điểm vào @CloudstreamPlugin đăng ký NguonCProvider
        │       ├── NguonCProvider.kt # Triển khai Cloudstream MainAPI (Trang chủ, Tìm kiếm, Chi tiết, loadLinks)
        │       ├── NguonCApi.kt      # HTTP client bất đồng bộ, chống trùng request & LRU TTL cache
        │       ├── NguonCModels.kt   # Schema DTO Jackson cho API Nguồn C & StreamC Bootstrap
        │       ├── NguonCParser.kt   # Ánh xạ metadata, phân loại Phim lẻ/Phim bộ/Anime, gom & sắp xếp tập
        │       └── NguonCResolver.kt # Giải mã luồng phát HLS (.m3u8) từ StreamC & host bên thứ ba
        └── test/
            └── kotlin/com/nguonc/
                └── NguonCProviderTest.kt # Bộ JUnit test thực tế qua OkHttp HTTP/2 + unit test
```

---

## 2. Hướng dẫn cài đặt trên Cloudstream

### Cách 1: Cài trực tiếp file `NguonCProvider.cs3` trên điện thoại / Android TV

1. Chép file `dist/NguonCProvider.cs3` (hoặc `NguonCProvider/build/NguonCProvider.cs3`) vào bộ nhớ thiết bị Android / Android TV.
2. Đổi phần mở rộng hoặc mở trực tiếp bằng trình quản lý tệp (ví dụ **CX File Explorer**, **Files by Google**, **X-plore**) và chọn mở bằng **Cloudstream**, **hoặc** dùng tính năng cài plugin cục bộ / ADB bên dưới.
3. Khởi động lại hoặc mở mục **Nguồn phát** trên trang chủ Cloudstream và chọn **Nguồn C**.

### Cách 2: Cài đặt nhanh qua ADB (dành cho lập trình viên / Android TV cùng mạng LAN)

Kết nối thiết bị Android qua USB hoặc Wi-Fi ADB (`adb connect <IP>:5555`), sau đó chạy tại thư mục gốc dự án:

```powershell
.\gradlew.bat :NguonCProvider:deployWithAdb
```

### Cách 3: Cài đặt qua URL Repository (khi host lên GitHub)

1. Đẩy mã nguồn lên GitHub và xuất `NguonCProvider.cs3` + `plugins.json` ra nhánh `builds` (đã có sẵn workflow mẫu tại `.github/workflows/build.yml`).
3. Mở **Cloudstream → Cài đặt → Tiện ích mở rộng (Extensions) → Thêm kho lưu trữ (Add Repository)** và dán URL raw của `repo.json`:
   ```text
   https://raw.githubusercontent.com/khanh71/cs3/main/repo.json
   ```
   *(hoặc thay `main` bằng `master` nếu nhánh mặc định của bạn là `master`)*.

---

## 3. Hướng dẫn Build và Kiểm thử từ Source Code

### Yêu cầu môi trường
- **JDK:** Java 17 hoặc Java 21 (khuyến nghị JDK 21 LTS).
- **Android SDK:** `compileSdk = 35` (`platforms;android-35`).
- Khai báo đường dẫn Android SDK trong `local.properties` (ví dụ `sdk.dir=C:\\Users\\<User>\\AppData\\Local\\Android\\Sdk`) hoặc biến môi trường `ANDROID_HOME`.

### Lệnh Build `.cs3` & `plugins.json`

Trên Windows PowerShell:
```powershell
.\gradlew.bat make makePluginsJson --no-daemon
```

Trên Linux / macOS:
```bash
./gradlew make makePluginsJson --no-daemon
```

File đầu ra sau khi build:
- Extension `.cs3`: `NguonCProvider/build/NguonCProvider.cs3`
- Danh sách plugin: `build/plugins.json`

### Lệnh chạy bộ kiểm thử tự động (Unit + Live API & Playback Verification)

```powershell
.\gradlew.bat testDebugUnitTest --no-daemon
```

---

## 4. Các Endpoint API Chính Thức Đã Tích Hợp

Tất cả endpoint đã được đối chiếu trực tiếp với tài liệu chính thức `https://phim.nguonc.com/api-document` (Base URL: `https://phim.nguonc.com/api`):

| STT | Endpoint thực tế | Trạng thái | Mục đích trong Extension |
| --- | --- | --- | --- |
| 1 | `GET /films/phim-moi-cap-nhat?page={page}` | Đã tích hợp (HTTP 200) | Danh mục **Phim mới cập nhật** có phân trang |
| 2 | `GET /films/danh-sach/{slug}?page={page}` | Đã tích hợp (HTTP 200) | Danh mục `phim-bo`, `phim-le`, `tv-shows`, `hoat-hinh` |
| 3 | `GET /films/the-loai/{slug}?page={page}` | Đã tích hợp (HTTP 200) | Duyệt theo thể loại (`hoat-hinh`, `hanh-dong`, `co-trang`, `tinh-cam`, `kinh-di`, `khoa-hoc-vien-tuong`, `hinh-su`, `phim-hai`, `tam-ly`,...) |
| 4 | `GET /films/quoc-gia/{slug}?page={page}` | Đã tích hợp (HTTP 200) | Duyệt theo quốc gia (`han-quoc`, `trung-quoc`, `my`, `nhat-ban`, `viet-nam`, `thai-lan`) |
| 5 | `GET /films/nam-phat-hanh/{year}?page={page}` | Đã tích hợp (HTTP 200) | Duyệt phim theo năm phát hành *(Lưu ý: `/films/nam/{year}` không tồn tại trong tài liệu chính thức và trả về HTTP 404)* |
| 6 | `GET /films/ngon-ngu/{slug}?page={page}` | Đã tích hợp (HTTP 200) | Duyệt phim theo bản âm thanh/phụ đề: `thuyet-minh`, `long-tieng`, `vietsub` |
| 7 | `GET /films/search?keyword={keyword}&page={page}` | Đã tích hợp (HTTP 200) | Tìm kiếm theo tên tiếng Việt, không dấu, tên tiếng Anh/Romaji (`original_name`), hỗ trợ phân trang |
| 8 | `GET /film/{slug}` | Đã tích hợp (HTTP 200) | Chi tiết phim, TMDB/IMDb ID, diễn viên, đạo diễn, danh mục và danh sách server/tập phim |

---

## 5. Các Host Video & Cơ Chế Resolve Đã Kiểm Chứng

- **Hệ thống Embed chính (`*.streamc.xyz`):**
  - Các cụm máy chủ đã xác minh thực tế: `embed.streamc.xyz`, `embed1.streamc.xyz`, `embed2.streamc.xyz`, `embed10.streamc.xyz`, `embed11.streamc.xyz`, `embed12.streamc.xyz`, `embed13.streamc.xyz`, `embed14.streamc.xyz`, `embed15.streamc.xyz`, `embed18.streamc.xyz`.
  - **Luồng giải mã (`NguonCResolver`):** Giao tiếp qua HTTP/2 `POST /embed.php?hash={hash}` với action `bootstrap` để nhận token HLS nguyên bản (`playlistFormat = "hls"`, `#EXTM3U` VOD có hiệu lực 3.600 giây), hỗ trợ tự động mở phong bì mã hóa `aesgcm-v1` (`SHA-256("stream-bootstrap-v1\n" + apiUrl)`) và fallback giải mã `#ENC-AESGCM` / `data-obf` (`HMAC-SHA256("stream-derive-v1", videoHash)`).
  - **CDN phân phối Media Segment đã kiểm chứng (HTTP 200, MPEG-TS sync byte `0x47` tại offset `0` và `188`):** `*.amass15.top`, `*.amass1.top`, `*.hihihoho1.top`, `*.hihihoho3.top`.
  - **Đa máy chủ đồng thời:** Tự động phân giải song song `Vietsub #1`, `Thuyết minh #1`, `Lồng Tiếng #1` để người dùng chuyển nguồn phát ngay trong trình phát của Cloudstream.
- **Host bên thứ ba (dự phòng):** Tự động chuyển tiếp sang `loadExtractor()` tích hợp sẵn của Cloudstream nếu API trả về embed ngoài hệ thống `streamc.xyz`.

---

## 6. Những Giới Hạn Kỹ Thuật Cần Lưu Ý

1. **Yêu cầu giao thức HTTP/2 từ `streamc.xyz`:** Cụm `*.streamc.xyz` đứng sau Cloudflare từ chối kết nối HTTP/1.1 thuần (trả 403) và yêu cầu TLS ALPN HTTP/2. Trên Android 5.0+ (`minSdk 21`), `OkHttpClient` của Cloudstream mặc định thương lượng HTTP/2 nên hoạt động bình thường; tuy nhiên nếu thiết bị đi qua proxy cũ hạ cấp kết nối xuống HTTP/1.1 thì yêu cầu bootstrap sẽ bị từ chối.
2. **Cloudflare Turnstile khi IP bị đánh dấu bất thường:** Trong điều kiện bình thường, StreamC trả sẵn `turnstileEnabled: false` kèm `preissued.playlist`. Nếu một địa chỉ IP gửi lưu lượng bất thường khiến máy chủ bật bắt buộc `turnstileEnabled: true` mà không cấp `preissued.playlist`, extension **tuân thủ nguyên tắc không vượt CAPTCHA/anti-bot** và sẽ trả trạng thái không lấy được link thay vì trả URL giả.
3. **Phụ đề rời (External Subtitles):** Nguồn C hiện hardsub trực tiếp Vietsub hoặc lồng âm Thuyết minh / Lồng tiếng vào luồng HLS MPEG-TS; API hiếm khi đính kèm file `.vtt`/`.srt` rời. Logic đọc `tracks`/`subtitles` trong `NguonCResolver` đã được kiểm chứng bằng unit test nhưng phụ thuộc vào dữ liệu thực tế từ máy chủ.
4. **Kiểm thử giao diện trực tiếp trên thiết bị vật lý:** Extension đã được kiểm thử end-to-end tầng mạng, JSON parser, `MainAPI` lifecycle và tải thực tế playlist `#EXTM3U` + phân đoạn MPEG-TS qua `OkHttpClient` (cùng stack mạng với Cloudstream Android), đồng thời kiểm tra cấu trúc nhị phân `.cs3` (`classes.dex` + `manifest.json`), nhưng chưa chạy tương tác UI trực tiếp trên màn hình cảm ứng/TV remote của thiết bị Android vật lý trong môi trường build hiện tại.
