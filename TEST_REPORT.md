# BÁO CÁO KIỂM THỬ & GIỚI HẠN KỸ THUẬT — CLOUDSTREAM NGUỒN C PROVIDER

**Thời gian kiểm thử:** 26/12/2026  
**Module:** `NguonCProvider` (`com.nguonc.NguonCPlugin`)  
**Đầu ra đóng gói:** `NguonCProvider/build/NguonCProvider.cs3` (`91.447 bytes`, SHA-256: `c5c5b1b5f21d113443c1e06eebf2e9af5f8611568974f1a0f9d064904ceaaf8f`)

---

## 1. Kết Quả Khảo Sát & Xác Minh API Nguồn C

Đối chiếu danh sách endpoint khảo sát với tài liệu chính thức tại `https://phim.nguonc.com/api-document`:

1. `GET /films/phim-moi-cap-nhat?page={page}` — **Hợp lệ (HTTP 200)**. Phân trang `items_per_page = 10`, chứa `paginate` (`current_page`, `total_page`, `total_items`).
2. `GET /films/danh-sach/phim-bo?page={page}` — **Hợp lệ (HTTP 200)**.
3. `GET /films/danh-sach/phim-le?page={page}` — **Hợp lệ (HTTP 200)**.
4. `GET /films/danh-sach/tv-shows?page={page}` & `GET /films/danh-sach/hoat-hinh?page={page}` — **Hợp lệ (HTTP 200)**.
5. `GET /films/the-loai/{slug}?page={page}` — **Hợp lệ (HTTP 200)** với các slug thể loại chính thức (`hoat-hinh`, `hanh-dong`, `co-trang`, `tinh-cam`, `kinh-di`, `khoa-hoc-vien-tuong`, `hinh-su`, `phim-hai`, `tam-ly`,...).
6. `GET /films/quoc-gia/{slug}?page={page}` — **Hợp lệ (HTTP 200)**. Lưu ý: slug Âu Mỹ chính thức trên hệ thống là `my` (`/films/quoc-gia/my`), không phải `au-my`.
7. `GET /films/nam/{year}` — **KHÔNG TỒN TẠI (HTTP 404)**. Tài liệu chính thức quy định đường dẫn đúng là `GET /films/nam-phat-hanh/{year}?page={page}` (**HTTP 200**). Extension đã sử dụng đúng endpoint thực tế `/films/nam-phat-hanh/{year}`.
8. `GET /films/ngon-ngu/{slug}?page={page}` — **Hợp lệ (HTTP 200)** (bổ sung từ tài liệu chính thức cho `vietsub`, `thuyet-minh`, `long-tieng`).
9. `GET /films/search?keyword={keyword}&page={page}` — **Hợp lệ (HTTP 200)**, hỗ trợ phân trang qua `page` và tìm kiếm theo tiếng Việt có dấu, không dấu, tiếng Anh và tên gốc (`original_name`).
10. `GET /film/{slug}` — **Hợp lệ (HTTP 200)**, trả đầy đủ `movie`, `category`, `tmdb`, `imdb`, `episodes` (`server_name`, `items[]` gồm `name`, `slug`, `embed`).

### Các điểm dị biệt Schema JSON đã phát hiện và xử lý triệt để
- **Định hướng ảnh ngược với tên trường:** Kiểm tra kích thước ảnh thực tế cho thấy `thumb_url` có kích thước **336×504** (tỷ lệ dọc 2:3 — Poster chuẩn), còn `poster_url` có kích thước **1280×720** (tỷ lệ ngang 16:9 — Backdrop). `NguonCParser` đã ánh xạ chính xác `thumb_url` → `posterUrl` và `poster_url` → `backgroundPosterUrl`.
- **Kiểu dữ liệu `year` không đồng nhất:** Ở `/films/phim-moi-cap-nhat`, `year` là chuỗi (`"2026"`), trong khi ở `/films/search` và `/film/{slug}`, `year` là số nguyên (`2011`). Đã xử lý an toàn qua kiểu `Any?` và `parseYear()`.
- **Trường `category` và `list` có thể khuyết hoặc rỗng:** Trên một số phim (ví dụ `conan-nguoi-hung-barbarian`), nhóm `"4"` (`Quốc gia`) không có trường `list`, hoặc backend PHP có thể trả mảng rỗng `[]` thay vì object `{}`. Đã dùng `JsonNode` xử lý an toàn cả hai dạng.

---

## 2. Kết Quả Phân Tích & Kiểm Chứng Luồng Phát Video (Playback)

- **Cấu trúc Embed thực tế:** API Nguồn C trả URL dạng `https://embed{N}.streamc.xyz/embed.php?hash={md5_32_chars}`.
- **Cơ chế phân giải thực tế (`NguonCResolver`):**
  1. Gửi HTTP/2 `POST` tới endpoint `embed.php?hash=...` với payload JSON `{"action":"bootstrap","referrer":"https://phim.nguonc.com/phim/{slug}","frame_origins":["https://phim.nguonc.com"],"request_grant":true,"pretty_url":true,"path_chunks":true}`.
  2. Khi không khóa `playlist_format = "aesgcm-v2"`, máy chủ StreamC cấp phát trực tiếp `preissued.playlist` ở định dạng `playlistFormat = "hls"` (chuẩn `#EXTM3U` VOD nguyên bản, có chữ ký JWT hiệu lực **3.600 giây / 1 giờ**).
  3. Kiểm tra nhị phân các phân đoạn media (`https://*.top/{hash}/streamaaa0000.png`) xác nhận mã HTTP `200`, kích thước ~481 KB/segment (~2 giây), byte `0` và byte `188` đều mang giá trị `0x47` (chuẩn **MPEG-TS 188-byte packet** không chèn header giả), tương thích trực tiếp với `HlsMediaSource` / `TsExtractor` của Android ExoPlayer khi gắn `ExtractorLinkType.M3U8`.
  4. Hỗ trợ giải mã phong bì `aesgcm-v1` (`AES-256-GCM` với khóa `SHA-256("stream-bootstrap-v1\n" + apiUrl)`) và fallback giải mã playlist `#ENC-AESGCM` / `data-obf` (`HMAC-SHA256("stream-derive-v1", videoHash)`).
  5. Không bao giờ cache URL stream có thời hạn sang phiên phát khác và không bao giờ trả trang HTML `embed.php` làm `ExtractorLink` giả.

---

## 3. Báo Cáo Thực Thi Bộ Kiểm Thử Tự Động (`./gradlew testDebugUnitTest`)

Bộ kiểm thử JUnit `com.nguonc.NguonCProviderTest` chạy trên `OkHttpClient` (HTTP/2 + HTTP/1.1 ALPN): **6/6 bài kiểm thử PASS (0 lỗi, 0 thất bại, tổng thời gian 6,74 giây)**.

| Hạng mục kiểm thử | Kịch bản kiểm chứng | Kết quả |
| --- | --- | --- |
| Trang chủ & Phân trang | Gọi `getMainPage` trang 1 & trang 2 trên `films/phim-moi-cap-nhat`, kiểm tra `hasNext`, dữ liệu không trùng trang, URL poster hợp lệ | **PASS** |
| Toàn bộ bộ lọc API | Kiểm tra thực tế `phim-bo`, `phim-le`, `the-loai/hoat-hinh`, `tv-shows`, `ngon-ngu/thuyet-minh`, `quoc-gia/han-quoc`, `nam-phat-hanh/2025` | **PASS** |
| Tìm kiếm & Đa ngôn ngữ | Tìm kiếm có phân trang (`conan` trang 1 & 2) và tìm bằng tên gốc tiếng Anh/Romaji (`Hotaru no Yomeiri`) | **PASS** |
| `MovieLoadResponse` & Playback | Load phim lẻ `conan-nguoi-hung-barbarian`, kiểm tra năm (`2011`), thời lượng (`113` phút), diễn viên/đạo diễn, poster/backdrop, gọi `loadLinks()`, tải `#EXTM3U` và xác minh MPEG-TS sync byte `0x47` tại byte `0` & `188` | **PASS** |
| `TvSeriesLoadResponse` & Đa Server | Load phim bộ `san-nha-co-em` (nhiều server: `Vietsub #1`, `Thuyết minh #1`) và anime hoàn tất `dam-cuoi-dom-dom` (12/12 tập, `ShowStatus.Completed`), gọi `loadLinks()` xác minh tất cả server đều trả `#EXTM3U` + MPEG-TS `0x47` hợp lệ | **PASS** |
| Sắp xếp Tập & Dữ liệu thiếu | Kiểm tra sắp xếp tự nhiên `[1, 10, 2, OVA]` → `[1, 2, 10, OVA]`, giữ nguyên `slug` từng server, xử lý `category: []` và phim chưa có tập (`comingSoon = true`) | **PASS** |
| Chống trùng Request, Timeout & Lỗi HTTP | Gửi 5 request đồng thời cùng URL (chỉ tạo đúng 1 cuộc gọi mạng), kiểm tra TTL cache, HTTP 404 không retry, HTTP 503 giới hạn tối đa 1 lần retry | **PASS** |
| Giải mã `aesgcm-v1`, Phụ đề & Cô lập lỗi Server | Kiểm tra mở phong bì `AES-256-GCM`, trích xuất `SubtitleFile` (`.vtt`), và đảm bảo 1 server lỗi (HTTP 404) không làm hỏng server còn lại | **PASS** |

---

## 4. Kiểm Tra File Đóng Gói `.cs3` & Manifest

- **Đường dẫn:** `NguonCProvider/build/NguonCProvider.cs3` (bản sao phát hành tại `dist/NguonCProvider.cs3`)
- **Dung lượng:** `91.447 bytes`
- **Cấu trúc ZIP bên trong `.cs3`:**
  - `manifest.json` (`107 bytes`):
    ```json
    {"requiresResources":false,"version":1,"pluginClassName":"com.nguonc.NguonCPlugin","name":"NguonCProvider"}
    ```
  - `classes.dex` (`229.152 bytes` — biên dịch bằng D8 với desugaring cho `minSdk = 21`)
- **Metadata kho plugin (`build/plugins.json`):** Đã sinh hợp lệ (`apiVersion: 1`, `status: 1`, `language: "vi"`).

---

## 5. Các Giới Hạn Còn Tồn Tại & Tính Năng Chưa Thể Kiểm Chứng Trực Tiếp

1. **Chưa kiểm thử thao tác UI trên thiết bị Android vật lý:** Quá trình kiểm thử được thực hiện trên môi trường Windows không gắn máy Android/Android TV qua ADB, nên phần hiển thị giao diện ExoPlayer UI trực tiếp trên màn hình thiết bị chưa được chụp kiểm chứng thủ công (toàn bộ luồng mạng HTTP/2 OkHttp, parser, `MainAPI` và dữ liệu MPEG-TS segment đã được kiểm chứng tự động).
2. **Ràng buộc HTTP/2 & Cloudflare Turnstile của `streamc.xyz`:** Máy chủ `streamc.xyz` bắt buộc kết nối TLS ALPN HTTP/2 (mặc định được OkHttp trên Android hỗ trợ). Nếu IP người dùng bị hệ thống Cloudflare đánh dấu bất thường và buộc giải Turnstile (`turnstileEnabled: true` không kèm `preissued.playlist`), extension sẽ dừng đúng quy chuẩn an toàn (không bypass CAPTCHA).
3. **Phụ đề rời (`.vtt`/`.srt`):** Hầu hết phim trên Nguồn C hiện dùng hardsub hoặc thuyết minh/lồng tiếng trộn sẵn trong luồng video nên chưa có mẫu phim thực tế trên API trả track `.vtt` rời để kiểm chứng ngoài môi trường unit test giả lập.
