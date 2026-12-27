# EXTENSION_SPEC.md — Đặc tả Kỹ thuật Hoàn chỉnh Cloudstream Extensions (`shared` + `NguonCProvider` + `KKPhimProvider`)

Tài liệu này mô tả toàn bộ chức năng, giao diện hiển thị, hành vi người dùng, mô hình dữ liệu, luồng xử lý và kiến trúc multi-module hiện tại của hệ thống Cloudstream extension trong repo (`shared`, `NguonCProvider`, `KKPhimProvider`). Mục tiêu là làm nền tảng chuẩn để tích hợp thêm nguồn phim mới mà vẫn giữ nguyên 100% UI, logic nghiệp vụ và trải nghiệm người dùng.

---

## 1. Tổng quan Kiến trúc & Các Extension

Repo hiện được tổ chức theo kiến trúc **Multi-Project Gradle** dùng chung một lõi `shared` (`shared/src/main/kotlin`) được gắn vào từng subproject qua `android.sourceSets.main.java.srcDir(rootProject.file("shared/src/main/kotlin"))` trong [build.gradle.kts](file:///d:/Github/cs3/build.gradle.kts) và [settings.gradle.kts](file:///d:/Github/cs3/settings.gradle.kts):

1. **`NguonCProvider`** (Direct Provider cho `https://phim.nguonc.com`):
   - **Tên hiển thị (`name`):** `Nguồn C`, **Ngôn ngữ (`lang`):** `vi`, `version = 11`, `status = 1`.
   - **Entry point:** `com.nguonc.NguonCPlugin` → đăng ký `StreamCExtractor` và `NguonCProvider`.
2. **`KKPhimProvider`** (Adapter-backed Provider cho `https://kkphim1.com` / `https://phimapi.com`):
   - **Tên hiển thị (`name`):** `KKPhim`, **Ngôn ngữ (`lang`):** `vi`, `version = 1`, `status = 1`.
   - **Entry point:** `com.nguonc.sources.kkphim.KKPhimPlugin` → đăng ký `KKPhimProvider` (kế thừa `AdapterBackedProvider`).

- **Loại nội dung hỗ trợ (`supportedTypes` / `tvTypes`):** `Movie`, `TvSeries`, `Anime`, `AnimeMovie`, `AsianDrama`.
- **Cấu hình build chung ([build.gradle.kts](file:///d:/Github/cs3/build.gradle.kts)):**
  - Android `minSdk = 21`, `compileSdk = 35`, `targetSdk = 35`, JVM target `1.8`.
  - Kotlin `2.3.0`, AGP `8.7.3`, `com.github.recloudstream:gradle:81b1d424d2`.
  - Output: `dist/NguonCProvider.cs3`, `dist/KKPhimProvider.cs3`, `dist/plugins.json`.

---

## 2. Danh sách Chức năng Hiện tại

### 2.1. Trang chủ & Danh mục (`MainPage`)
- `hasMainPage = true`. Hiển thị 8 danh mục card dọc (`HomePageList(..., isHorizontalImages = false)`):
  - **Nguồn C:** `films/danh-sach/phim-le` (Phim lẻ), `films/danh-sach/phim-bo` (Phim bộ), `films/danh-sach/tv-shows` (TV Shows), `films/danh-sach/hoat-hinh` (Hoạt hình), `films/quoc-gia/viet-nam`, `films/quoc-gia/trung-quoc`, `films/quoc-gia/han-quoc`, `films/quoc-gia/my` (Phim Âu Mỹ).
  - **KKPhim:** `v1/api/danh-sach/phim-le`, `v1/api/danh-sach/phim-bo`, `v1/api/danh-sach/tv-shows`, `v1/api/danh-sach/hoat-hinh`, `v1/api/quoc-gia/viet-nam`, `v1/api/quoc-gia/trung-quoc`, `v1/api/quoc-gia/han-quoc`, `v1/api/quoc-gia/au-my`.

### 2.2. Phân trang, Load More & Prefetch
- `getMainPage(page, request)` và `search(query, page)` ép `page.coerceAtLeast(1)`.
- `hasNext` tính qua `NguonCParser.hasNextPage(paginate, requestedPage, itemCount)`, chống lặp vô hạn khi backend trả `current_page < requestedPage`.
- **Prefetch trang kế tiếp:** Khi `hasNext && safePage >= 2`, tự động gọi `prefetchCatalogPage(..., safePage + 1)` hoặc `prefetchSearchPage(..., safePage + 1)` chạy nền (chia sẻ in-flight/TTL cache với request thường; bỏ qua ở trang 1 để không nhân đôi số request khi mở trang chủ).
- Khử trùng lặp slug trong cùng trang theo `lowercase` (`mapDistinctSearchResponses`).

### 2.3. Tìm kiếm (`Search` & `QuickSearch`)
- `hasQuickSearch = true`. `quickSearch(query)` gọi `search(query)` (trang 1).
- `search(query, page)` trả `SearchResponseList` kèm `hasNext`.
- Khi `fromSearch = true`, tên hiển thị ghép thêm tên gốc nếu khác tên Việt: `"$primaryName ($origName)"`.

### 2.4. Trang chi tiết phim (`load`) & Làm giàu Metadata (Enrichment)
- Gọi `getFilmDetail(url)` → `NguonCParser.preparseDetail(detail)` → `NguonCApi.fetchExternalMeta(detail, preparsed.isSeries, preparsed)`.
- Làm giàu song song từ **TMDB v3** và **Cinemeta**: diễn viên có avatar (`actors`, tối đa 24), điểm thang 10 (`scoreOutOf10`), nhãn độ tuổi chuẩn VN (`P`, `K`, `T13`, `T16`, `T18`), thời lượng chuẩn hóa (`durationMinutes`), backdrop 16:9 và metadata từng tập (`episodesByNumber`).

### 2.5. Poster Badge Động (`LocalHlsProxy /poster`)
- Mỗi `SearchResponse` trỏ `posterUrl` qua `http://127.0.0.1:<port>/poster?v=v15&u=...&b=<badgeMask>&src=<sourceId>`.
- **Zero detail API calls:** Badge được tính hoàn toàn từ bitmask `computePosterBadgeMask(language, currentEpisode)` (O(1) lookup, không gọi API chi tiết phim từ `/poster`).
- Cache trong RAM theo ngân sách dung lượng (`MAX_POSTER_CACHE_BYTES = 16 MB`, `MAX_CACHED_POSTERS = 160`, TTL `30 phút`), `Cache-Control: public, max-age=1800` cho Glide disk cache, coalesce request đồng thời qua `inFlightPosters`.

### 2.6. Luồng phát Video, Lọc Quảng cáo HLS & Casting (`loadLinks`)
- `hasDownloadSupport = true`.
- `loadLinks()` sắp xếp server theo ưu tiên: `Lồng tiếng` (0) → `Thuyết minh` (1) → `Phụ đề` (2) → `Khác` (4), khử trùng lặp, giải mã song song có giới hạn (`Semaphore(4)` với `amap`).
- **StreamC (`NguonCResolver`):** `POST` bootstrap HTTP/2, giải mã `aesgcm-v1` / `data-obf` / `#ENC-AESGCM` / packed JS, bọc playlist qua `LocalHlsProxy` để đổi segment `.png` thành `/seg/{id}/{idx}.ts` (`video/mp2t`).
- **Direct HLS + Lọc Quảng cáo (`KKPhimStreamResolver` + `HlsAdFilter`):**
  - Ưu tiên `link_m3u8` trực tiếp, tách `url` từ `player.phimapi.com/player/?url=...` nếu thiếu `link_m3u8`.
  - Đăng ký vào `LocalHlsProxy` với `adFilterEnabled = true` và `proxyDisguisedSegmentsOnly = true` (chỉ proxy qua `127.0.0.1` nếu segment giả mạo `.png`/ảnh; segment `.ts` sạch giữ nguyên URL CDN HTTPS/HTTP2 để phát trực tiếp).
  - Khi `isCasting = true` (Chromecast không truy cập được `127.0.0.1`), phát trực tiếp URL HTTPS gốc đã xác minh (`directEffectiveUrl`).

### 2.7. Vòng đời Plugin (`NguonCPlugin` & `KKPhimPlugin`)
- `load(context)`: `LocalHlsProxy.start()`, khởi tạo adapter/resolver/API, `registerMainAPI(...)` (và `registerExtractorAPI(StreamCExtractor)` ở Nguồn C).
- `beforeUnload()`: `unregisterAdapter(...)` (với adapter-backed plugin), `LocalHlsProxy.stop()`, đóng `resolver?.close()`, `adapter?.close()`, `api?.close()`.

---

## 3. Đặc tả Giao diện & Hành vi Người dùng

### 3.1. Phân ranh giới: Cloudstream tự render vs Extension quyết định
| Thành phần UI | Cloudstream tự render | Extension quyết định qua code |
|---|---|---|
| Trang chủ & Tìm kiếm | CardView lưới/hàng ngang, thanh tìm kiếm, load-more | 8 `HomePageList` (`isHorizontalImages = false`), `hasNext`, `posterUrl` (đã vẽ badge `/poster`), `name`, `year`, `quality` |
| Poster Badge | Chỉ vẽ `SearchQuality` góc trên-trái nếu `quality != null` | Vẽ pill badge góc trên-phải lên canvas chuẩn `720×1080` qua `/poster`; ép `quality = null` cho HD/FHD/4K (chỉ giữ `Cam`/`HdCam`/`CamRip`) |
| Trang chi tiết | Poster, backdrop, nút Play, tags, plot, carousel diễn viên tròn, tab Season, list Tập | `MovieLoadResponse` vs `TvSeriesLoadResponse`, `TvType`, `title`, `actors` (đưa người có ảnh lên đầu), `seasonNames` (tên server), `Episode` |
| Trình phát | ExoPlayer / Media3 UI, chọn nguồn, chọn phụ đề, tua/seek | `ExtractorLink` (`<ProviderName> - <Server>`), `SubtitleFile`, `isCasting` routing |

### 3.2. Đặc tả Poster & Badge trên Card (`LocalHlsProxy v15`)
- **Canvas chuẩn cố định (`720×1080`, tỷ lệ 2:3):** Mọi ảnh poster nguồn có tỷ lệ bất kỳ (`2:3`, `9:16`, `3:4`, `16:9`, `2000×3000`) được center-crop trước vào khung `720×1080` (`computeCanonicalCenterCropSrcRect`) để đảm bảo vị trí và kích thước badge đồng nhất 100% trên mọi card.
- **4 Sprite tĩnh & Tái sử dụng bộ nhớ:** Vẽ sẵn 4 `canonicalBadgeSprites` (`BADGE_SIZE_SCALE = 1.5f`), dùng `canvasBitmapPool` và `reusableEncodeStream` để tránh GC churn; xuất ảnh PNG lossless (`Semaphore(4)`).
- **Thứ tự & Màu sắc Badge (chỉ tên server, không gắn số tập trên card):**
  1. `Lồng tiếng` (`0xF6C2410C` — Cam đậm)
  2. `Thuyết minh` (`0xF61D4ED8` — Xanh dương)
  3. `Phụ đề` (`0xF618181B` — Đen than)
  4. `Trailer` (`0xF6BE123C` — Đỏ thẫm) — chỉ hiện khi `current_episode` rỗng, `"0"`, `"Tập 0"`, hoặc chứa `"trailer"`/`"sắp chiếu"`/`"preview"`/`"teaser"`.

### 3.3. Đặc tả Trang Chi Tiết & Danh Sách Tập
- **Tiêu đề (`formatDetailTitle`):** `"$primary - $original"` nếu khác nhau, ngược lại 1 tên.
- **Phim lẻ vs Phim bộ:**
  - Phim lẻ ≤ 1 server → `MovieLoadResponse` (`Movie`/`AnimeMovie`), nút Play trực tiếp (hoặc `comingSoon = true`).
  - Phim lẻ ≥ 2 server → `TvSeriesLoadResponse` nhưng giữ `type = Movie`/`AnimeMovie`, mỗi server là 1 tab `SeasonData`.
  - Phim bộ → `TvSeriesLoadResponse` (`Anime`, `AsianDrama`, hoặc `TvSeries`), mỗi server là 1 tab `SeasonData` riêng biệt.
- **Tập phim (`Episode`):** Tập số chuẩn đặt `episode = N, name = null` (hoặc tên tập TMDB/Cinemeta đã bỏ tiền tố `"Tập N:"`), sắp xếp tăng dần theo `sortWeight`.

---

## 4. Model Dữ liệu & Cấu trúc Metadata

### 4.1. Shared DTO (`shared/.../NguonCModels.kt`)
- Danh sách & Chi tiết: `NguonCListResponse`, `NguonCPaginate`, `NguonCCatalogMeta`, `NguonCFilmItem`, `NguonCDetailResponse`, `NguonCMovieDetail`, `NguonCEpisodeServer`, `NguonCEpisodeItem`, `NguonCTmdbInfo`, `NguonCImdbInfo`.
- Playback payload: `NguonCLinkPayload(movieSlug, quality, sources)` và `NguonCServerSource(serverName, episodeName, episodeSlug, embed, m3u8)`.
- StreamC, TMDB & Cinemeta: `StreamCBootstrap*`, `Tmdb*`, `Cinemeta*`.

### 4.2. Source-Specific DTO (`KKPhimProvider/.../KKPhimModels.kt`)
- `KKPhimListEnvelope`, `KKPhimListDataDto`, `KKPhimDetailEnvelope`, `KKPhimMovieDto`, `KKPhimServerDto`, `KKPhimEpisodeDto`, `KKPhimTaxonomyEnvelope` — được `KKPhimAdapter` chuyển đổi sang `NguonCListResponse` / `NguonCDetailResponse`.

### 4.3. Model Trung gian (`NguonCParser.kt` & `HlsAdFilter.kt`)
- `AudioServerKind`, `PosterBadge`, `EpisodeMeta`, `ExternalMeta`, `NormalizedEpisodeSpec`, `ServerEpisodeEntry`, `ServerSeasonSection`, `PreparsedDetail`.
- `HlsAdFilter.FilterResult(playlist, removedSegmentCount, removedBlockCount, keptSegmentCount, removedDurationSeconds)`.

---

## 5. Luồng Xử lý Từng Chức năng

1. **Trang chủ (`getMainPage`) & Tìm kiếm (`search`/`quickSearch`):**
   `NguonCProvider` (hoặc `AdapterBackedProvider`) → `NguonCApi` / `FilmSourceAdapter` → `mapDistinctSearchResponses()` → `toSearchResponse()` (gắn `LocalHlsProxy.buildPosterUrl(..., badgeMask, sourceId)`) → `hasNextPage()` + prefetch nếu `hasNext && safePage >= 2`.
2. **Poster (`/poster`):**
   Glide gọi `GET /poster?v=v15&u=...&b=<mask>&src=<sourceId>` → check `posterCache` (16 MB LRU, 30 phút) → coalesce `inFlightPosters` → `badgesFromMask(mask)` → tải ảnh gốc (với `Referer` theo `sourceId`) → center-crop `720×1080` + ghép sprite badge → PNG response.
3. **Chi tiết (`load`):**
   `getFilmDetail(url)` → `preparseDetail()` → `NguonCApi.fetchExternalMeta()` (TMDB + Cinemeta) → `toLoadResponse()`.
4. **Playback (`loadLinks`):**
   `parseLinkPayload()` → sort ưu tiên & dedup → `NguonCResolver` (Nguồn C) hoặc `KKPhimStreamResolver` (KKPhim) → `HlsAdFilter` (nếu `adFilterEnabled`) + `LocalHlsProxy.registerPlaylist()` → emit `SubtitleFile` & `ExtractorLink`.

---

## 6. Kiến trúc Source Code & Vai trò Từng File

```text
├── build.gradle.kts / settings.gradle.kts          # Multi-project Gradle, gắn shared/ vào cả 2 subproject
├── shared/src/main/kotlin/com/nguonc/
│   ├── adapter/FilmSourceAdapter.kt                # FilmSourceAdapter, SourceStreamResolver, AdapterBackedProvider
│   ├── hls/HlsAdFilter.kt                          # Lọc block quảng cáo HLS (RFC 8216), giữ convertvN/key/map
│   ├── LocalHlsProxy.kt                            # Loopback HTTP proxy (/poster v15, /pl.m3u8, /seg, /sub.m3u8)
│   ├── NguonCApi.kt                                # Client Nguồn C + TMDB/Cinemeta enrichment + cache/dedup
│   ├── NguonCModels.kt                             # Shared DTOs & Playback payload
│   ├── NguonCParser.kt                             # Parser, bitmask badge, chuẩn hóa tập/server, LoadResponse mapper
│   └── NguonCResolver.kt                           # StreamCExtractor & giải mã StreamC (aesgcm-v1, #ENC-AESGCM)
├── NguonCProvider/src/main/kotlin/com/nguonc/
│   ├── NguonCPlugin.kt                             # @CloudstreamPlugin đăng ký StreamCExtractor & NguonCProvider
│   └── NguonCProvider.kt                           # MainAPI trực tiếp dùng NguonCApi + NguonCResolver
└── KKPhimProvider/src/main/kotlin/com/nguonc/sources/kkphim/
    ├── KKPhimPlugin.kt                             # @CloudstreamPlugin đăng ký KKPhimProvider & unregisterAdapter
    ├── KKPhimProvider.kt                           # Kế thừa AdapterBackedProvider
    ├── KKPhimAdapter.kt                            # FilmSourceAdapter cho phimapi.com (đảo chiều ảnh, domain migration)
    ├── KKPhimModels.kt                             # Jackson DTO cho PhimAPI v1 & classic
    └── KKPhimResolver.kt                           # KKPhimStreamResolver (direct M3U8, HlsAdFilter, isCasting bypass)
```

---

## 7. API, Dependency và Helper đang sử dụng

- **Cloudstream3 (`com.lagradost:cloudstream3:pre-release`):** `MainAPI`, `Plugin`, `ExtractorApi`, `app`, `amap`, `newHomePageResponse`, `newSearchResponseList`, `newMovieSearchResponse`, `newAnimeSearchResponse`, `newMovieLoadResponse`, `newTvSeriesLoadResponse`, `newEpisode`, `newSubtitleFile`, `newExtractorLink`, `loadExtractor`, `getPacked`, `getAndUnpack`, `httpsify`, `fixUrlNull`, `base64DecodeArray`, `cloudstreamMapper`.
- **Thư viện:** `kotlinx-coroutines-core:1.8.0`, `NiceHttp:0.4.11` / `OkHttp3`, `jsoup:1.18.3`, `jackson-module-kotlin:2.13.1` (khóa ≤ 2.13.1).
- **Android / Java:** `Bitmap`/`Canvas`/`Paint`, `ServerSocket`, `ThreadPoolExecutor` (có `ClientTask` đóng socket khi queue đầy), `AES/GCM/NoPadding`, `HmacSHA256`, `SHA-256`.

---

## 8. Quy tắc Mapping Dữ liệu & UI

- **Chiều ảnh chuẩn trong Shared Model (`NguonCFilmItem` / `NguonCMovieDetail`):**
  - `thumbUrl` = Ảnh **dọc 2:3** (`posterUrl` trên Cloudstream). *(Nguồn C giữ nguyên; KKPhim phải map `poster_url` → `thumbUrl`)*.
  - `posterUrl` = Ảnh **ngang 16:9** (`backgroundPosterUrl` trên Cloudstream). *(Nguồn C giữ nguyên; KKPhim phải map `thumb_url` → `posterUrl`)*.
- **Các quy tắc chuẩn hóa dùng chung:** `parseYear` (`1900..2100`), `parseDurationMinutes` (chỉnh phim bộ > 180 phút bằng TMDB), `normalizeAgeRatingLabel` (`P/K/T13/T16/T18`), `parseSearchQuality` (chỉ CAM/HDCAM/CamRip), `normalizeEpisodeSpec`, `normalizeServerDisplayName`, `isSeriesFromCounts`.

---

## 9. Logic Lấy Link Phát, Lọc Quảng cáo & Extractor

1. **Nguồn C (`NguonCResolver`):** Direct `.m3u8`/`.mp4` → StreamC HTTP/2 `POST` bootstrap (`aesgcm-v1`, `data-obf`, `#ENC-AESGCM`, packed JS) → `loadExtractor()` → `LocalHlsProxy.registerPlaylist()` (rewrite toàn bộ segment `.png` thành `/seg/{id}/{idx}.ts`).
2. **KKPhim (`KKPhimStreamResolver` + `HlsAdFilter`):**
   - Thử `link_m3u8` trực tiếp hoặc tách tham số `url=` từ `player.phimapi.com/player/?url=...`.
   - Áp dụng `HlsAdFilter.filterAds()`: loại bỏ các block quảng cáo chèn ngoài thư mục phim (`/v9/<hex>/segment_*.ts`, `/adjump/`, `/ads/` kèm `#EXT-X-KEY:METHOD=NONE`), **nhưng giữ nguyên** các chunk `convertv7/`/`convertv9/`/`convertv10/` thuộc timeline phim và bỏ qua lọc nếu stream dùng AES-128/SAMPLE-AES không có `IV=` tường minh.
   - Bật `proxyDisguisedSegmentsOnly = true`: segment `.ts` sạch phát thẳng từ CDN, chỉ segment giả `.png` đi qua proxy. Khi `isCasting = true`, trả URL HTTPS gốc.

---

## 10. Error Handling, Fallback & Trường hợp Đặc biệt

- **HTTP & Retry:** Timeout `15s` (API/Resolver), `6s` (TMDB/Cinemeta). Không retry `400/401/403/404/410/422/429`; retry tối đa 1 lần (`450ms`) cho `5xx`/lỗi mạng.
- **An toàn Thread & Coroutine:** Rethrow `CancellationException`; `LocalHlsProxy` gắn `silentUncaughtHandler` và hủy `Call.cancel()` khi client đóng socket lúc tua phim; `ClientTask` đóng socket nếu executor quá tải.
- **Cô lập lỗi & Fallback:** Lỗi 1 server trong `amap` không ảnh hưởng server khác; TMDB lỗi fallback sang `casts`; không có tập đặt `comingSoon = true`; tuyệt đối không bypass Turnstile/CAPTCHA.

---

## 11. Phân tách: Phần Dùng Chung (`shared`) vs Phần Phụ Thuộc Nguồn

- **`shared/` (Dùng chung):** `FilmSourceAdapter`, `SourceStreamResolver`, `AdapterBackedProvider`, `NguonCModels` (Shared DTOs + TMDB/Cinemeta), `NguonCParser`, `NguonCApi` (phần `fetchExternalMeta`), `LocalHlsProxy`, `HlsAdFilter`.
- **Phụ thuộc nguồn:** `NguonCApi` (8 endpoint Nguồn C) + `NguonCResolver` + `NguonCProvider` trong `NguonCProvider/`; và `KKPhimModels` + `KKPhimAdapter` + `KKPhimStreamResolver` + `KKPhimProvider` trong `KKPhimProvider/`.

---

## 12. Yêu cầu Bắt buộc Khi Tích hợp Nguồn Mới

1. Kế thừa `AdapterBackedProvider` và implement `FilmSourceAdapter` + `SourceStreamResolver` trong module riêng (hoặc package riêng).
2. Đăng ký/hủy đăng ký adapter với `LocalHlsProxy.registerAdapter` / `unregisterAdapter` trong `Plugin`.
3. Map đúng chiều ảnh (`thumbUrl` dọc, `posterUrl` ngang) và `NguonCPaginate`.
4. Không cache URL stream có hạn ở tầng adapter, không bypass Turnstile/CAPTCHA, giữ tương thích Android API 21.

---

## 13. Checklist Kiểm tra Tính Tương đồng Sau Tích hợp

- [ ] Trang chủ 8 danh mục card dọc, poster `720×1080` có badge góc trên-phải sắc nét, đúng `Referer` theo `src`.
- [ ] Chỉ CAM/HDCAM/CamRip hiện `SearchQuality`; `hasNext` & prefetch (`safePage >= 2`) hoạt động ổn định.
- [ ] Tìm kiếm hiển thị `"Tên Việt (Tên Gốc)"`; trang chi tiết hiển thị đúng `MovieLoadResponse` / `TvSeriesLoadResponse` & tab server `SeasonData`.
- [ ] Playback hoạt động cả phát thường lẫn `isCasting = true`, tua/seek không gây Safe Mode.

---

## 14. Các Vấn đề Chưa Xác minh Được

1. **Kiểm thử UI trên thiết bị Android / Android TV vật lý:** Các bộ test (`NguonCProviderTest.kt`, `KKPhimIntegrationTest.kt`) chạy trên JVM qua `OkHttpClient`, chưa kiểm thử tương tác trực tiếp trên màn hình ứng dụng Cloudstream.
2. **Ràng buộc HTTP/2 ALPN & Turnstile của `streamc.xyz`:** Từ chối HTTP/1.1 thuần (403) và có thể bật Turnstile khi IP bị đánh dấu.
3. **Phụ đề rời (`.vtt`/`.srt`) trên dữ liệu live:** Mới xác minh qua unit test giả lập.
4. **Legacy code còn giữ trong `shared`:** `LocalHlsProxy` vẫn giữ route `/seg.ts` và `NguonCParser` vẫn giữ `groupAndSortEpisodes()` dù luồng hiện tại dùng `/seg/{id}/{idx}.ts` và `buildServerSeasons()`.
