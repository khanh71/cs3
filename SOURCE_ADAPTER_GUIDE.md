# SOURCE_ADAPTER_GUIDE.md — Hướng dẫn Kiến trúc & Tích hợp Nguồn Phim Mới

Tài liệu này hướng dẫn chi tiết cách tách **Source Adapter** và tích hợp một nguồn phim hoàn toàn mới vào codebase `NguonCProvider` hiện tại mà **không làm thay đổi giao diện (UI), quy tắc mapping, luồng xử lý nghiệp vụ và trải nghiệm người dùng** đã được đặc tả trong [EXTENSION_SPEC.md](file:///d:/Github/cs3/EXTENSION_SPEC.md).

---

## 6.1. Kiến trúc Source Adapter

### 1. Vai trò, Trách nhiệm & Phạm vi
Để hỗ trợ nhiều nguồn mà không phải viết lại extension hoặc sửa UI/Business Logic, kiến trúc được phân tách theo ranh giới gọn nhẹ, phù hợp trực tiếp với code hiện tại:

- **Source Adapter (Phụ thuộc nguồn):**
  - Chịu trách nhiệm duy nhất: giao tiếp HTTP với API/HTML của nguồn đích, parse JSON/HTML đặc thù của nguồn đó, và chuyển đổi (normalize) sang **Shared Models** (`NguonCListResponse`, `NguonCMovieDetail`, `NguonCEpisodeServer`, hoặc interface chuẩn hóa tương đương).
  - Nếu nguồn mới dùng hệ thống embed/CDN khác StreamC, adapter cung cấp thêm **Link Resolver** riêng (hoặc ủy quyền `loadExtractor()`).
- **Shared Core (Dùng chung — Không đổi):**
  - `NguonCParser`: chuẩn hóa tên tập, tên server, thời lượng, độ tuổi, phân loại `TvType`, `toSearchResponse()`, `toLoadResponse()`, `computePosterBadgesFromListItem()`.
  - `ExternalMeta` (TMDB + Cinemeta enrichment): dùng chung cho mọi nguồn miễn là model chi tiết có `name`, `originalName`, `year`, `tmdb`, `imdb`.
  - `LocalHlsProxy`: render poster badge `/poster` và rewrite/stream HLS `/pl.m3u8`, `/seg/...`.
  - `NguonCProvider` (hoặc Base Provider dùng chung): điều phối `getMainPage`, `search`, `load`, `loadLinks`.

### 2. Interface / Contract & Shared Models
Dựa trên cấu trúc thực tế của project (`NguonCApi`, `NguonCResolver`, `NguonCModels`), một Source Adapter tối thiểu chỉ cần tuân thủ hai contract sau:

```kotlin
package com.nguonc.adapter

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.nguonc.NguonCDetailResponse
import com.nguonc.NguonCListResponse
import com.nguonc.NguonCServerSource

/**
 * Contract giao tiếp dữ liệu danh sách, tìm kiếm và chi tiết phim.
 * Mọi nguồn mới chỉ cần trả về đúng Shared DTO (NguonCListResponse / NguonCDetailResponse).
 */
interface FilmSourceAdapter {
    val sourceId: String
    val displayName: String
    val siteUrl: String
    val catalogPaths: List<Pair<String, String>> // (endpointPath, displayTitle)

    suspend fun getFilmsByCatalog(endpointPath: String, page: Int): NguonCListResponse?
    suspend fun searchFilms(keyword: String, page: Int): NguonCListResponse?
    suspend fun getFilmDetail(slugOrUrl: String): NguonCDetailResponse?
    fun getCachedFilmDetail(slugOrUrl: String): NguonCDetailResponse?
}

/**
 * Contract phân giải link phát cho các embed đặc thù của nguồn mới.
 */
interface SourceStreamResolver {
    fun canHandle(source: NguonCServerSource): Boolean
    suspend fun resolveAndEmit(
        providerName: String,
        movieSlug: String,
        qualityHint: String?,
        source: NguonCServerSource,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean
}
```

> **Lưu ý thiết kế:** Không cần tạo tầng abstraction phức tạp (như Clean Architecture nhiều lớp UseCase/Repository). Chỉ cần `FilmSourceAdapter` trả về `NguonCListResponse` / `NguonCDetailResponse` và `LocalHlsProxy.bindAdapter(...)` (hoặc wrap trong `NguonCApi`) là toàn bộ `NguonCParser`, `LocalHlsProxy /poster`, và `NguonCProvider` sẽ chạy giống hệt extension gốc.

### 3. Quy tắc Giao tiếp giữa Adapter & Shared Logic
- **Adapter → Shared Logic:** Adapter luôn trả `posterUrl` là ảnh ngang (backdrop 16:9) và `thumbUrl` là ảnh dọc (poster 2:3) theo quy ước của `NguonCParser.resolveVerticalPoster()` / `resolveHorizontalBackdrop()`. Nếu nguồn mới có chiều ảnh ngược lại với Nguồn C, adapter **tự hoán đổi khi map sang `NguonCFilmItem` / `NguonCMovieDetail`** thay vì sửa `NguonCParser`.
- **Shared Logic → Adapter:** `NguonCProvider` / `AdapterBackedProvider` gọi `adapter.getFilmsByCatalog(...)`, `adapter.searchFilms(...)`, `adapter.getFilmDetail(...)`. `LocalHlsProxy /poster` **không** gọi `adapter.getFilmDetail(...)` hay `adapter.getCachedFilmDetail(...)` — badge được tính trực tiếp từ `language` và `currentEpisode` truyền vào URL từ kết quả danh sách phim.
- **Không truyền kiểu dữ liệu lạ ra ngoài Adapter:** Mọi dị biệt kiểu (như `year` dạng String/Int, `category` dạng Array/Object) phải được xử lý ngay bên trong Adapter.

### 4. Cách Triển khai, Đăng ký & Quản lý Nhiều Nguồn
- **Độc lập hoàn toàn:** Mỗi nguồn mới đặt trong package riêng (ví dụ `com.nguonc.sources.<tennguon>`), chứa `<TenNguon>Adapter.kt` và (nếu cần) `<TenNguon>Resolver.kt`. Không sửa logic của `NguonCApi` hoặc `NguonCResolver`.
- **Đăng ký Provider:**
  - Nếu tạo extension/provider riêng cho nguồn mới trong cùng `.cs3`: đăng ký thêm `registerMainAPI(<TenNguon>Provider(...))` trong `NguonCPlugin.load(context)`.
  - Nếu thay thế nguồn cho một provider có sẵn: truyền instance `FilmSourceAdapter` và `SourceStreamResolver` vào constructor của Provider trong `NguonCPlugin.load(context)`.
- **Tái sử dụng HTTP Client & Helper hiện có:**
  - Sử dụng `com.lagradost.cloudstream3.app` (`app.get`, `app.post`) để kế thừa DNS-over-HTTPS, TLS và proxy của Cloudstream.
  - Tái sử dụng `NguonCParser.mapper` (Jackson đã cấu hình `FAIL_ON_UNKNOWN_PROPERTIES = false`, `ACCEPT_SINGLE_VALUE_AS_ARRAY = true`, `ACCEPT_EMPTY_ARRAY_AS_NULL_OBJECT = true`).
  - Tái sử dụng cơ chế LRU+TTL cache và in-flight deduplication (`inFlightRequests`) tương tự `NguonCApi.getJsonEntryCached()`.
  - Tái sử dụng `LocalHlsProxy.registerPlaylist()` nếu nguồn mới có HLS cần rewrite segment/header/Range.

---

## 6.2. Quy trình Tích hợp Nguồn Mới (10 Bước)

1. **Bước 1 — Phân tích API & Tài liệu nguồn mới:**
   Xác định Base URL, cơ chế auth/headers (`Referer`, `User-Agent`), giới hạn rate-limit, và kiểm tra xem nguồn có dùng Cloudflare Turnstile/CAPTCHA hay không (nguyên tắc: không bypass anti-bot).
2. **Bước 2 — Xác định Endpoint & Cấu trúc Dữ liệu:**
   Lập danh sách endpoint tương ứng với: danh mục trang chủ, tìm kiếm có phân trang, chi tiết phim, và lấy link phát. Kiểm tra thực tế kích thước ảnh (`thumb` vs `poster`) và kiểu dữ liệu `year`, `episodes`, `category`.
3. **Bước 3 — Mapping Response sang Shared Model:**
   Tạo DTO riêng của nguồn mới (nếu JSON khác Nguồn C) và viết hàm mapper chuyển đổi sang `NguonCListResponse`, `NguonCFilmItem`, `NguonCMovieDetail`, `NguonCEpisodeServer`, `NguonCEpisodeItem`.
4. **Bước 4 — Triển khai Trang chủ & Danh mục:**
   Ánh xạ `catalogPaths` tương ứng với 8 nhóm danh mục (hoặc danh mục tương đương của nguồn mới), giữ `isHorizontalImages = false` và tính `NguonCPaginate` chính xác.
5. **Bước 5 — Triển khai Tìm kiếm & Pagination:**
   Chuẩn hóa keyword, map `original_name` để giữ tính năng hiển thị `"Tên Việt (Tên Gốc)"` khi `fromSearch = true`, đảm bảo `paginate` trả đúng `current_page` và `total_page`.
6. **Bước 6 — Triển khai Movie Detail & Episode List:**
   Map đầy đủ `category` (nhóm `"Định dạng"`, `"Thể loại"`, `"Quốc gia"`, `"Năm"`), `tmdb.id`, `imdb.id`, `episodes` theo từng `server_name`. Để `NguonCParser.preparseDetail()` và `toLoadResponse()` tự xử lý phần còn lại.
7. **Bước 7 — Triển khai Resolve Link & Extractor:**
   - Nếu `embed` là link StreamC hoặc host mà Cloudstream `loadExtractor()` đã hỗ trợ → tái sử dụng `NguonCResolver`.
   - Nếu nguồn mới có host embed riêng → viết `<TenNguon>Resolver` implement `SourceStreamResolver` và đăng ký vào pipeline `loadLinks`.
8. **Bước 8 — Xử lý Lỗi, Dữ liệu Thiếu & Trường hợp Đặc biệt:**
   Áp dụng timeout `15s`, không retry 4xx, retry tối đa 1 lần cho 5xx/IOException (`450ms`), rethrow `CancellationException`, không cache link phát video có hạn.
9. **Bước 9 — Tích hợp vào Extension hiện tại:**
   Bind adapter vào Provider và `LocalHlsProxy`, kiểm tra `NguonCPlugin.beforeUnload()` dọn dẹp sạch tài nguyên của adapter mới.
10. **Bước 10 — Build, Test & Xác minh Tính Tương đồng:**
    Viết JUnit test cho adapter mới tương tự `NguonCProviderTest.kt`, chạy `.\gradlew.bat testDebugUnitTest --no-daemon` và `.\gradlew.bat make makePluginsJson --no-daemon`.

---

## 6.3. Bảng Mapping Dữ liệu (Nguồn Mới → Shared Model)

Bảng dưới đây đối chiếu chính xác các field thực tế trong `NguonCModels.kt` và `NguonCParser.kt`:

| Dữ liệu nguồn mới | Shared Model (`NguonCModels`) | Quy tắc chuẩn hóa & Xử lý |
|---|---|---|
| Slug / ID định danh phim | `NguonCFilmItem.slug` / `NguonCMovieDetail.slug` | Bắt buộc có, duy nhất, không chứa `/`. Dùng làm URL `/phim/$slug`. |
| Tên phim (Tiếng Việt) | `name` | Trim khoảng trắng. Khi search (`fromSearch = true`), tự động ghép `($originalName)` nếu khác nhau. |
| Tên gốc (Tiếng Anh/Romaji) | `originalName` | Dùng cho search display, detail title (`"$name - $originalName"`), và fallback tìm TMDB khi thiếu ID. |
| Ảnh Poster dọc (tỷ lệ ~2:3) | `thumbUrl` / `thumbUrlWebp` | **Quan trọng:** `NguonCParser.resolveVerticalPoster()` ưu tiên `thumbUrl` làm `posterUrl` dọc (để vẽ badge). Nếu nguồn mới đặt ảnh dọc ở trường `poster`, phải map vào `thumbUrl`. |
| Ảnh Backdrop ngang (16:9) | `posterUrl` / `posterUrlWebp` | `NguonCParser.resolveHorizontalBackdrop()` ưu tiên `posterUrl` làm `backgroundPosterUrl`. |
| Mô tả phim | `description` | Có thể chứa HTML; `NguonCParser.cleanHtmlDescription()` tự lọc HTML và bỏ qua `"Đang cập nhật"`, `"N/A"`. |
| Thể loại / Quốc gia / Định dạng | `category: JsonNode?` | Format chuẩn: Object `{"1": {"group":{"name":"Định dạng"}, "list":[{"name":"Phim bộ"}]}, "2": {"group":{"name":"Thể loại"},...}, "3": {"group":{"name":"Quốc gia"},...}}` (hoặc Array tương đương). |
| Năm phát hành | `year: Any?` | Chấp nhận `Int` hoặc `String`; `NguonCParser.parseYear()` lọc hợp lệ `1900..2100`. |
| Thời lượng | `time: String?` | Hỗ trợ `"113 phút"`, `"45 phút/tập"`, `"1h30p"`, `"01:58:00"`, hoặc số phút. |
| Chất lượng | `quality: String?` | Chỉ `CAM`/`HDCAM`/`CamRip` hiện badge `SearchQuality`; các giá trị `HD`/`FHD`/`4K` bị ẩn badge trên poster. |
| Ngôn ngữ / Bản âm | `language: String?` | Nguồn dữ liệu chính để vẽ badge tên máy chủ trên `/poster` (`"Lồng tiếng"`, `"Thuyết minh"`, `"Phụ đề"`; không kèm số tập, không gọi API chi tiết). |
| Trạng thái tập | `currentEpisode` & `totalEpisodes` | VD `"Hoàn tất (12/12)"`, `"Tập 5"`, `"FULL"`, `"Trailer"`. Dùng để tính `ShowStatus` và phân biệt Phim lẻ/Bộ. |
| ID đối chiếu ngoài | `tmdb` (`id`, `type`, `season`), `imdb` (`id`) | Giúp `NguonCApi.fetchExternalMeta()` lấy chính xác avatar diễn viên, điểm, độ tuổi và tên tập. |
| Danh sách Server & Tập | `episodes: List<NguonCEpisodeServer>` | Mỗi server có `serverName` (chuẩn hóa thành `Lồng Tiếng` / `Thuyết Minh` / `Phụ Đề`) và `items: List<NguonCEpisodeItem>` (`name`, `slug`, `embed`, `m3u8`). |
| Payload phát lại | `NguonCLinkPayload` & `NguonCServerSource` | `NguonCParser.toLoadResponse()` tự đóng gói vào `Episode.data` / `MovieLoadResponse.dataUrl` cho `loadLinks()`. |

---

## 6.4. Những Phần KHÔNG Được Thay Đổi

Khi tích hợp nguồn phim mới, **tuyệt đối giữ nguyên** các thành phần sau để bảo toàn UI và hành vi gốc:

1. **Shared UI Mapping (`NguonCParser.kt`):**
   - `toSearchResponse()`, `mapDistinctSearchResponses()`, `toLoadResponse()`.
   - `computePosterBadgesFromListItem()`.
   - `parseSearchQuality()` (chỉ hiện badge CAM, ẩn HD/FHD/4K).
   - `buildServerSeasons()`, `normalizeEpisodeSpec()`, `normalizeServerDisplayName()`, `classifyServerKind()`.
   - `parseDurationMinutes()`, `normalizeAgeRatingLabel()` (`P`, `K`, `T13`, `T16`, `T18`).
2. **Shared Models (`NguonCModels.kt`):**
   - `NguonCLinkPayload`, `NguonCServerSource`, `NguonCListResponse`, `NguonCDetailResponse`, `NguonCMovieDetail`, `NguonCFilmItem`, và toàn bộ `Tmdb*` / `Cinemeta*` models.
3. **Poster & HLS Proxy (`LocalHlsProxy.kt`):**
   - Layout, màu sắc, kích thước (`BADGE_SIZE_SCALE = 1.5f`), thứ tự badge trên `/poster`.
   - Cơ chế rewrite `.m3u8` → `/seg/{id}/{idx}.ts`, `Range/206`, `silentUncaughtHandler`.
4. **Enrichment & Playback Orchestration:**
   - `NguonCApi.fetchExternalMeta()` (TMDB + Cinemeta, ưu tiên diễn viên có ảnh lên đầu).
   - `NguonCProvider.loadLinks()` (ưu tiên server `Lồng tiếng` → `Thuyết minh` → `Phụ đề`, `Semaphore(4)` với `amap`, khử trùng lặp URL).
5. **Dependencies & Build Config (`build.gradle.kts`):**
   - Không nâng cấp Jackson lên trên `2.13.1`, giữ `minSdk = 21`, giữ `compileSdk = 35`.

> **Ngoại lệ:** Chỉ được sửa các thành phần dùng chung nếu phát hiện bug nghiêm trọng hoặc cần mở rộng tương thích ngược (ví dụ thêm field optional có giá trị mặc định `null` vào Shared Model), và phải có đánh giá ảnh hưởng trên cả nguồn cũ lẫn nguồn mới.

---

## 6.5. Hướng dẫn cho AI Agent Phát triển Nguồn Mới

### Quy tắc Thực hiện Bắt buộc
- **Chỉ thêm/sửa tối thiểu:** Tạo adapter và resolver mới trong package riêng; không viết lại `NguonCProvider`, `NguonCParser`, `LocalHlsProxy` nếu không có yêu cầu.
- **Không tự ý thiết kế lại UI:** Không đổi `isHorizontalImages = false`, không đổi màu/vị trí badge, không gộp các server âm thanh vào chung 1 tab `SeasonData`.
- **Không duplicate logic:** Không viết lại hàm parse năm, parse thời lượng, sort tập, hay HTTP retry nếu đã có sẵn trong `NguonCParser` / `NguonCApi`.
- **Không làm ảnh hưởng nguồn cũ:** Giữ nguyên toàn bộ test trong `NguonCProviderTest.kt` chạy pass 100%.
- **Tuân thủ Android API 21 & Coroutine safety:** Không dùng `java.util.Base64` (dùng `base64DecodeArray`), không dùng `Collection.removeIf`, luôn rethrow `CancellationException`.

### Ví dụ Code Triển khai Adapter Mới (Theo Kiến trúc Thực tế)

```kotlin
package com.nguonc.sources.sample

import com.nguonc.*
import com.nguonc.adapter.FilmSourceAdapter

class SampleSourceAdapter(
    override val siteUrl: String = "https://example-phim.com",
    private val apiBaseUrl: String = "https://api.example-phim.com",
) : FilmSourceAdapter {

    override val sourceId: String = "sample"
    override val displayName: String = "Sample Phim"

    override val catalogPaths: List<Pair<String, String>> = listOf(
        "danh-sach/phim-le" to "Phim lẻ",
        "danh-sach/phim-bo" to "Phim bộ",
        // ... giữ đủ các danh mục tương đương NguonCProvider.mainPage
    )

    override suspend fun getFilmsByCatalog(endpointPath: String, page: Int): NguonCListResponse? {
        // 1. Gọi HTTP GET qua app.get(...) với timeout 15s & cache + dedup
        // 2. Parse JSON nguồn mới thành DTO riêng của SampleSource
        // 3. Map sang NguonCListResponse (chú ý: ảnh dọc -> thumbUrl, ảnh ngang -> posterUrl)
        TODO("Implement mapping from SampleSource API to NguonCListResponse")
    }

    override suspend fun searchFilms(keyword: String, page: Int): NguonCListResponse? {
        TODO("Implement search mapping to NguonCListResponse")
    }

    override suspend fun getFilmDetail(slugOrUrl: String): NguonCDetailResponse? {
        // Map chi tiết phim + episodes (serverName, items[]) sang NguonCMovieDetail
        TODO("Implement detail mapping to NguonCDetailResponse")
    }

    override fun getCachedFilmDetail(slugOrUrl: String): NguonCDetailResponse? {
        // Trả về từ LRU+TTL cache (5 phút) nếu đã tải chi tiết phim trước đó
        return null
    }
}
```

---

## 6.6. Checklist Nghiệm thu

Trước khi hoàn tất tích hợp nguồn mới, AI Agent / Developer phải kiểm tra đủ các mục sau:

- [ ] **Chức năng:** Trang chủ, tất cả danh mục, tìm kiếm, quickSearch, chi tiết phim, danh sách tập, và playback đều hoạt động với nguồn mới.
- [ ] **Mapping dữ liệu:** Ảnh dọc (`thumbUrl`) và ảnh ngang (`posterUrl`) đúng chiều; `year`, `time`, `category`, `episodes` không bị null sai hoặc crash khi dữ liệu thiếu.
- [ ] **UI & Trải nghiệm giống bản gốc:** Card dọc, poster badge góc trên-phải, ẩn quality badge HD/FHD, tách tab server `Lồng Tiếng` → `Thuyết Minh` → `Phụ Đề`, sắp xếp tập tự nhiên.
- [ ] **Pagination:** `hasNext` chính xác, cuộn trang 1 → trang 2 không trùng lặp item, không lặp vô hạn ở trang cuối.
- [ ] **Playback & Extractor:** `loadLinks()` trả về stream phát được thực tế (`.m3u8` / `.mp4`), không trả trang HTML embed giả; tua/seek qua `LocalHlsProxy` không văng Safe Mode.
- [ ] **Error Handling:** Lỗi 404/500/timeout/JSON rỗng không làm crash app; nguồn phụ lỗi không chặn nguồn chính; không vượt CAPTCHA/Turnstile.
- [ ] **Không Regression:** Toàn bộ unit test và live test cũ trong `NguonCProviderTest.kt` vẫn pass; không duplicate code từ `NguonCParser` / `LocalHlsProxy`.
- [ ] **Build thành công:** Chạy `.\gradlew.bat testDebugUnitTest make makePluginsJson --no-daemon` thành công, sinh ra `.cs3` và `plugins.json` hợp lệ.
