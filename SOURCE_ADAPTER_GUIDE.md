# SOURCE_ADAPTER_GUIDE.md — Hướng dẫn Kiến trúc & Tích hợp Nguồn Phim Mới

Tài liệu này hướng dẫn tích hợp một nguồn phim mới vào kiến trúc multi-module hiện tại (`shared` + `<NewSource>Provider`) theo đúng chuẩn đã được triển khai thực tế trên `KKPhimProvider`, đảm bảo **không làm thay đổi UI, quy tắc mapping, luồng xử lý nghiệp vụ và trải nghiệm người dùng** được đặc tả trong [EXTENSION_SPEC.md](file:///d:/Github/cs3/EXTENSION_SPEC.md).

---

## 6.1. Kiến trúc Source Adapter Hiện tại

### 1. Cấu trúc Module & Vai trò
Project sử dụng thư mục dùng chung `shared/src/main/kotlin` được gắn tự động vào mọi subproject trong [build.gradle.kts](file:///d:/Github/cs3/build.gradle.kts):

- **`shared/` (Core dùng chung — Không sửa khi thêm nguồn):**
  - `com.nguonc.adapter.FilmSourceAdapter`, `SourceStreamResolver`, `AdapterBackedProvider` ([FilmSourceAdapter.kt](file:///d:/Github/cs3/shared/src/main/kotlin/com/nguonc/adapter/FilmSourceAdapter.kt)).
  - `com.nguonc.NguonCParser` — chuẩn hóa dữ liệu, tính bitmask poster badge, phân loại `TvType`, tạo `SearchResponse` & `LoadResponse`.
  - `com.nguonc.NguonCModels` — Shared DTOs (`NguonCListResponse`, `NguonCDetailResponse`, `NguonCLinkPayload`, `NguonCServerSource`, TMDB/Cinemeta).
  - `com.nguonc.NguonCApi.fetchExternalMeta()` — làm giàu metadata từ TMDB v3 & Cinemeta.
  - `com.nguonc.LocalHlsProxy` — render poster badge `720×1080` (`v15`) theo `badgeMask` & `sourceId`, và proxy/rewrite HLS playlist.
  - `com.nguonc.hls.HlsAdFilter` — bộ lọc block quảng cáo HLS (RFC 8216).
- **`<NewSource>Provider/` (Module riêng cho nguồn mới, ví dụ `KKPhimProvider/`):**
  - `<Source>Models.kt`: Jackson DTO đặc thù của nguồn mới.
  - `<Source>Adapter.kt`: implement `FilmSourceAdapter`, giao tiếp API nguồn mới và map sang Shared DTO.
  - `<Source>Resolver.kt`: implement `SourceStreamResolver`, phân giải link phát của nguồn mới.
  - `<Source>Provider.kt`: kế thừa `AdapterBackedProvider` (chỉ cần vài dòng cấu hình).
  - `<Source>Plugin.kt`: `@CloudstreamPlugin` khởi tạo và dọn dẹp vòng đời plugin.

### 2. Interface & Contract Chuẩn (`FilmSourceAdapter.kt`)
Mọi nguồn mới tuân thủ đúng 2 interface trong [FilmSourceAdapter.kt](file:///d:/Github/cs3/shared/src/main/kotlin/com/nguonc/adapter/FilmSourceAdapter.kt):

- **`FilmSourceAdapter`:**
  - Properties: `sourceId`, `displayName`, `siteUrl`, `catalogPaths: List<Pair<String, String>>`.
  - Methods: `getFilmsByCatalog(endpointPath, page)`, `searchFilms(keyword, page)`, `getFilmDetail(slugOrUrl)`, `getCachedFilmDetail(slugOrUrl)`, tùy chọn `prefetchCatalogPage(...)`, `prefetchSearchPage(...)`, `close()`.
- **`SourceStreamResolver`:**
  - `canHandle(source: NguonCServerSource): Boolean`
  - `resolveAndEmit(..., isCasting: Boolean, subtitleCallback, callback): Boolean`
  - `close()`
- **`AdapterBackedProvider(adapter, streamResolver, enrichmentApi)`:**
  - Tự động đăng ký `LocalHlsProxy.registerAdapter(adapter)` trong `init`.
  - Tự động thực hiện `getMainPage` (kèm prefetch khi `hasNext && safePage >= 2`), `quickSearch`, `search`, `load` (kèm TMDB/Cinemeta), và `loadLinks` (ưu tiên server `Lồng tiếng` → `Thuyết minh` → `Phụ đề`, `Semaphore(4)` với `amap`, khử trùng lặp).

### 3. Quy tắc Giao tiếp & Tái sử dụng Hạ tầng
- **Chiều ảnh chuẩn:** `AdapterBackedProvider` / `NguonCParser` quy ước `thumbUrl` là **ảnh dọc 2:3** (`posterUrl` trên Cloudstream) và `posterUrl` là **ảnh ngang 16:9** (`backgroundPosterUrl`). Nếu nguồn mới đảo chiều ảnh (như KKPhim), Adapter **tự hoán đổi khi map** sang `NguonCFilmItem` / `NguonCMovieDetail`.
- **Poster Badge & Referer:** `NguonCParser.toSearchResponse()` tự gọi `LocalHlsProxy.resolveSourceIdForMainUrl(mainUrl)` và truyền `src=<sourceId>` + `b=<badgeMask>` vào `/poster`. Nhờ `registerAdapter(adapter)`, `LocalHlsProxy` tự gửi đúng `Referer` của `adapter.siteUrl` khi tải ảnh gốc.
- **Tái sử dụng HTTP & JSON:** Dùng `com.lagradost.cloudstream3.app` (`app.get`, `app.post`) và `NguonCParser.mapper`.
- **Tái sử dụng HLS Proxy & Ad Filter:** Gọi `LocalHlsProxy.registerPlaylist(..., adFilterEnabled = true, proxyDisguisedSegmentsOnly = true)` để vừa lọc quảng cáo qua `HlsAdFilter` vừa giữ nguyên segment `.ts` sạch stream trực tiếp từ CDN; khi `isCasting = true`, trả URL HTTPS gốc cho Chromecast.

---

## 6.2. Quy trình Tích hợp Nguồn Mới (10 Bước)

1. **Bước 1 — Khảo sát API & Chính sách Nguồn:** Xác định Base URL, endpoint chính thức, headers (`Referer`, `User-Agent`), giới hạn rate-limit, và kiểm tra anti-bot/Turnstile (không bypass CAPTCHA).
2. **Bước 2 — Tạo Subproject Gradle mới:** Thêm thư mục `<NewSource>Provider/` với `build.gradle.kts`, `AndroidManifest.xml`, và khai báo vào `include(...)` trong [settings.gradle.kts](file:///d:/Github/cs3/settings.gradle.kts).
3. **Bước 3 — Tạo DTO (`<Source>Models.kt`):** Định nghĩa Jackson DTO với `@JsonIgnoreProperties(ignoreUnknown = true)` cho các envelope của nguồn mới.
4. **Bước 4 — Triển khai `FilmSourceAdapter` (`<Source>Adapter.kt`):**
   - Khai báo `sourceId`, `displayName`, `siteUrl`, `catalogPaths` (8 danh mục tương đương bản gốc).
   - Triển khai `getFilmsByCatalog`, `searchFilms`, `getFilmDetail`, `getCachedFilmDetail`, `prefetchCatalogPage`, `prefetchSearchPage`, `close()`.
   - Cài đặt LRU+TTL cache, in-flight deduplication, timeout 15s, retry tối đa 1 lần cho `5xx`/lỗi mạng (không retry `4xx`).
5. **Bước 5 — Mapping Response sang Shared Model:** Chuyển đổi danh sách, phân trang (`NguonCPaginate`), chi tiết phim, danh mục (`category`), và danh sách server/tập (`episodes`).
6. **Bước 6 — Triển khai `SourceStreamResolver` (`<Source>Resolver.kt`):**
   - Xử lý direct `.m3u8`/`.mp4` trước, tách URL từ iframe wrapper nếu có, dùng `LocalHlsProxy.registerPlaylist()` (bật `adFilterEnabled = true` nếu nguồn chèn quảng cáo HLS), hỗ trợ `isCasting = true`, fallback `loadExtractor()` cho embed bên thứ 3.
7. **Bước 7 — Tạo Provider (`<Source>Provider.kt`):** Kế thừa `AdapterBackedProvider`, truyền `<Source>Adapter` và `<Source>Resolver`.
8. **Bước 8 — Tạo Plugin (`<Source>Plugin.kt`):** Đăng ký `registerMainAPI(...)` trong `load(context)`; gọi `LocalHlsProxy.unregisterAdapter(sourceId)`, `LocalHlsProxy.stop()`, và `.close()` các thành phần trong `beforeUnload()`.
9. **Bước 9 — Viết Integration & Unit Tests:** Tạo bộ test trong `<NewSource>Provider/src/test/kotlin/com/nguonc/` (tham khảo `KKPhimIntegrationTest.kt`) kiểm tra live API, mapping, pagination và playback.
10. **Bước 10 — Build & Xác minh:** Chạy `.\gradlew.bat testDebugUnitTest make makePluginsJson --no-daemon` và kiểm tra file `.cs3` + `plugins.json`.

---

## 6.3. Bảng Mapping Dữ liệu (Nguồn Mới → Shared Model)

| Dữ liệu nguồn mới | Shared Model (`NguonCModels`) | Quy tắc chuẩn hóa & Xử lý (Theo thực tế `KKPhimAdapter`) |
|---|---|---|
| Slug / ID phim | `NguonCFilmItem.slug` / `NguonCMovieDetail.slug` | Bắt buộc có, sạch (không chứa `/`). Dùng cho `/phim/$slug`. |
| Tên phim (Tiếng Việt) | `name` | Trim khoảng trắng. Search tự ghép `($originalName)`. |
| Tên gốc | `originalName` | Map từ `origin_name`. Dùng cho search display, detail title và fallback TMDB. |
| Ảnh Poster dọc (~2:3) | `thumbUrl` | **Bắt buộc map ảnh dọc vào `thumbUrl`** (VD KKPhim: `poster_url` → `thumbUrl`). |
| Ảnh Backdrop ngang (16:9) | `posterUrl` | **Bắt buộc map ảnh ngang vào `posterUrl`** (VD KKPhim: `thumb_url` → `posterUrl`). |
| Mô tả | `description` | Map từ `content` / `description`. `NguonCParser.cleanHtmlDescription()` tự lọc HTML. |
| Định dạng / Thể loại / Quốc gia | `category: JsonNode?` | Chuyển đổi taxonomy nguồn mới thành Object nhóm `"Định dạng"`, `"Thể loại"`, `"Quốc gia"`, `"Năm"`. |
| Năm phát hành | `year: Any?` | `Int` hoặc `String` (`1900..2100`). |
| Thời lượng | `time: String?` | Chuỗi thời lượng (`"113 phút"`, `"45 phút/tập"`, ...). |
| Chất lượng | `quality: String?` | Chỉ `CAM`/`HDCAM`/`CamRip` hiện `SearchQuality`; HD/FHD/4K ẩn badge. |
| Ngôn ngữ / Âm thanh | `language: String?` | Map từ `lang`. Dùng tính bitmask badge góc trên-phải (`computePosterBadgeMask`). |
| Trạng thái & Tổng tập | `currentEpisode`, `totalEpisodes` | Map từ `episode_current`, `episode_total`. Dùng tính `Trailer` badge, `ShowStatus` và Phim lẻ/Bộ. |
| ID đối chiếu ngoài | `tmdb` (`id`, `type`, `season`), `imdb` (`id`) | Cho phép `NguonCApi.fetchExternalMeta()` làm giàu diễn viên, điểm, độ tuổi, tên tập. |
| Server & Tập phim | `episodes: List<NguonCEpisodeServer>` | Map `server_name` và `items[]` (`name`, `slug`, `embed`, `m3u8`). |

---

## 6.4. Những Phần KHÔNG Được Thay Đổi

Khi thêm nguồn mới, **không sửa** các thành phần dùng chung trong `shared/`:
- `AdapterBackedProvider`, `FilmSourceAdapter`, `SourceStreamResolver` (trừ khi mở rộng tương thích ngược có chủ đích).
- `NguonCParser.kt` (toàn bộ logic UI mapping, `computePosterBadgeMask`, `toSearchResponse`, `toLoadResponse`, `buildServerSeasons`, `normalizeEpisodeSpec`).
- `LocalHlsProxy.kt` (canvas `720×1080`, `v15` badge sprites, `16 MB` poster cache, `/seg/{id}/{idx}.ts`, `silentUncaughtHandler`).
- `HlsAdFilter.kt` (bộ lọc RFC 8216).
- `NguonCModels.kt` và `NguonCApi.fetchExternalMeta()`.
- `build.gradle.kts` (giữ Jackson ≤ `2.13.1`, `minSdk = 21`, `compileSdk = 35`).

---

## 6.5. Hướng dẫn cho AI Agent Phát triển Nguồn Mới

- **Chỉ thao tác trong subproject mới** (`<NewSource>Provider/`) và thêm tên module vào `settings.gradle.kts`. Không sửa code của `NguonCProvider/`, `KKPhimProvider/`, hoặc `shared/`.
- **Kế thừa `AdapterBackedProvider`:** Không copy-paste code `MainAPI` từ `NguonCProvider.kt`.
- **Không duplicate logic:** Dùng lại `NguonCParser.mapper`, `NguonCParser.extractSlug`, `NguonCResolver.extractOrigin`, `LocalHlsProxy.registerPlaylist`.
- **Tuân thủ Android API 21 & Coroutine safety:** Không dùng `java.util.Base64` hay `Collection.removeIf`; luôn rethrow `CancellationException`.

### Ví dụ Mẫu Tạo Provider & Plugin Mới

```kotlin
// 1. <NewSource>Provider.kt
package com.nguonc.sources.newsource

import com.nguonc.NguonCApi
import com.nguonc.adapter.AdapterBackedProvider

class NewSourceProvider(
    val adapterImpl: NewSourceAdapter = NewSourceAdapter(),
    val resolverImpl: NewSourceResolver = NewSourceResolver(siteUrl = adapterImpl.siteUrl),
    enrichmentApi: NguonCApi = NguonCApi(),
) : AdapterBackedProvider(
    adapter = adapterImpl,
    streamResolver = resolverImpl,
    enrichmentApi = enrichmentApi,
)

// 2. <NewSource>Plugin.kt
package com.nguonc.sources.newsource

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import com.nguonc.LocalHlsProxy
import com.nguonc.NguonCApi

@CloudstreamPlugin
class NewSourcePlugin : Plugin() {
    private var api: NguonCApi? = null
    private var adapter: NewSourceAdapter? = null
    private var resolver: NewSourceResolver? = null

    override fun load(context: Context) {
        LocalHlsProxy.start()
        val enrichment = NguonCApi()
        val srcAdapter = NewSourceAdapter()
        val srcResolver = NewSourceResolver(siteUrl = srcAdapter.siteUrl)
        api = enrichment; adapter = srcAdapter; resolver = srcResolver
        registerMainAPI(NewSourceProvider(srcAdapter, srcResolver, enrichment))
    }

    override fun beforeUnload() {
        LocalHlsProxy.unregisterAdapter(NewSourceAdapter.SOURCE_ID)
        LocalHlsProxy.stop()
        resolver?.close(); adapter?.close(); api?.close()
        resolver = null; adapter = null; api = null
    }
}
```

---

## 6.6. Checklist Nghiệm thu

- [ ] Trang chủ 8 danh mục, tìm kiếm, quickSearch, chi tiết phim, danh sách tập, playback hoạt động đầy đủ.
- [ ] Chiều ảnh đúng (`thumbUrl` dọc, `posterUrl` ngang), poster badge góc trên-phải sắc nét, đúng `Referer`.
- [ ] Pagination chính xác, prefetch hoạt động từ `page >= 2`, không trùng lặp item.
- [ ] `loadLinks()` phát được video thực tế, `isCasting = true` trả URL HTTPS trực tiếp, tua/seek không văng Safe Mode.
- [ ] Không làm regression `NguonCProvider` và `KKPhimProvider`; không duplicate code từ `shared/`.
- [ ] Chạy `.\gradlew.bat testDebugUnitTest make makePluginsJson --no-daemon` thành công.
