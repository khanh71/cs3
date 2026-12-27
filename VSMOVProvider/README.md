# Cloudstream Extension — VSMOV (`VSMOVProvider`)

Extension độc lập cho **Cloudstream 3** giúp duyệt, tìm kiếm, xem chi tiết và phát trực tiếp kho phim **HD / 4K** kèm **phụ đề rời đa ngôn ngữ (`.vtt` / `.srt`)** từ **VSMOV** (`https://vsmov.com`) thông qua REST API chính thức (`https://vsmov.com/api`).

- **Tên hiển thị trên Cloudstream (`MainAPI.name`):** `VSMOV`
- **Tên nội bộ plugin (`internalName`):** `VSMOVProvider`
- **Ngôn ngữ:** Tiếng Việt (`vi`)
- **Loại nội dung hỗ trợ (`tvTypes`):** `Movie`, `TvSeries`, `Anime`, `AnimeMovie`, `AsianDrama`
- **Artifact đóng gói độc lập:** `dist/VSMOVProvider.cs3` (`requiresResources = false`, tương thích Android 5.0+ / API 21+, Android TV, Google TV, Fire TV)
- **Tính độc lập:** Cài đặt và hoạt động hoàn toàn độc lập, không phụ thuộc bắt buộc vào `NguonCProvider` hay `KKPhimProvider`.

---

## 1. Cấu trúc Module `VSMOVProvider`

```text
VSMOVProvider/
├── build.gradle.kts                      # Metadata extension VSMOV & cấu hình đóng gói .cs3 riêng
├── README.md                             # Tài liệu cài đặt, sử dụng & đặc tả kỹ thuật VSMOV
└── src/
    ├── main/
    │   ├── AndroidManifest.xml
    │   └── kotlin/com/nguonc/sources/vsmov/
    │       ├── VSMOVPlugin.kt            # @CloudstreamPlugin đăng ký StreamVsmovExtractor & VSMOVProvider
    │       ├── VSMOVProvider.kt          # MainAPI cho VSMOV (Trang chủ, Tìm kiếm, Movie/TvSeries, loadLinks)
    │       ├── VSMOVAdapter.kt           # HTTP client bất đồng bộ, chống trùng request, LRU+TTL cache & parser API
    │       ├── VSMOVModels.kt            # Schema DTO Jackson phòng vệ cho dữ liệu thực tế từ VSMOV API
    │       ├── VSMOVResolver.kt          # Giải mã embed *.streamvsmov.com sang HLS master.m3u8 & trích xuất phụ đề rời
    │       └── VSMOVStreamProxy.kt       # Loopback proxy bóc tách prefix ảnh PNG trước MPEG-TS & chuẩn hóa WebVTT
    └── test/
        └── kotlin/com/nguonc/
            └── VSMOVIntegrationTest.kt   # Bộ kiểm thử tự động JUnit 4 (Live API + Embed + Subtitle + Unit edge cases)
```

---

## 2. Hướng dẫn Cài đặt & Sử dụng

### Cách 1: Cài đặt qua URL Kho lưu trữ (Cloudstream Repository — Tự động cập nhật)

1. Mở ứng dụng **Cloudstream → Cài đặt (Settings) → Tiện ích mở rộng (Extensions) → Thêm kho lưu trữ (Add Repository)**.
2. Dán URL `repo.json` của kho hiện tại:
   ```text
   https://raw.githubusercontent.com/khanh71/cs3/main/repo.json
   ```
3. Mở kho **Nguồn C Cloudstream Repository**, tìm **`VSMOVProvider`** trong danh sách plugin và bấm **Tải xuống / Cài đặt** (không cần cài các nguồn khác).
4. Quay lại trang chủ Cloudstream, bấm chọn nguồn **`VSMOV`**.

### Cách 2: Cài trực tiếp file độc lập `VSMOVProvider.cs3`

1. Tải file `dist/VSMOVProvider.cs3` (hoặc `VSMOVProvider/build/VSMOVProvider.cs3` sau khi build) về điện thoại Android / Android TV.
2. Mở file `.cs3` từ trình quản lý tệp và chọn mở bằng **Cloudstream**, hoặc đẩy trực tiếp qua ADB:
   ```powershell
   .\gradlew.bat :VSMOVProvider:deployWithAdb
   ```

### Sử dụng Phụ đề rời & Chuyển đổi Server trong Trình phát

- Khi phát phim trên **VSMOV**, trình phát của Cloudstream tự động nạp toàn bộ danh sách phụ đề rời (`.vtt`/`.srt`) từ máy chủ và **ưu tiên Tiếng Việt lên đầu**, đồng thời giữ nguyên Tiếng Anh và các ngôn ngữ khác trong menu **Phụ đề (Subtitles)**.
- Với các bộ phim có nhiều máy chủ (`4K`, `Phụ Đề`, `Lồng Tiếng`, `Thuyết Minh`), người dùng có thể chuyển đổi qua lại ở nút **Nguồn phát (Sources)** ngay trong lúc xem mà **không bị mất danh sách phụ đề rời**.

---

## 3. Hướng dẫn Build & Kiểm thử

### Build riêng `VSMOVProvider.cs3`

```powershell
.\gradlew.bat :VSMOVProvider:make --no-daemon
```
File đầu ra: `VSMOVProvider/build/VSMOVProvider.cs3`

### Build toàn bộ Repository & Cập nhật `plugins.json`

```powershell
.\gradlew.bat make makePluginsJson --no-daemon
```
File đầu ra:
- `VSMOVProvider/build/VSMOVProvider.cs3`
- `KKPhimProvider/build/KKPhimProvider.cs3`
- `NguonCProvider/build/NguonCProvider.cs3`
- `build/plugins.json`

### Chạy bộ kiểm thử tự động cho `VSMOVProvider`

```powershell
.\gradlew.bat :VSMOVProvider:testDebugUnitTest --no-daemon
```

---

## 4. Danh sách API Endpoint Chính Thức Đã Tích Hợp

Đối chiếu theo tài liệu chính thức `https://vsmov.com/api-document` (Base URL: `https://vsmov.com/api`):

| STT | Endpoint chính thức | Tham số hỗ trợ | Chức năng trong `VSMOVProvider` |
| --- | --- | --- | --- |
| 1 | `GET /api/danh-sach/phim-moi-cap-nhat` | `page` | Truy vấn danh sách phim mới cập nhật (24 phim/trang) |
| 2 | `GET /api/danh-sach/{slug}` | `page`, `limit`, `year`, `country`, `category`, `type`, `status` | Trang chủ (**Phim lẻ**, **Phim bộ**) và danh mục `thinh-hanh`, `subteam`, `phim-moi` |
| 3 | `GET /api/danh-sach` | `page`, `limit`, `year`, `country`, `category`, `type`, `status` | Truy vấn tổng hợp toàn bộ kho phim kèm bộ lọc `single`/`series`/`completed`/`ongoing` |
| 4 | `GET /api/tim-kiem` | `keyword`, `page`, `limit` | Tìm kiếm phim có phân trang, chống trùng request đồng thời |
| 5 | `GET /api/phim/{slug}` | `slug` | Chi tiết phim, TMDB/IMDb ID, diễn viên, đạo diễn, thể loại, quốc gia, server & tập phim |
| 6 | `GET /api/the-loai` | *(không)* | Danh sách toàn bộ thể loại phim |
| 7 | `GET /api/the-loai/{slug}` | `page`, `limit`, `year`, `country`, `type`, `status` | Trang chủ (**TV Shows** — `truyen-hinh-thuc-te`, **Hoạt hình** — `hoat-hinh`) & lọc theo thể loại |
| 8 | `GET /api/quoc-gia` | *(không)* | Danh sách toàn bộ quốc gia |
| 9 | `GET /api/quoc-gia/{slug}` | `page`, `limit`, `year`, `type`, `status` | Trang chủ (**Phim Việt Nam**, **Phim Trung Quốc**, **Phim Hàn Quốc**, **Phim Âu Mỹ**) & lọc quốc gia |
| 10 | `GET /api/nam` & `GET /api/nam/{year}` | `page`, `limit`, `type`, `status` | Danh sách năm phát hành & lọc phim theo năm |
| 11 | `GET /api/code` & `GET /api/code/{code}` | `page`, `limit`, `year`, `country`, `category`, `type`, `status` | Danh sách mã lịch chiếu (`showtimes`) & lọc phim theo code |
| 12 | `GET /api/dien-vien` | *(không)* | Danh mục diễn viên trên hệ thống VSMOV |

---

## 5. Cơ chế Giải mã Embed (`*.streamvsmov.com`) & Phụ đề rời

1. **Cụm máy chủ Embed đã xác minh thực tế:**
   - `v1.streamvsmov.com`, `v2.streamvsmov.com`, `v3.streamvsmov.com`, `v4.streamvsmov.com`, `v7.streamvsmov.com`, `v8.streamvsmov.com`, `v9.streamvsmov.com`, `v11.streamvsmov.com`, `v12.streamvsmov.com`, `v13.streamvsmov.com`, `v14.streamvsmov.com`, `v15.streamvsmov.com`, `s5.streamvsmov.com` và CDN phân phối segment `p25.streamvsmov.com`.
2. **Giải mã Stream HLS (Không chỉnh sửa nội dung Playlist / Không lọc quảng cáo giả định):**
   - Trích xuất cấu hình `playerOptions` (`enableSignedUrl`, `signedMasterUrl`, `subtitles`), `baseUrl` và `videoHash` từ trang `/video/{uuid}`.
   - Hỗ trợ cả chế độ URL ký số có thời hạn (`master.m3u8?expires=...&signature=...`) lẫn URL chuẩn (`/stream/{videoHash}/master.m3u8`), xác thực trực tiếp HTTP 200 & `#EXTM3U` và không cache URL có chữ ký qua các phiên phát.
   - **Xử lý tương thích Media3 `TsExtractor`:** Các segment `file-tiktok_N.png` từ `p25.streamvsmov.com` được ghép một ảnh PNG thật có độ dài biến thiên theo từng segment (`260`, `478`, `499`, `501`, `637` byte — vượt ngưỡng quét 188 byte của Media3 `TsExtractor.sniff()`). `VSMOVStreamProxy` tự động nhảy qua chunk `IEND` của PNG và định vị chính xác chuỗi 5 gói sync byte `0x47` cách đều 188 byte để cắt bỏ phần ảnh giả trang phía trước, giữ nguyên 100% luồng MPEG-TS gốc và hỗ trợ tua phim HTTP `206 Partial Content`.
3. **Chuẩn hóa Phụ đề rời (`.vtt` / `.srt`):**
   - Trích xuất mảng `playerOptions.subtitles` theo từng tập/phim, ánh xạ đầy đủ mã ngôn ngữ ISO-639 (`vie` → `Tiếng Việt`, `eng` → `Tiếng Anh`, `jpn` → `Tiếng Nhật`, `kor` → `Tiếng Hàn`, `chi`/`zho` → `Tiếng Trung`, ...).
   - Tự động chuẩn hóa dấu phẩy mili-giây kiểu SRT (`00:00:53,916 --> 00:00:56,531`) trong file `WEBVTT` của VSMOV sang dấu chấm chuẩn W3C WebVTT (`00:00:53.916 --> 00:00:56.531`), khắc phục triệt để lỗi `WebvttParserUtil.parseTimestampUs()` làm mất phụ đề trên ExoPlayer / Media3.

---

## 6. Giới hạn Kỹ thuật Còn Tồn Tại

1. **Chế độ Chromecast (`isCasting = true`):** Thiết bị Chromecast ngoại vi không truy cập được địa chỉ loopback `127.0.0.1` trên điện thoại nên `VSMOVResolver` tự động trả về URL HTTPS `.m3u8` và `.vtt` gốc của máy chủ. Nếu trình nhận Cast sử dụng bộ giải mã không tự bỏ qua header PNG > 188 byte ở đầu segment, luồng phát trực tiếp trên thiết bị Cast có thể phụ thuộc vào khả năng demux của firmware Chromecast.
2. **Dữ liệu danh sách rút gọn từ VSMOV API:** Các endpoint danh sách (`/api/danh-sach/*`, `/api/tim-kiem`) của VSMOV không trả kèm trường `lang`, `quality` hay `episode_current` ở cấp thẻ phim (chỉ trả ở `/api/phim/{slug}`), do đó thẻ phim ngoài trang chủ hiển thị poster dọc gốc sạch mà không gắn nhãn suy đoán.
3. **Thời hạn chữ ký `signedMasterUrl`:** Trên các máy chủ bật `enableSignedUrl: true` (như `v1`, `v2`), tham số `expires` & `signature` có thời hạn từ phía máy chủ VSMOV; nếu người dùng tạm dừng quá thời hạn chữ ký, cần mở lại nguồn phát để cấp mới token.
4. **Kiểm thử trên thiết bị vật lý:** Toàn bộ pipeline API, JSON parser, HLS/MPEG-TS sync byte `0x47`, HTTP Range `206`, chuẩn hóa WebVTT và đóng gói `.cs3` đã được kiểm chứng tự động qua `OkHttpClient` thực tế, nhưng chưa thao tác UI trực tiếp trên màn hình TV/điện thoại vật lý trong môi trường build CI.
