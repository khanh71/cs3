# EXTENSION_SPEC.md — Đặc tả Kỹ thuật Hoàn chỉnh Cloudstream Extension (`NguonCProvider`)

Tài liệu này mô tả toàn bộ chức năng, giao diện hiển thị, hành vi người dùng, mô hình dữ liệu, luồng xử lý và kiến trúc source code của extension **Nguồn C** (`NguonCProvider`) trên **Cloudstream 3**. Mục tiêu là làm nền tảng chuẩn để thay thế hoàn toàn API / nguồn dữ liệu nhưng vẫn giữ nguyên 100% UI, logic nghiệp vụ và trải nghiệm người dùng.

---

## 1. Tổng quan Extension

- **Tên hiển thị trên Cloudstream (`name`):** `Nguồn C`
- **Ngôn ngữ (`lang`):** `vi` (Tiếng Việt)
- **Package & Entry point:** `com.nguonc.NguonCPlugin` (`@CloudstreamPlugin`)
- **Provider chính:** `com.nguonc.NguonCProvider` kế thừa `com.lagradost.cloudstream3.MainAPI`
- **Extractor phụ trợ:** `com.nguonc.StreamCExtractor` kế thừa `com.lagradost.cloudstream3.utils.ExtractorApi`
- **Nguồn dữ liệu gốc:** `https://phim.nguonc.com` (REST API: `https://phim.nguonc.com/api`)
- **Các loại nội dung hỗ trợ (`supportedTypes` / `tvTypes`):**
  - `TvType.Movie` (Phim lẻ)
  - `TvType.TvSeries` (Phim bộ)
  - `TvType.Anime` (Hoạt hình nhiều tập)
  - `TvType.AnimeMovie` (Hoạt hình lẻ)
  - `TvType.AsianDrama` (Phim châu Á: Hàn Quốc, Trung Quốc, Nhật Bản, Thái Lan, Đài Loan, Hồng Kông)
- **Cấu hình đóng gói (`NguonCProvider/build.gradle.kts` & `build.gradle.kts`):**
  - `version = 11`, `status = 1` (Ok), `requiresResources = false`
  - Android `minSdk = 21`, `compileSdk = 35`, `targetSdk = 35`, JVM target `1.8`
  - Kotlin `2.3.0`, AGP `8.7.3`, `com.github.recloudstream:gradle:81b1d424d2`
  - Output: `NguonCProvider/build/NguonCProvider.cs3` (bản phát hành `dist/NguonCProvider.cs3`) và `build/plugins.json`.

---

## 2. Danh sách Chức năng Hiện tại

### 2.1. Trang chủ & Danh mục (`MainPage`)
- `hasMainPage = true`. Hiển thị đúng **8 danh mục** theo thứ tự cố định trong `NguonCProvider.mainPage`:
  1. `films/danh-sach/phim-le` → `"Phim lẻ"`
  2. `films/danh-sach/phim-bo` → `"Phim bộ"`
  3. `films/danh-sach/tv-shows` → `"TV Shows"`
  4. `films/danh-sach/hoat-hinh` → `"Hoạt hình"`
  5. `films/quoc-gia/viet-nam` → `"Phim Việt Nam"`
  6. `films/quoc-gia/trung-quoc` → `"Phim Trung Quốc"`
  7. `films/quoc-gia/han-quoc` → `"Phim Hàn Quốc"`
  8. `films/quoc-gia/my` → `"Phim Âu Mỹ"`
- Tất cả các danh mục đều dùng card dọc (`HomePageList(..., isHorizontalImages = false)`).
- `NguonCApi` hỗ trợ đầy đủ 8 nhóm endpoint chính thức của Nguồn C (kể cả các filter mở rộng chưa gắn trực tiếp lên `mainPage` như `the-loai`, `nam-phat-hanh`, `ngon-ngu`, `phim-moi-cap-nhat`).

### 2.2. Phân trang & Load More
- Cả `getMainPage(page, request)` và `search(query, page)` đều hỗ trợ phân trang (`page >= 1`, ép `page.coerceAtLeast(1)`).
- `hasNext` được tính qua `NguonCParser.hasNextPage(paginate, requestedPage, itemCount)` dựa trên `current_page`, `total_page` (hoặc suy ra từ `total_items / items_per_page`).
- Chống lặp vô hạn khi backend trả `current_page < requestedPage` bằng cách lấy `maxOf(safeRequested, paginate?.currentPage ?: safeRequested)`.
- Loại bỏ trùng lặp slug trong cùng trang theo `lowercase` (`mapDistinctSearchResponses`).

### 2.3. Tìm kiếm (`Search` & `QuickSearch`)
- `hasQuickSearch = true`.
- `quickSearch(query)` gọi trực tiếp `search(query)` (trang 1, trả `List<SearchResponse>`).
- `search(query, page)` trả `SearchResponseList` kèm `hasNext` để cuộn tải thêm.
- Chuẩn hóa từ khóa: `trim().replace(WHITESPACE_REGEX, " ")`, bỏ qua nếu rỗng.
- Khi `fromSearch = true`, tên hiển thị ghép cả tên gốc nếu khác tên tiếng Việt: `"$primaryName ($origName)"` giúp người dùng nhận diện phim khi tìm bằng tiếng Anh/Romaji.

### 2.4. Trang chi tiết phim (`load`) & Làm giàu Metadata (Enrichment)
- Nhận URL hoặc slug, trích xuất `slug` sạch qua `NguonCParser.extractSlug()`.
- Gọi `api.getFilmDetail(url)` lấy `NguonCMovieDetail`, tiền xử lý một lần qua `NguonCParser.preparseDetail(detail)`.
- Gọi `api.fetchExternalMeta(detail, preparsed.isSeries, preparsed)` để làm giàu bất đồng bộ từ **TMDB v3 API** và **Cinemeta** (nếu có):
  - Avatar + tên + vai diễn của diễn viên (`actors`, tối đa 24 người).
  - Điểm đánh giá thang 10 (`scoreOutOf10`).
  - Nhãn độ tuổi chuẩn Việt Nam (`contentRating`: `P`, `K`, `T13`, `T16`, `T18`).
  - Thời lượng chuẩn hóa (`durationMinutes`), sửa lỗi phim bộ bị ghi tổng thời lượng cả mùa (> 180 phút).
  - Backdrop 16:9 (`backdropUrl`) và metadata từng tập (`episodesByNumber`: tên tập, ảnh still, mô tả, điểm, ngày phát sóng, thời lượng tập).
- Phân loại phim lẻ 1 server (`MovieLoadResponse`) vs phim lẻ đa server / phim bộ (`TvSeriesLoadResponse` với các tab `SeasonData` tương ứng từng server âm thanh).

### 2.5. Poster Badge Động (`LocalHlsProxy /poster`)
- Mỗi `SearchResponse` trên trang chủ / tìm kiếm có `posterUrl` được trỏ qua loopback proxy `http://127.0.0.1:<port>/poster?v=v14&u=...&b=<mask>&src=...`.
- Proxy tính badge từ **bitmask 4-bit** (`Lồng tiếng` = 1, `Thuyết minh` = 2, `Phụ đề` = 4, `Trailer` = 8) được sinh trực tiếp từ dữ liệu danh sách phim (`language`, `currentEpisode`) trong `toSearchResponse()` — không đọc cache chi tiết, không gọi API chi tiết phim, không lặp lại Unicode/regex parsing bên proxy.
- Ảnh badge pill được render vector **1 lần duy nhất** cho mỗi kích thước `(targetW, targetH, kind)` và lưu trong `badgeSpriteCache` (tối đa 24 sprite); các poster sau chỉ blit 1:1 sprite lên bitmap gốc (ưu tiên `inMutable` trực tiếp khi ảnh đã nằm trong `[720, 1080]`, và dùng `inSampleSize` an toàn cho ảnh quá lớn `> 2×`), xuất JPEG 92 (fallback PNG).

### 2.6. Luồng phát Video & Giải mã (`loadLinks` & `Playback`)
- `hasDownloadSupport = true`.
- `loadLinks(data, isCasting, subtitleCallback, callback)`:
  - Parse `NguonCLinkPayload` từ `data`.
  - Sắp xếp server theo ưu tiên: `Lồng tiếng` (0) → `Thuyết minh` (1) → `Phụ đề` (2) → `Khác` (4), khử trùng lặp `(embed, m3u8)`.
  - Nếu có 1 source: chạy trực tiếp (fast path). Nếu có nhiều source: chạy song song có giới hạn (`Semaphore(4)` qua `amap`) và phát callback đúng thứ tự ưu tiên.
  - `NguonCResolver` xử lý:
    1. Direct `.m3u8` / `.mp4` / `.mkv`.
    2. StreamC (`*.streamc.xyz` / `/embed.php?hash=...`) qua HTTP/2 `POST` bootstrap, giải mã `aesgcm-v1`, giải mã legacy `data-obf` + `#ENC-AESGCM`, giải nén packed JS (`getAndUnpack`).
    3. Ủy quyền `loadExtractor()` của Cloudstream cho host bên thứ 3.
  - Toàn bộ playlist `#EXTM3U` của StreamC được đăng ký vào `LocalHlsProxy` (`http://127.0.0.1:<port>/pl.m3u8?id=...`) để rewrite các segment `.png` giả mạo thành `/seg/{id}/{idx}.ts` với `Content-Type: video/mp2t` và hỗ trợ `Range` / `206 Partial Content` khi tua phim.

### 2.7. Vòng đời Plugin (`NguonCPlugin`)
- `load(context)`: Khởi động `LocalHlsProxy.start()`, khởi tạo `NguonCApi` và `NguonCResolver`, đăng ký `StreamCExtractor` và `NguonCProvider`.
- `beforeUnload()`: Dừng `LocalHlsProxy.stop()`, đóng `resolver?.close()` và `api?.close()` để giải phóng socket, thread pool, coroutine scope và cache khi cập nhật hoặc gỡ plugin.

---

## 3. Đặc tả Giao diện & Hành vi Người dùng

### 3.1. Phân ranh giới: Cloudstream tự render vs Extension quyết định
| Thành phần UI | Cloudstream tự render | Extension quyết định qua code |
|---|---|---|
| Layout Trang chủ & Tìm kiếm | Lưới/hàng ngang các CardView, thanh tìm kiếm, nút "Xem thêm" / scroll load-more | Danh sách `HomePageList` (8 hàng, `isHorizontalImages = false`), `hasNext`, `posterUrl` (đã vẽ badge qua `/poster`), `name`, `year`, `quality` |
| Poster Badge | Không có badge âm thanh mặc định; chỉ tự vẽ `SearchQuality` góc trên-trái nếu `quality != null` | Tự vẽ pill badge tên máy chủ góc trên-phải lên bitmap poster qua `LocalHlsProxy /poster`; ép `quality = null` cho phim HD/FHD/4K/WebDL (chỉ giữ `Cam`/`HdCam`/`CamRip`) |
| Trang chi tiết phim | Khung poster, backdrop, nút Play/Resume, danh sách tag, mô tả, hàng diễn viên tròn, tab Season, danh sách Tập | Chọn `MovieLoadResponse` hay `TvSeriesLoadResponse`, `TvType`, `title`, `posterUrl`, `backgroundPosterUrl`, `score`, `contentRating`, `duration`, `tags`, `actors` (đưa người có ảnh lên đầu), `seasonNames` (tên server), `Episode` |
| Trình phát Video | ExoPlayer / Media3 UI, chọn nguồn phát (`ExtractorLink`), chọn phụ đề (`SubtitleFile`), tua/seek | Danh sách `ExtractorLink` (tên `Nguồn C - <Server>`, URL loopback HLS `.m3u8`, headers/referer, quality), danh sách `SubtitleFile` |

### 3.2. Đặc tả Poster & Badge trên Card
- **Tỷ lệ card:** Dọc (`isHorizontalImages = false`), tỷ lệ hiển thị chuẩn Cloudstream ~`0.632` (`110dp × 174dp`).
- **Ảnh nền:** Upscale ảnh nguồn nhỏ (< 720px) lên tối thiểu `720px` (tối đa `1080px`) trước khi vẽ vector (`BADGE_SIZE_SCALE = 1.5f`), bù trừ centerCrop (`computeTopRightSafeViewport`) để badge không bị bo góc CardView cắt mất.
- **Thứ tự badge (từ trên xuống dưới, tối đa không vượt quá 85% chiều cao vùng an toàn):**
  1. `Lồng tiếng` — Màu cam đậm (`0xF6C2410C`)
  2. `Thuyết minh` — Màu xanh dương (`0xF61D4ED8`)
  3. `Phụ đề` — Màu đen than (`0xF618181B`)
  4. `Trailer` — Màu đỏ thẫm (`0xF6BE123C`) — chỉ hiển thị khi chưa có tập phát được hoặc trạng thái trailer/sắp chiếu.
- **Text trên badge:**
  - Luôn chỉ hiển thị tên máy chủ (không kèm số tập): `"Lồng tiếng"`, `"Thuyết minh"`, `"Phụ đề"`, hoặc `"Trailer"`.
  - Dữ liệu lấy trực tiếp từ danh sách phim (`language`, `currentEpisode`), không gọi API chi tiết.

### 3.3. Đặc tả Trang Chi Tiết & Danh Sách Tập
- **Tiêu đề (`formatDetailTitle`):** Nếu có cả `name` và `original_name` và khác nhau (không phân biệt hoa thường) → `"$primary - $original"`. Ngược lại chỉ hiển thị 1 tên.
- **Phân biệt Phim lẻ vs Phim bộ:**
  - **Phim lẻ 1 server (hoặc 0 server):** Trả `MovieLoadResponse` (`TvType.Movie` hoặc `TvType.AnimeMovie`). Cloudstream hiển thị nút **Phát** trực tiếp (hoặc `comingSoon = true` nếu chưa có link).
  - **Phim lẻ có ≥ 2 server:** Trả `TvSeriesLoadResponse` nhưng giữ `type = TvType.Movie` (hoặc `TvType.AnimeMovie`), mỗi server là một tab `SeasonData` (`"Lồng Tiếng"`, `"Thuyết Minh"`, `"Phụ Đề"`...) chứa tập `"Full"` để người dùng chọn đúng bản âm thanh trước khi phát.
  - **Phim bộ / Anime / AsianDrama:** Trả `TvSeriesLoadResponse` (`TvType.Anime`, `TvType.AsianDrama`, hoặc `TvType.TvSeries`). Mỗi server là 1 tab `SeasonData` riêng biệt (không gộp server).
- **Hiển thị Tập phim (`Episode`):**
  - Tập số chuẩn (`1`, `01`, `Tập 1`, `12 End`...) có `episode = N` và `name = null` (nếu không có tên tập từ TMDB/Cinemeta) → Cloudstream tự render `"Tập 1"`, `"Tập 2"`... Nếu có tên tập TMDB/Cinemeta (đã loại bỏ tiền tố `"Tập N:"` trùng lặp) → render `"1. <Tên tập>"`.
  - Tập chia phần (`"Tập 5 Phần 2"`, `"12A"`) → `name = "Phần 2"` / `"Phần A"` (hoặc `"<Tên tập> (Phần 2)"`).
  - Tập lẻ (`"12.5"`) → `name = "Tập 12.5"`.
  - Tập đặc biệt (`OVA`, `OAD`, `ONA`, `Đặc biệt`, `Trailer`, `Full`) → giữ nhãn chuẩn hóa, `episode = null` (riêng `Full` có `episode = 1`).
  - **Thứ tự sắp xếp tập:** Tăng dần theo `sortWeight` (`Double`): tập số theo giá trị số (`1.0`, `1.01`, `12.5`), đặc biệt (`500_000.0+`), trailer (`900_000.0+`), fallback (`1_000_000.0+`).
- **Hàng Diễn viên (`actors`):** Sắp xếp toàn bộ diễn viên có ảnh (`profile_path != null`) lên trước diễn viên không có ảnh, vì Cloudstream chỉ bật carousel avatar tròn khi `actors.firstOrNull()?.actor?.image?.isNotBlank() == true`.

---

## 4. Model Dữ liệu & Cấu trúc Metadata (`NguonCModels.kt` & `NguonCParser.kt`)

### 4.1. DTO API Nguồn C (`NguonCModels.kt`)
- `NguonCListResponse`: `status`, `message`, `paginate: NguonCPaginate?`, `cat: NguonCCatalogMeta?`, `items: List<NguonCFilmItem>?`.
- `NguonCPaginate`: `current_page`, `total_page`, `total_items`, `items_per_page`.
- `NguonCFilmItem`: `id`, `name`, `slug`, `original_name`, `thumb_url`, `thumb_url_webp`, `poster_url`, `poster_url_webp`, `created`, `modified`, `description`, `total_episodes: Any?`, `current_episode`, `time`, `quality`, `language`, `director`, `casts`, `year: Any?`, `tmdb: NguonCTmdbInfo?`, `imdb: NguonCImdbInfo?`.
- `NguonCDetailResponse`: `status`, `message`, `movie: NguonCMovieDetail?`.
- `NguonCMovieDetail`: tương tự `NguonCFilmItem` + `category: JsonNode?` (xử lý được cả JSON Object `{"1":...}` lẫn JSON Array `[]`) + `episodes: List<NguonCEpisodeServer>?`.
- `NguonCEpisodeServer`: `server_name`, `items: List<NguonCEpisodeItem>?`.
- `NguonCEpisodeItem`: `name`, `slug`, `embed`, `m3u8`.

### 4.2. Model Payload Playback Nội bộ (`NguonCModels.kt`)
- `NguonCLinkPayload`: `movieSlug`, `quality`, `sources: List<NguonCServerSource>`. Được serialize thành JSON vào `MovieLoadResponse.dataUrl` hoặc `Episode.data`.
- `NguonCServerSource`: `serverName`, `episodeName`, `episodeSlug`, `embed`, `m3u8`.

### 4.3. Model StreamC, TMDB & Cinemeta (`NguonCModels.kt`)
- StreamC: `StreamCBootstrapSeed`, `StreamCBootstrapEnvelope` (`format`, `iv`, `data`, `video`, `turnstileEnabled`, `preissued`, `tracks`, `subtitles`), `StreamCPreissued`, `StreamCSubtitleTrack`, `StreamCLegacyObf`.
- TMDB: `TmdbMediaResponse`, `TmdbSeasonSummary`, `TmdbSeasonDetailResponse`, `TmdbEpisodeItem`, `TmdbCreditsResponse`, `TmdbAggregateCreditsResponse`, `TmdbReleaseDatesEnvelope`, `TmdbContentRatingsEnvelope`, `TmdbFindResponse`, `TmdbSearchResponse`.
- Cinemeta: `CinemetaResponse`, `CinemetaMeta`, `CinemetaVideoItem`.

### 4.4. Model Trung gian Trong `NguonCParser.kt`
- `AudioServerKind`: enum `LONG_TIENG(0)`, `THUYET_MINH(1)`, `PHU_DE(2)`, `TRAILER(3)`, `OTHER(4)`.
- `PosterBadge(kind, label)` → `displayText` (trả về `label`, không kèm số tập).
- `EpisodeMeta(name, posterUrl, description, scoreOutOf10, airDateEpochMs, runTimeMinutes)`.
- `ExternalMeta(actors, scoreOutOf10, contentRating, durationMinutes, backdropUrl, episodesByNumber, movieEpisodeMeta)`.
- `NormalizedEpisodeSpec(episodeNumber, cloudstreamName, canonicalLabel, sortWeight)`.
- `ServerEpisodeEntry(rawName, rawSlug, spec, firstSeenIndex, source)`.
- `ServerSeasonSection(seasonNumber, displayName, rawServerName, kind, episodes)`.
- `PreparsedDetail`: gom toàn bộ kết quả parse chi tiết (`categories`, `formats`, `genres`, `countries`, `categoryYears`, `totalEpisodes`, `distinctEpisodeCount`, `distinctNonTrailerEpisodeCount`, `isSeries`, `serverSeasons`, `minEpisodeNumber`, `maxEpisodeNumber`) để dùng chung giữa `load()`, `fetchExternalMeta()` và `toLoadResponse()`.

---

## 5. Luồng Xử lý Từng Chức năng

1. **Luồng Trang chủ (`getMainPage`):**
   `NguonCProvider.getMainPage(page, request)` → `NguonCApi.getFilmsByEndpointPath(request.data, safePage)` (cache 2 phút + in-flight dedup) → `NguonCParser.mapDistinctSearchResponses()` → `toSearchResponse()` (gắn `LocalHlsProxy.buildPosterUrl()`) → `hasNextPage()` → `newHomePageResponse(...)`.
2. **Luồng Tìm kiếm (`quickSearch` / `search`):**
   `NguonCProvider.search(query, page)` → `NguonCApi.searchFilms(query, safePage)` (cache 90 giây) → `mapDistinctSearchResponses(fromSearch = true)` → `newSearchResponseList(mapped, hasNext)`.
3. **Luồng Chi tiết Phim (`load`):**
   `NguonCProvider.load(url)` → `NguonCApi.getFilmDetail(url)` (cache 5 phút) → `NguonCParser.preparseDetail(detail)` → `NguonCApi.fetchExternalMeta(detail, isSeries, preparsed)` (cache 30 phút; chạy song song TMDB credits `en-US`, TMDB season episodes, Cinemeta) → `NguonCParser.toLoadResponse(detail, externalMeta, preparsed)`.
4. **Luồng Vẽ Poster (`LocalHlsProxy /poster`):**
   Glide/Coil của Cloudstream gọi `GET http://127.0.0.1:<port>/poster?v=v14&u=...&b=<mask>&src=...` → kiểm tra `posterCache` (30 phút, tối đa 160 ảnh / 16 MB; header `Cache-Control: public, max-age=1800` tận dụng disk cache của Glide) theo key chuẩn hóa `src|targetUrl|badgeMask` → coalesce qua `inFlightPosters` → tra `badgesFromMask(mask)` & `badgeHeaderFromMask(mask)` O(1) → tải ảnh gốc (`fetchUpstreamImageBytes`) → `renderBadgesOntoPoster` (bounds pass + `inSampleSize` an toàn + `inMutable` tại chỗ khi không cần resize + blit sprite từ `badgeSpriteCache` + `Semaphore(4)`, xuất JPEG 92 / fallback PNG) → trả HTTP 200 kèm header `X-NguonC-Badges`.
5. **Luồng Lấy Link Phát (`loadLinks`):**
   `NguonCProvider.loadLinks(data, ...)` → `NguonCParser.parseLinkPayload(data)` → sắp xếp ưu tiên & khử trùng lặp → chạy `NguonCResolver.resolveSourceAndEmit()` (1 source chạy thẳng, nhiều source chạy `amap` + `Semaphore(4)`) → `NguonCResolver.resolveStreamCEmbed()` → `LocalHlsProxy.registerPlaylist()` → emit `SubtitleFile` & `ExtractorLink` (`M3U8` trỏ về `http://127.0.0.1:<port>/pl.m3u8?id=...`).
6. **Luồng Phát HLS (`LocalHlsProxy /pl.m3u8` & `/seg/...`):**
   ExoPlayer đọc `/pl.m3u8?id=...` → lấy từng `/seg/{id}/{idx}.ts` (hỗ trợ `HEAD`, `Range`/`206`) → proxy stream trực tiếp từ CDN với `Content-Type: video/mp2t` và `Accept-Encoding: identity`. Nếu ExoPlayer tua và đóng socket, proxy hủy `Call.cancel()` ngay lập tức.

---

## 6. Kiến trúc Source Code & Vai trò Từng File

Package gốc: `com.nguonc` (tại `NguonCProvider/src/main/kotlin/com/nguonc/`).

| File | Vai trò chính | Quan hệ |
|---|---|---|
| `NguonCPlugin.kt` | Entry point `@CloudstreamPlugin`. Khởi tạo/dọn dẹp `LocalHlsProxy`, `NguonCApi`, `NguonCResolver` và đăng ký `StreamCExtractor`, `NguonCProvider`. | Điều phối vòng đời toàn bộ extension. |
| `NguonCProvider.kt` | Triển khai `MainAPI`: định nghĩa `mainPage`, `getMainPage`, `quickSearch`, `search`, `load`, `loadLinks`. | Nhận `NguonCApi` và `NguonCResolver`, gọi `NguonCParser`. |
| `NguonCApi.kt` | HTTP client cho 8 endpoint Nguồn C + TMDB + Cinemeta. Quản lý LRU+TTL cache, in-flight deduplication, retry 1 lần. | Dùng `app.get` (hoặc `httpFetcher` khi test) và `NguonCParser`. |
| `NguonCModels.kt` | Chứa toàn bộ Jackson DTO cho Nguồn C, payload nội bộ (`NguonCLinkPayload`), StreamC, TMDB, Cinemeta. | Được `NguonCApi`, `NguonCParser`, `NguonCResolver` sử dụng. |
| `NguonCParser.kt` | Bộ parser/mapper phi trạng thái: chuẩn hóa URL, năm, thời lượng, độ tuổi, tên server, số tập, phân loại `TvType`, gom/sắp xếp tập, tạo `SearchResponse` & `LoadResponse`. | Gọi `LocalHlsProxy.buildPosterUrl()` khi tạo `SearchResponse`. |
| `NguonCResolver.kt` | Chứa `StreamCExtractor` và `NguonCResolver`. Giải mã StreamC (`bootstrap`, `aesgcm-v1`, `data-obf`, `#ENC-AESGCM`, packed JS) và fallback `loadExtractor()`. | Gọi `LocalHlsProxy.registerPlaylist()` để bọc HLS playlist. |
| `LocalHlsProxy.kt` | HTTP server loopback `127.0.0.1` đa nhiệm: rewrite HLS `.png` → `.ts`, stream `Range/206`, và render badge lên poster `/poster`. | Được bind `NguonCApi` từ `NguonCProvider.init`. |
| `NguonCProviderTest.kt` | Bộ JUnit test (trong `src/test/kotlin/com/nguonc/`) kiểm thử live API qua OkHttp HTTP/2 và unit test parser/crypto/proxy. | Sử dụng `httpFetcher` và `HttpTransport` injection. |

---

## 7. API, Dependency và Helper đang sử dụng

- **Cloudstream3 SDK (`com.lagradost:cloudstream3:pre-release`):**
  - `MainAPI`, `Plugin`, `CloudstreamPlugin`, `ExtractorApi`, `mainPageOf`, `newHomePageResponse`, `newSearchResponseList`, `newMovieSearchResponse`, `newAnimeSearchResponse`, `newMovieLoadResponse`, `newTvSeriesLoadResponse`, `newEpisode`, `newSubtitleFile`, `newExtractorLink`.
  - `app` (`NiceHttp` wrapper với `app.baseClient`), `amap`, `fixUrlNull`, `httpsify`, `loadExtractor`, `getPacked`, `getAndUnpack`, `base64DecodeArray`, `getQualityFromName`, `logError`, `cloudstreamMapper`, `AppUtils.toJson`.
- **Thư viện bên thứ 3 (`build.gradle.kts`):**
  - `kotlinx-coroutines-core:1.8.0` (`CoroutineScope`, `SupervisorJob`, `Deferred`, `Semaphore`, `withTimeoutOrNull`).
  - `com.github.Blatzar:NiceHttp:0.4.11` & `OkHttp3` (từ Cloudstream classpath).
  - `org.jsoup:jsoup:1.18.3` (làm sạch HTML trong `description`).
  - `com.fasterxml.jackson.module:jackson-module-kotlin:2.13.1` (khóa phiên bản ≤ 2.13.1 để tương thích Android runtime của Cloudstream).
- **Android / Java SDK:** `android.graphics.*` (`Bitmap`, `Canvas`, `Paint`), `java.net.ServerSocket`, `javax.crypto.*` (`AES/GCM/NoPadding`, `HmacSHA256`), `java.security.MessageDigest` (`SHA-256`).

---

## 8. Quy tắc Mapping Dữ liệu và UI

### 8.1. Quy tắc Sửa dị biệt Schema gốc Nguồn C
1. **Đảo chiều ảnh:** Trên `phim.nguonc.com`, `thumb_url` là ảnh dọc 2:3 (`336×504`) → map vào `posterUrl`; `poster_url` là ảnh ngang 16:9 (`1280×720`) → map vào `backgroundPosterUrl`.
2. **Trường `year: Any?`:** Có thể là `String` (`"2026"`) ở danh sách hoặc `Int` (`2011`) ở chi tiết/tìm kiếm → dùng `parseYear()` (lọc trong `1900..2100`).
3. **Trường `category: JsonNode?`:** Backend PHP có thể trả Object `{"1": {...}}` hoặc Array rỗng `[]` → parse bằng `extractCategories()` duyệt cả `isObject` và `isArray`.
4. **Quality badge:** `parseSearchQuality()` **chỉ** trả về `SearchQuality.Cam`, `SearchQuality.HdCam`, `SearchQuality.CamRip`. Mọi chất lượng chuẩn (`HD`, `FHD`, `4K`, `WebDL`, `SD`) trả `null` để không làm rối poster.

### 8.2. Quy tắc Phân loại `TvType`
- **Search (`isSeriesFromListItem`):** Kiểm tra `catalogPath` (`phim-le` vs `phim-bo`/`tv-shows`), `total_episodes > 1`, `current_episode` (chứa `Tập`, `Hoàn tất`, `(x/y)`), và fallback `tmdb.type`. Trả `newAnimeSearchResponse(..., TvType.TvSeries)` nếu là series, ngược lại `newMovieSearchResponse(..., TvType.Movie)`.
- **Detail (`toLoadResponse`):**
  - `isAnime`: `genres` chứa `"hoạt hình"` / `"anime"` hoặc `formats` chứa `"hoạt hình"`.
  - `isAsianDrama`: không phải anime và `countries` thuộc `Hàn Quốc`, `Trung Quốc`, `Nhật Bản`, `Thái Lan`, `Đài Loan`, `Hồng Kông`.
  - `isSeries`: tính qua `isSeriesFromCounts()` (ưu tiên số tập không phải trailer `> 1`, format, `total_episodes > 1`, `current_episode`, `tmdb.type`).
  - Kết hợp: Phim lẻ → `AnimeMovie` hoặc `Movie`; Phim bộ → `Anime`, `AsianDrama`, hoặc `TvSeries`.

### 8.3. Quy tắc Chuẩn hóa Metadata
- **Thời lượng (`parseDurationMinutes` & `resolveNormalizedDurationMinutes`):** Hỗ trợ phút thuần (`1..600`), `HH:MM:SS`, `1h30p`, `1.5 giờ`, khoảng `45 - 50 phút`, giây `5400s`. Nếu phim bộ có thời lượng > 180 phút (bị ghi nhầm tổng cả mùa) và TMDB có thời lượng tập `5..150`, tự động thay bằng giá trị TMDB.
- **Nhãn độ tuổi (`normalizeAgeRatingLabel`):** Quy đổi chứng nhận quốc tế (ưu tiên quốc gia: `VN`, `US`, `KR`, `JP`, ...) về 5 mức chuẩn Việt Nam: `P`, `K`, `T13`, `T16`, `T18`.

---

## 9. Logic Lấy Link Phát & Extractor (`NguonCResolver` & `LocalHlsProxy`)

1. **Ưu tiên 1 — Direct Stream (`source.m3u8` hoặc `source.embed` trỏ thẳng `.m3u8`/`.mp4`/`.mkv`):** Emit thẳng `ExtractorLink` với `Origin` và `User-Agent`.
2. **Ưu tiên 2 — StreamC (`*.streamc.xyz` hoặc `/embed.php?hash=...`):**
   - Gửi `POST` JSON `{"action":"bootstrap", "referrer":..., "frame_origins":[siteUrl], "request_grant":true, "pretty_url":true, "path_chunks":true}` (không gửi `playlist_format: "aesgcm-v2"` để nhận HLS chuẩn).
   - Nếu response bọc `format == "aesgcm-v1"`, giải mã bằng `AES/GCM/NoPadding` với key `SHA-256("stream-bootstrap-v1\n" + apiUrl)` và AAD là chính chuỗi đó.
   - Nếu `POST` đầu thất bại (do redirect 301/302), `GET` HTML để lấy `finalUrl` hoặc `<script id="stream-bootstrap">` rồi thử `POST` lại.
   - Fallback HTML: giải mã `data-obf` Base64 (`sUb`, `hD`), giải nén JS (`getAndUnpack`), hoặc regex tìm `.m3u8`.
   - Kiểm tra playlist trả về: nếu chứa `#ENC-AESGCM`, giải mã bằng `HMAC-SHA256("stream-derive-v1", videoHash)` + `AES/GCM/NoPadding`.
   - Đăng ký playlist `#EXTM3U` vào `LocalHlsProxy.registerPlaylist()` để chuyển các URL segment `.png` thành `/seg/{id}/{idx}.ts` (`video/mp2t`), trả link `127.0.0.1` cho ExoPlayer.
3. **Ưu tiên 3 — Host bên thứ 3:** Gọi `loadExtractor(embedUrl, "$siteUrl/", subtitleCallback, callback)`. Nếu trả `false`, thử fallback qua `resolveStreamCEmbed()`.
4. **Bảo mật & Tuân thủ:** Tuyệt đối không trả URL HTML `embed.php` làm `ExtractorLink`, không cache URL stream có hạn (3600s) sang phiên khác, và không bypass Cloudflare Turnstile nếu `preissued.playlist` vắng mặt.

---

## 10. Error Handling, Fallback & Trường hợp Đặc biệt

- **Lỗi HTTP & Retry (`NguonCApi.fetchWithSingleRetry`):**
  - Timeout: `15s` cho Nguồn C API, `6s` cho TMDB/Cinemeta, `15s` cho `NguonCResolver`.
  - Mã `400, 401, 403, 404, 422, 429`: dừng ngay, không retry.
  - Mã `500, 502, 503, 504` hoặc lỗi mạng: retry tối đa **1 lần** sau `450ms`.
- **An toàn Coroutine & Thread:**
  - Mọi `catch (Exception)` đều kiểm tra `catch (ce: CancellationException) { throw ce }` trước để không nuốt hủy coroutine.
  - `LocalHlsProxy` gắn `silentUncaughtHandler` trên mọi thread để lỗi đóng socket (`Broken pipe` / `Connection reset`) khi tua phim không kích hoạt Safe Mode của Cloudstream.
- **Cô lập lỗi đa server (`loadLinks`):** Nếu 1 server lỗi (VD HTTP 404), các server còn lại trong `amap` vẫn emit link bình thường.
- **Fallback dữ liệu thiếu:**
  - TMDB/Cinemeta lỗi → vẫn hiển thị đầy đủ dữ liệu từ Nguồn C, fallback diễn viên từ chuỗi `detail.casts`.
  - `/poster` không gọi API chi tiết; tính badge trực tiếp từ `language` và `current_episode` của list item (nếu `current_episode` rỗng, là trailer/sắp chiếu/tập `0`, hoặc không có dấu hiệu phát được khi thiếu `language` → hiển thị `"Trailer"`).
  - Phim chưa có tập → đặt `comingSoon = true`.
  - Phát hiện Arc liên tục trên TMDB (`detectContinuousSeasonArcStartEpisode` & `resolveTargetTmdbSeason`): tự động khớp đúng season/offset tập khi Nguồn C đánh số tập khác TMDB.

---

## 11. Phân tách: Phần Dùng Chung vs Phần Phụ Thuộc Nguồn

| Lớp thành phần | Phụ thuộc Nguồn C (Cần thay khi đổi nguồn) | Dùng chung / Tái sử dụng được (Giữ nguyên) |
|---|---|---|
| **Network & API Client** | `NguonCApi` (8 endpoint, headers, siteUrl/apiBaseUrl) | Cơ chế LRU+TTL cache, in-flight dedup (`inFlightRequests`), `fetchWithSingleRetry`, `fetchExternalMeta` (TMDB + Cinemeta) |
| **DTO & Models** | `NguonCListResponse`, `NguonCFilmItem`, `NguonCMovieDetail`, `NguonCEpisodeServer`, `StreamC*` | `NguonCLinkPayload`, `NguonCServerSource`, `Tmdb*`, `Cinemeta*`, `PosterBadge`, `EpisodeMeta`, `ExternalMeta`, `ServerSeasonSection` |
| **Parser & UI Mapping** | `extractSlug`, `extractCategories`, `resolveVerticalPoster`/`Backdrop` (quy tắc đảo trường của Nguồn C) | `parseYear`, `parseDurationMinutes`, `normalizeAgeRatingLabel`, `normalizeEpisodeSpec`, `normalizeServerDisplayName`, `classifyServerKind`, `computePosterBadgesFromListItem`, `toSearchResponse`, `toLoadResponse`, `hasNextPage` |
| **Playback & Proxy** | `NguonCResolver` (logic StreamC bootstrap & `aesgcm-v1` / `#ENC-AESGCM`) | `NguonCProvider.loadLinks` (orchestration ưu tiên server + `amap` + dedup), `LocalHlsProxy` (HLS `.ts` rewrite, `Range/206`, `/poster` badge renderer) |

---

## 12. Yêu cầu Bắt buộc Khi Tích hợp Nguồn Mới

1. **Không sửa đổi UI & hành vi:** Giữ nguyên cấu trúc `mainPage` (hoặc ánh xạ tương đương theo cấu hình nguồn mới), card dọc, cơ chế vẽ poster badge qua `LocalHlsProxy /poster`, thứ tự ưu tiên server (`Lồng tiếng` → `Thuyết minh` → `Phụ đề`), và cách tách `MovieLoadResponse` / `TvSeriesLoadResponse`.
2. **Tuân thủ `Shared Models`:** Mọi nguồn mới phải map dữ liệu về cấu trúc tương đương `NguonCFilmItem` / `NguonCMovieDetail` (hoặc Shared Model chuẩn hóa) trước khi đưa vào `NguonCParser` / UI Mapper.
3. **Không bypass anti-bot/CAPTCHA:** Nếu nguồn mới trả Turnstile/CAPTCHA, dừng và trả rỗng/false đúng chuẩn.
4. **Không cache URL stream có thời hạn:** Token phát video chỉ được giữ trong bộ nhớ `LocalHlsProxy` (TTL 6h trượt) cho phiên phát hiện tại, không cache ở tầng API metadata.
5. **Tương thích Android API 21:** Không dùng API Java 8+ chỉ có từ API 24/26 (ví dụ `java.util.Base64`, `Collection.removeIf`).

---

## 13. Checklist Kiểm tra Tính Tương đồng Sau Tích hợp

- [ ] Trang chủ hiển thị đủ danh mục, ảnh poster dọc không bị méo/cắt, badge tên máy chủ (`Lồng tiếng`, `Thuyết minh`, `Phụ đề`, `Trailer`) hiển thị đúng góc trên-phải (không kèm số tập, không gọi API chi tiết).
- [ ] Chỉ phim CAM/HDCAM/CamRip mới có `SearchQuality` góc trên-trái; phim HD/FHD không có.
- [ ] Cuộn trang chủ và tìm kiếm phân trang (`hasNext`) hoạt động mượt, không lặp item giữa các trang.
- [ ] Tìm kiếm hiển thị `"Tên Việt (Tên Gốc)"` khi có tên gốc khác biệt.
- [ ] Trang chi tiết hiển thị đúng `MovieLoadResponse` (phim lẻ 1 server) và `TvSeriesLoadResponse` (phim lẻ đa server / phim bộ).
- [ ] Tab server tách riêng theo `SeasonData`, sắp xếp `Lồng Tiếng` → `Thuyết Minh` → `Phụ Đề`.
- [ ] Tập phim sắp xếp tự nhiên (`1, 2, ..., 10, OVA`), không bị trùng `"1. Tập 1"`.
- [ ] TMDB/Cinemeta enrichment hoạt động (avatar diễn viên xếp trước, điểm số, nhãn `P/K/T13/T16/T18`, tên tập).
- [ ] `loadLinks()` phát được video thực tế, tua/seek không văng Safe Mode.

---

## 14. Các Vấn đề Chưa Xác minh Được

1. **Hiển thị UI thực tế trên thiết bị Android / Android TV vật lý:** Toàn bộ kiểm thử tự động trong `NguonCProviderTest.kt` chạy trên JVM với `OkHttpClient` và kiểm tra cấu trúc `.cs3` (`classes.dex`, `manifest.json`), chưa chạy tương tác trực tiếp trên màn hình ứng dụng Cloudstream Android/TV.
2. **Ràng buộc HTTP/2 ALPN & Turnstile của `streamc.xyz`:** Máy chủ `*.streamc.xyz` từ chối HTTP/1.1 thuần (HTTP 403) và có thể bật `turnstileEnabled: true` không kèm `preissued.playlist` nếu IP bị đánh dấu bất thường.
3. **Phụ đề rời (`.vtt` / `.srt`) trên dữ liệu live:** Nguồn C chủ yếu dùng hardsub hoặc thuyết minh/lồng tiếng; logic `extractSubtitles` mới được xác minh bằng unit test giả lập, chưa có mẫu phim live trả track rời.
4. **Thành phần legacy còn giữ trong source:** `LocalHlsProxy` vẫn giữ route `/seg.ts` (legacy query-based) và `NguonCParser` vẫn giữ hàm `groupAndSortEpisodes()` dù luồng `toLoadResponse()` hiện tại dùng `buildServerSeasons()` và `/seg/{id}/{idx}.ts`.
