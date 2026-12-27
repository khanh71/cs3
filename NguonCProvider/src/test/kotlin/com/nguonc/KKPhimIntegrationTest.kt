package com.nguonc

import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.MovieLoadResponse
import com.lagradost.cloudstream3.SearchQuality
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvSeriesLoadResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.nguonc.hls.HlsAdFilter
import com.nguonc.sources.kkphim.KKPhimAdapter
import com.nguonc.sources.kkphim.KKPhimProvider
import com.nguonc.sources.kkphim.KKPhimStreamResolver
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI
import java.net.URLDecoder
import java.util.Collections
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class KKPhimIntegrationTest {

    init {
        System.setProperty("java.net.preferIPv4Stack", "true")
    }

    private val okHttpClient: OkHttpClient = OkHttpClient.Builder()
        .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    private fun createLiveEnrichmentApi(): NguonCApi = NguonCApi(
        httpFetcher = { url, headers, _ ->
            val reqBuilder = Request.Builder().url(url).get()
            headers.forEach { (k, v) -> reqBuilder.header(k, v) }
            okHttpClient.newCall(reqBuilder.build()).execute().use { resp ->
                NguonCApi.HttpResult(resp.code, resp.body.string())
            }
        }
    )

    private fun createLiveKKPhimProvider(sharedEnrichmentApi: NguonCApi = createLiveEnrichmentApi()): KKPhimProvider {
        val adapter = KKPhimAdapter(
            httpFetcher = { url, headers, _ ->
                val reqBuilder = Request.Builder().url(url).get()
                headers.forEach { (k, v) -> reqBuilder.header(k, v) }
                okHttpClient.newCall(reqBuilder.build()).execute().use { resp ->
                    NguonCApi.HttpResult(resp.code, resp.body.string())
                }
            }
        )
        val resolver = KKPhimStreamResolver(
            siteUrl = adapter.siteUrl,
            customHttpTransport = object : KKPhimStreamResolver.HttpTransport {
                override suspend fun get(
                    url: String,
                    headers: Map<String, String>,
                    timeoutSec: Long,
                ): KKPhimStreamResolver.TransportResponse {
                    val reqBuilder = Request.Builder().url(url).get()
                    headers.forEach { (k, v) -> reqBuilder.header(k, v) }
                    return okHttpClient.newCall(reqBuilder.build()).execute().use { resp ->
                        KKPhimStreamResolver.TransportResponse(
                            code = resp.code,
                            body = resp.body.string(),
                            finalUrl = resp.request.url.toString(),
                        )
                    }
                }
            }
        )
        return KKPhimProvider(
            kkPhimAdapter = adapter,
            kkPhimResolver = resolver,
            enrichmentApi = sharedEnrichmentApi,
        )
    }

    @Test
    fun `test live KKPhim homepage 8 catalogs pagination and filter endpoints`() = runBlocking {
        val provider = createLiveKKPhimProvider()

        val expectedCatalogs = listOf(
            "v1/api/danh-sach/phim-le" to "Phim lẻ",
            "v1/api/danh-sach/phim-bo" to "Phim bộ",
            "v1/api/danh-sach/tv-shows" to "TV Shows",
            "v1/api/danh-sach/hoat-hinh" to "Hoạt hình",
            "v1/api/quoc-gia/viet-nam" to "Phim Việt Nam",
            "v1/api/quoc-gia/trung-quoc" to "Phim Trung Quốc",
            "v1/api/quoc-gia/han-quoc" to "Phim Hàn Quốc",
            "v1/api/quoc-gia/au-my" to "Phim Âu Mỹ",
        )
        assertEquals(
            "KKPhim homepage must expose exact 8 UI catalogs in order",
            expectedCatalogs,
            provider.mainPage.map { it.data to it.name },
        )

        val phimLeReq = MainPageRequest("Phim lẻ", "v1/api/danh-sach/phim-le", false)
        val page1 = provider.getMainPage(1, phimLeReq)
        val page2 = provider.getMainPage(2, phimLeReq)

        assertTrue("KKPhim Phim lẻ page 1 must return items", page1.items.first().list.isNotEmpty())
        assertTrue("KKPhim Phim lẻ page 1 must indicate hasNext", page1.hasNext)
        assertTrue("KKPhim Phim lẻ page 2 must return items", page2.items.first().list.isNotEmpty())
        assertFalse(
            "Page 1 and Page 2 must return distinct films",
            page1.items.first().list.first().url == page2.items.first().list.first().url,
        )

        page1.items.first().list.forEach { item ->
            assertNotNull("Poster must be present for ${item.name}", item.posterUrl)
            assertTrue(
                "KKPhim poster URL must route through LocalHlsProxy /poster with src=kkphim",
                item.posterUrl!!.startsWith("http://127.0.0.1:") &&
                    item.posterUrl!!.contains("/poster?") &&
                    item.posterUrl!!.contains("src=kkphim"),
            )
            if (item.quality != null) {
                assertTrue(
                    "Non-CAM quality must never appear on poster (got ${item.quality})",
                    item.quality in setOf(SearchQuality.Cam, SearchQuality.HdCam, SearchQuality.CamRip),
                )
            }
        }

        for ((path, title) in expectedCatalogs) {
            val resp = provider.getMainPage(1, MainPageRequest(title, path, false))
            assertTrue("KKPhim category '$title' ($path) must not be empty", resp.items.first().list.isNotEmpty())
        }

        // Verify extended filter endpoints documented on https://kkphim1.com/api-document
        val genres = provider.kkPhimAdapter.getGenres()
        val countries = provider.kkPhimAdapter.getCountries()
        assertTrue("Genres endpoint (/the-loai) must return genres", genres.isNotEmpty())
        assertTrue("Countries endpoint (/quoc-gia) must include au-my", countries.any { it.slug == "au-my" })

        val filteredGenre = provider.kkPhimAdapter.getFilmsByGenre(
            genreSlug = "hanh-dong",
            page = 1,
            filters = KKPhimAdapter.FilterOptions(country = "han-quoc", sortField = "modified.time", sortType = "desc"),
        )
        assertNotNull(filteredGenre)
        assertTrue("Filtered genre+country query must return films", filteredGenre!!.items.orEmpty().isNotEmpty())

        val byYear = provider.kkPhimAdapter.getFilmsByYear(2025, page = 1)
        assertNotNull(byYear)
        assertTrue("Year filter (/v1/api/nam/2025) must return films", byYear!!.items.orEmpty().isNotEmpty())

        val latestV3 = provider.kkPhimAdapter.getLatestFilms(page = 1)
        assertNotNull(latestV3)
        assertTrue("Latest films (/danh-sach/phim-moi-cap-nhat-v3) must return films", latestV3!!.items.orEmpty().isNotEmpty())
    }

    @Test
    fun `test live KKPhim search pagination original title display and multi-source poster proxy coexistence`() = runBlocking {
        val sharedApi = createLiveEnrichmentApi()
        val kkProvider = createLiveKKPhimProvider(sharedApi)
        val nguonCProvider = NguonCProvider(api = sharedApi)

        val s1 = kkProvider.search("conan", 1)
        assertTrue("KKPhim search 'conan' page 1 must have results", s1.items.isNotEmpty())
        assertTrue("KKPhim search 'conan' page 1 must indicate hasNext", s1.hasNext == true)

        val s2 = kkProvider.search("conan", 2)
        assertTrue("KKPhim search 'conan' page 2 must have results", s2.items.isNotEmpty())
        assertFalse(
            "Search page 1 and page 2 must not repeat the same leading item",
            s1.items.first().url == s2.items.first().url,
        )

        val lightyearHits = kkProvider.search("Lightyear")
        assertTrue("Search 'Lightyear' must return results", lightyearHits.isNotEmpty())
        assertTrue(
            "Search display name must expose original title when distinct from Vietnamese title",
            lightyearHits.any { it.name.contains("Lightyear", ignoreCase = true) },
        )

        // Verify simultaneous /poster rendering for BOTH KKPhim AND Nguồn C without cache/adapter collision
        val kkPosterUrl = s1.items.first().posterUrl!!
        val ncHome = nguonCProvider.getMainPage(1, MainPageRequest("Phim bộ", "films/danh-sach/phim-bo", false))
        val ncPosterUrl = ncHome.items.first().list.first().posterUrl!!

        assertFalse("NguonC poster URL must keep legacy no-src format", ncPosterUrl.contains("src="))
        assertTrue("KKPhim poster URL must tag src=kkphim", kkPosterUrl.contains("src=kkphim"))

        val (kkBytes, ncBytes) = listOf(kkPosterUrl, ncPosterUrl).map { pUrl ->
            async(kotlinx.coroutines.Dispatchers.IO) {
                okHttpClient.newCall(Request.Builder().url(pUrl).get().build()).execute().use { resp ->
                    assertEquals("Poster proxy HTTP 200 for $pUrl", 200, resp.code)
                    val badges = resp.header("X-NguonC-Badges").orEmpty()
                        .split('|')
                        .filter { it.isNotBlank() }
                        .map { URLDecoder.decode(it, "UTF-8") }
                    assertTrue("Rendered poster must carry valid audio/episode badges ($pUrl -> $badges)", badges.isNotEmpty())
                    resp.body.bytes()
                }
            }
        }.awaitAll()

        assertTrue("KKPhim badged poster PNG must be > 1KB", kkBytes.size > 1024)
        assertTrue("NguonC badged poster PNG must be > 1KB", ncBytes.size > 1024)
    }

    @Test
    fun `test live KKPhim Movie Series multi-server tabs direct M3U8 ad filtering and MPEG-TS sync playback`() = runBlocking {
        val provider = createLiveKKPhimProvider()

        // 1. Live single-server Movie (Phim lẻ) -> MovieLoadResponse + direct M3U8 ad removal + MPEG-TS sync check
        val moviePage = provider.getMainPage(1, MainPageRequest("Phim lẻ", "v1/api/danh-sach/phim-le", false))
        val sampleMovieCard = moviePage.items.first().list.first()
        val movieLoad = provider.load(sampleMovieCard.url)
        assertNotNull("Live KKPhim movie detail must load for ${sampleMovieCard.url}", movieLoad)
        assertTrue(
            "Phim lẻ must use TvType.Movie or TvType.AnimeMovie (got ${movieLoad!!.type})",
            movieLoad.type == TvType.Movie || movieLoad.type == TvType.AnimeMovie,
        )
        assertNotNull("Vertical poster must be populated", movieLoad.posterUrl)
        assertNotNull("Horizontal backdrop must be populated", movieLoad.backgroundPosterUrl)

        val movieDataPayload = when (movieLoad) {
            is MovieLoadResponse -> movieLoad.dataUrl
            is TvSeriesLoadResponse -> movieLoad.episodes.first().data
            else -> error("Unexpected LoadResponse ${movieLoad::class.simpleName}")
        }

        val movieLinks = Collections.synchronizedList(mutableListOf<ExtractorLink>())
        val movieSubs = Collections.synchronizedList(mutableListOf<SubtitleFile>())
        val movieOk = provider.loadLinks(movieDataPayload, false, { movieSubs.add(it) }, { movieLinks.add(it) })
        assertTrue("KKPhim movie loadLinks() must succeed", movieOk)
        assertTrue("KKPhim movie must emit playable M3U8 link", movieLinks.isNotEmpty())
        val firstMovieLink = movieLinks.first()
        assertFalse("Must NEVER emit player.phimapi.com HTML wrapper", firstMovieLink.url.contains("player.phimapi.com"))
        assertEquals(ExtractorLinkType.M3U8, firstMovieLink.type)
        verifyAdFreeHlsPlaybackAndMpegTsSync(firstMovieLink)

        // 2. Live multi-server Series (Thuyết Minh / Lồng Tiếng + Phụ Đề) -> TvSeriesLoadResponse with separated SeasonData tabs
        val thuyetMinhList = provider.kkPhimAdapter.getCatalogByType("phim-thuyet-minh", page = 1)
        assertNotNull(thuyetMinhList)
        val multiServerCandidate = thuyetMinhList!!.items.orEmpty().firstOrNull { item ->
            val det = provider.kkPhimAdapter.getFilmDetail(item.slug.orEmpty())?.movie
            (det?.episodes?.size ?: 0) >= 2
        }
        assertNotNull("Should find a live multi-server film on KKPhim", multiServerCandidate)

        val multiLoad = provider.load("https://kkphim1.com/phim/${multiServerCandidate!!.slug}")
        assertNotNull(multiLoad)
        assertTrue("Multi-server title must render TvSeriesLoadResponse with server tabs", multiLoad is TvSeriesLoadResponse)
        val multiSeries = multiLoad as TvSeriesLoadResponse
        val seasonNames = multiSeries.seasonNames.orEmpty()
        assertTrue("Expected >= 2 selectable server tabs, got $seasonNames", seasonNames.size >= 2)
        assertFalse(
            "Server tabs must normalize 'Vietsub' -> 'Phụ Đề' (got $seasonNames)",
            seasonNames.any { it.name?.contains("Vietsub", ignoreCase = true) == true },
        )

        // Verify priority ordering: Lồng Tiếng (0) -> Thuyết Minh (1) -> Phụ Đề (2)
        val priorities = seasonNames.map { NguonCParser.classifyServerKind(it.name).priority }
        assertEquals("Server tabs must be sorted by audio priority", priorities.sorted(), priorities)

        // Verify playback on the first episode of the highest-priority server tab
        val topServerEp = multiSeries.episodes.first { it.season == seasonNames.first().season }
        val seriesLinks = Collections.synchronizedList(mutableListOf<ExtractorLink>())
        assertTrue(provider.loadLinks(topServerEp.data, false, {}, { seriesLinks.add(it) }))
        assertEquals(1, seriesLinks.size)
        verifyAdFreeHlsPlaybackAndMpegTsSync(seriesLinks.first())

        // 3. Historical `/adjump/` host verification (`ke-xam-nhap` on `s1.phim1280.tv`)
        val keXamNhap = provider.load("https://kkphim1.com/phim/ke-xam-nhap")
        if (keXamNhap != null) {
            val kxnData = when (keXamNhap) {
                is MovieLoadResponse -> keXamNhap.dataUrl
                is TvSeriesLoadResponse -> keXamNhap.episodes.first().data
                else -> ""
            }
            if (kxnData.isNotBlank()) {
                val kxnLinks = Collections.synchronizedList(mutableListOf<ExtractorLink>())
                if (provider.loadLinks(kxnData, false, {}, { kxnLinks.add(it) })) {
                    verifyAdFreeHlsPlaybackAndMpegTsSync(kxnLinks.first())
                }
            }
        }
    }

    private fun verifyAdFreeHlsPlaybackAndMpegTsSync(link: ExtractorLink) {
        val masterOrMedia = fetchText(link.url, link.referer, link.headers)
        assertTrue("Playlist must start with #EXTM3U", masterOrMedia.trimStart().startsWith("#EXTM3U"))

        val mediaPlaylistUrl: String
        val mediaPlaylistText: String
        if (masterOrMedia.contains("#EXT-X-STREAM-INF", ignoreCase = true)) {
            val variantLine = masterOrMedia.lineSequence()
                .map { it.trim() }
                .firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
            assertNotNull("Master playlist must expose variant stream URL", variantLine)
            assertTrue(
                "Variant stream must route through LocalHlsProxy /sub.m3u8 for on-the-fly ad filtering",
                variantLine!!.contains("127.0.0.1:") && variantLine.contains("/sub.m3u8?"),
            )
            mediaPlaylistUrl = variantLine
            mediaPlaylistText = fetchText(mediaPlaylistUrl, link.referer, link.headers)
        } else {
            mediaPlaylistUrl = link.url
            mediaPlaylistText = masterOrMedia
        }

        assertTrue("Media playlist must start with #EXTM3U", mediaPlaylistText.trimStart().startsWith("#EXTM3U"))
        assertTrue("Media playlist must preserve #EXT-X-TARGETDURATION", mediaPlaylistText.contains("#EXT-X-TARGETDURATION:"))
        assertFalse(
            "Filtered media playlist must NOT contain KKPhim /v9/ or /v10/ shared ad pool segments",
            Regex("""/v\d+/[0-9a-fA-F]{16,64}/segment_\d+\.ts""").containsMatchIn(mediaPlaylistText),
        )
        assertFalse(
            "Filtered media playlist must NOT contain /adjump/ ad segments",
            mediaPlaylistText.contains("/adjump/", ignoreCase = true),
        )

        val segmentLines = mediaPlaylistText.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .toList()
        assertTrue("Filtered media playlist must retain valid movie segments", segmentLines.isNotEmpty())

        val firstSegUrl = if (segmentLines.first().startsWith("http")) {
            segmentLines.first()
        } else {
            URI.create(mediaPlaylistUrl).resolve(segmentLines.first()).toString()
        }

        val segReqBuilder = Request.Builder()
            .url(firstSegUrl)
            .header("Referer", link.referer)
            .get()
        link.headers.forEach { (k, v) -> segReqBuilder.header(k, v) }

        okHttpClient.newCall(segReqBuilder.build()).execute().use { segResp ->
            assertEquals("Media segment HTTP status must be 200", 200, segResp.code)
            val bytes = segResp.body.bytes()
            assertTrue("Segment must contain valid video payload (> 1KB)", bytes.size > 1024)
            assertEquals("Segment byte 0 must be MPEG-TS sync byte 0x47", 0x47.toByte(), bytes[0])
            assertEquals("Segment byte 188 must be MPEG-TS sync byte 0x47", 0x47.toByte(), bytes[188])
        }
    }

    private fun fetchText(url: String, referer: String, headers: Map<String, String>): String {
        val reqBuilder = Request.Builder().url(url).get()
        if (referer.isNotBlank()) reqBuilder.header("Referer", referer)
        headers.forEach { (k, v) -> reqBuilder.header(k, v) }
        return okHttpClient.newCall(reqBuilder.build()).execute().use { resp ->
            assertEquals("Expected HTTP 200 for $url", 200, resp.code)
            resp.body.string()
        }
    }

    @Test
    fun `test HlsAdFilter preserves convertv9 movie chunks while excising v9 v10 and adjump ads`() {
        val basePlaylistUrl = "https://a.kvp1226.com/20261226/SopWXsw0/6000kb/hls/index.m3u8"
        val kkphimRealWorldPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-PLAYLIST-TYPE:vod
            #EXT-X-TARGETDURATION:7
            #EXT-X-MEDIA-SEQUENCE:0
            #EXTINF:6.6,
            IGM0KNTJ.ts
            #EXTINF:3.76,
            rpe5RkMC.ts
            #EXT-X-DISCONTINUITY
            #EXTINF:4.64,
            convertv9/sHbbWPwh.ts
            #EXT-X-DISCONTINUITY
            #EXT-X-DISCONTINUITY
            #EXTINF:2.6,
            convertv9/F808ZLGX.ts
            #EXT-X-DISCONTINUITY
            #EXTINF:3.08,
            M5PA00h8.ts
            #EXTINF:3.12,
            PS91eOlp.ts
            #EXT-X-DISCONTINUITY
            #EXT-X-KEY:METHOD=NONE
            #EXTINF:5.833,
            /v9/d3b54219ece57fa7c8af6d2076384ce0/segment_0001.ts
            #EXTINF:2.733,
            /v9/d3b54219ece57fa7c8af6d2076384ce0/segment_0002.ts
            #EXTINF:2.0,
            /v9/d3b54219ece57fa7c8af6d2076384ce0/segment_0009.ts
            #EXT-X-DISCONTINUITY
            #EXTINF:6.24,
            s3BiM8zk.ts
            #EXTINF:3.12,
            RbWoGyeY.ts
            #EXT-X-DISCONTINUITY
            #EXTINF:3.6,
            /adjump/20251018/18D007379882EF14B73445B93BF6168D/000000.ts
            #EXTINF:2.56,
            /adjump/20251018/18D007379882EF14B73445B93BF6168D/000001.ts
            #EXT-X-DISCONTINUITY
            #EXTINF:4.0,
            2FhIAyfP.ts
            #EXT-X-ENDLIST
        """.trimIndent()

        val result = HlsAdFilter.analyzeAndFilter(kkphimRealWorldPlaylist, basePlaylistUrl)
        assertTrue(result.modified)
        assertEquals("Must remove exact 2 ad blocks (/v9/ and /adjump/)", 2, result.removedBlockCount)
        assertEquals("Must remove exact 5 ad segments (3 in /v9/ + 2 in /adjump/)", 5, result.removedSegmentCount)
        assertEquals("Must keep all 9 real movie segments (including 2 convertv9/ chunks)", 9, result.keptSegmentCount)

        val cleaned = result.playlist
        assertTrue(cleaned.startsWith("#EXTM3U"))
        assertTrue(cleaned.contains("#EXT-X-TARGETDURATION:7"))
        assertTrue(cleaned.contains("#EXT-X-MEDIA-SEQUENCE:0"))
        assertTrue(cleaned.endsWith("#EXT-X-ENDLIST"))

        // Verify convertv9 movie content AND its required discontinuities are preserved!
        assertTrue("convertv9/sHbbWPwh.ts movie chunk must be preserved", cleaned.contains("convertv9/sHbbWPwh.ts"))
        assertTrue("convertv9/F808ZLGX.ts movie chunk must be preserved", cleaned.contains("convertv9/F808ZLGX.ts"))
        assertEquals(
            "Only the 3 genuine discontinuities around convertv9/ chunks must remain (collapsed from redundant double tags, with ad wrapper discontinuities removed)",
            3,
            cleaned.lineSequence().count { it.trim() == "#EXT-X-DISCONTINUITY" },
        )

        // Verify ad segments & ad-injected #EXT-X-KEY:METHOD=NONE are completely gone
        assertFalse(cleaned.contains("/v9/"))
        assertFalse(cleaned.contains("/adjump/"))
        assertFalse(cleaned.contains("#EXT-X-KEY:METHOD=NONE"))
    }

    @Test
    fun `test HlsAdFilter handles clean playlist legitimate discontinuities pre-roll post-roll and AES-128 keys`() {
        val baseUrl = "https://v7.kkphimplayer261206.com/20260627/Y0FJYPyS/3500kb/hls/index.m3u8"

        // 1. Clean playlist without discontinuities -> untouched fast-path
        val cleanM3u8 = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-TARGETDURATION:6
            #EXTINF:5.0,
            segA1.ts
            #EXTINF:5.0,
            segA2.ts
            #EXT-X-ENDLIST
        """.trimIndent()
        val cleanRes = HlsAdFilter.analyzeAndFilter(cleanM3u8, baseUrl)
        assertFalse(cleanRes.modified)
        assertEquals(cleanM3u8, cleanRes.playlist)

        // 2. Legitimate single #EXT-X-DISCONTINUITY between two equal-length movie parts -> zero segments removed!
        val twoPartMovieM3u8 = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-TARGETDURATION:10
            #EXTINF:10.0,
            part1_a.ts
            #EXTINF:10.0,
            part1_b.ts
            #EXT-X-DISCONTINUITY
            #EXTINF:10.0,
            part2_a.ts
            #EXTINF:10.0,
            part2_b.ts
            #EXT-X-ENDLIST
        """.trimIndent()
        val twoPartRes = HlsAdFilter.analyzeAndFilter(twoPartMovieM3u8, baseUrl)
        assertFalse("Legitimate 2-part discontinuity must NOT be misclassified as ad", twoPartRes.modified)
        assertTrue(twoPartRes.playlist.contains("#EXT-X-DISCONTINUITY"))

        // 3. Pre-roll + Mid-roll + Post-roll ads with explicit-IV AES-128 key & fMP4 #EXT-X-MAP preservation
        val encryptedWithMultipleAds = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:6
            #EXT-X-MEDIA-SEQUENCE:10
            #EXT-X-KEY:METHOD=NONE
            #EXTINF:5.0,
            /v10/a9edc8e133377c11f46fa121fc85d5a6/segment_0001.ts
            #EXT-X-DISCONTINUITY
            #EXT-X-KEY:METHOD=AES-128,URI="movie.key",IV=0x00000000000000000000000000000001
            #EXT-X-MAP:URI="init_main.mp4"
            #EXTINF:6.0,
            AbCdEf01.m4s
            #EXTINF:6.0,
            AbCdEf02.m4s
            #EXT-X-DISCONTINUITY
            #EXT-X-KEY:METHOD=NONE
            #EXT-X-MAP:URI="/ads/init_ad.mp4"
            #EXTINF:4.0,
            /ads/midroll_01.m4s
            #EXT-X-DISCONTINUITY
            #EXT-X-KEY:METHOD=AES-128,URI="movie.key",IV=0x00000000000000000000000000000001
            #EXT-X-MAP:URI="init_main.mp4"
            #EXTINF:6.0,
            AbCdEf03.m4s
            #EXTINF:6.0,
            AbCdEf04.m4s
            #EXT-X-DISCONTINUITY
            #EXT-X-KEY:METHOD=NONE
            #EXTINF:3.0,
            /v9/d3b54219ece57fa7c8af6d2076384ce0/segment_0001.ts
            #EXT-X-ENDLIST
        """.trimIndent()

        val encRes = HlsAdFilter.analyzeAndFilter(encryptedWithMultipleAds, baseUrl)
        assertTrue(encRes.modified)
        assertEquals(3, encRes.removedBlockCount)
        assertEquals(3, encRes.removedSegmentCount)
        assertEquals(4, encRes.keptSegmentCount)
        assertTrue(
            "Removing 1 pre-roll segment must advance #EXT-X-MEDIA-SEQUENCE from 10 to 11",
            encRes.playlist.contains("#EXT-X-MEDIA-SEQUENCE:11"),
        )
        assertTrue(
            "Main movie AES-128 key must remain intact",
            encRes.playlist.contains("""#EXT-X-KEY:METHOD=AES-128,URI="movie.key",IV=0x00000000000000000000000000000001"""),
        )
        assertTrue(
            "Main movie #EXT-X-MAP initialization segment must remain intact",
            encRes.playlist.contains("""#EXT-X-MAP:URI="init_main.mp4""""),
        )
        assertFalse("Ad init map must be removed", encRes.playlist.contains("init_ad.mp4"))
        assertFalse("Ad #EXT-X-KEY:METHOD=NONE must not leak", encRes.playlist.contains("METHOD=NONE"))
        assertFalse("Leading/trailing discontinuities from pre-roll/post-roll must not remain", encRes.playlist.contains("#EXT-X-DISCONTINUITY"))

        // 4. Implicit-IV AES-128 safety: mid-roll removal skipped so CBC sequence IVs never shift
        val implicitIvM3u8 = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-TARGETDURATION:6
            #EXT-X-MEDIA-SEQUENCE:0
            #EXT-X-KEY:METHOD=AES-128,URI="implicit.key"
            #EXTINF:6.0,
            encSeg1.ts
            #EXT-X-DISCONTINUITY
            #EXT-X-KEY:METHOD=NONE
            #EXTINF:3.0,
            /v9/d3b54219ece57fa7c8af6d2076384ce0/segment_0001.ts
            #EXT-X-DISCONTINUITY
            #EXT-X-KEY:METHOD=AES-128,URI="implicit.key"
            #EXTINF:6.0,
            encSeg2.ts
            #EXT-X-ENDLIST
        """.trimIndent()
        val implicitRes = HlsAdFilter.analyzeAndFilter(implicitIvM3u8, baseUrl)
        assertFalse(
            "Implicit-IV AES-128 playlist must prioritize playback decryption stability over mid-roll removal",
            implicitRes.modified,
        )
    }

    @Test
    fun `test KKPhim domain migration direct M3U8 vs player wrapper and zero redundant requests`() = runBlocking {
        // 1. Official KKPhim domain migration rules (06/12/2026 & 26/12/2026)
        assertEquals(
            "https://a.kvp1226.com/20261226/SopWXsw0/index.m3u8?token=abc",
            KKPhimAdapter.normalizePlaybackUrl("https://a.kvp1202.com/20261226/SopWXsw0/index.m3u8?token=abc"),
        )
        assertEquals(
            "https://v7.kkphimplayer261206.com/20260627/Y0FJYPyS/index.m3u8",
            KKPhimAdapter.normalizePlaybackUrl("https://v7.kkphimplayer7.com/20260627/Y0FJYPyS/index.m3u8"),
        )
        assertEquals(
            "https://player.phimapi.com/player/?url=https://a.kvp1226.com/20261226/SopWXsw0/index.m3u8",
            KKPhimAdapter.normalizePlaybackUrl("https://player.phimapi.com/player/?url=https://a.kvp1202.com/20261226/SopWXsw0/index.m3u8"),
        )
        assertEquals(
            "https://a.kvp1226.com/20261226/SopWXsw0/index.m3u8",
            KKPhimStreamResolver.extractDirectUrlFromPhimApiPlayer(
                "https://player.phimapi.com/player/?url=https%3A%2F%2Fa.kvp1202.com%2F20261226%2FSopWXsw0%2Findex.m3u8"
            ),
        )

        // 2. Verify image swap & server name normalization (`#Hà Nội (Vietsub)` -> `Phụ Đề`)
        assertEquals("Vietsub", KKPhimAdapter.normalizeKKPhimServerName("#Hà Nội (Vietsub)", isAi = false))
        assertEquals("Thuyết Minh (AI)", KKPhimAdapter.normalizeKKPhimServerName("VIP (Thuyết Minh)", isAi = true))
        assertEquals("Phụ Đề", NguonCParser.normalizeServerDisplayName(KKPhimAdapter.normalizeKKPhimServerName("#Hà Nội (Vietsub)")))

        // 3. Direct M3U8 resolution fires exactly 1 GET on direct M3U8 and ZERO calls to player.phimapi.com
        val requestedUrls = Collections.synchronizedList(mutableListOf<String>())
        val mockM3u8Url = "https://a.kvp1226.com/20261226/TestHash/index.m3u8?sig=xyz123"
        val mockEmbedWrapper = "https://player.phimapi.com/player/?url=https://a.kvp1226.com/20261226/TestHash/index.m3u8?sig=xyz123"
        val sampleMediaM3u8 = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-TARGETDURATION:6
            #EXTINF:5.0,
            seg1.ts
            #EXT-X-DISCONTINUITY
            #EXT-X-KEY:METHOD=NONE
            #EXTINF:3.0,
            /v9/d3b54219ece57fa7c8af6d2076384ce0/segment_0001.ts
            #EXT-X-DISCONTINUITY
            #EXTINF:5.0,
            seg2.ts
            #EXT-X-ENDLIST
        """.trimIndent()

        val resolver = KKPhimStreamResolver(
            customHttpTransport = object : KKPhimStreamResolver.HttpTransport {
                override suspend fun get(url: String, headers: Map<String, String>, timeoutSec: Long): KKPhimStreamResolver.TransportResponse {
                    requestedUrls.add(url)
                    delay(40)
                    return if (url == mockM3u8Url) {
                        KKPhimStreamResolver.TransportResponse(200, sampleMediaM3u8, mockM3u8Url)
                    } else {
                        KKPhimStreamResolver.TransportResponse(404, "Not found", url)
                    }
                }
            }
        )
        val mockAdapter = KKPhimAdapter(
            httpFetcher = { url, _, _ ->
                when {
                    url.contains("not-found") -> NguonCApi.HttpResult(404, """{"status":false,"msg":"Not found"}""")
                    url.contains("server-err") -> NguonCApi.HttpResult(502, "Bad Gateway")
                    else -> NguonCApi.HttpResult(200, """{"status":true,"data":{"items":[]}}""")
                }
            }
        )
        val provider = KKPhimProvider(kkPhimAdapter = mockAdapter, kkPhimResolver = resolver)
        val payload = NguonCParser.toJson(
            NguonCLinkPayload(
                movieSlug = "test-movie",
                quality = "FHD",
                sources = listOf(
                    NguonCServerSource(
                        serverName = "Vietsub",
                        episodeName = "Full",
                        episodeSlug = "full",
                        embed = mockEmbedWrapper,
                        m3u8 = mockM3u8Url,
                    )
                ),
            )
        )

        // Fire 3 concurrent loadLinks calls -> must coalesce to 1 GET and never hit player.phimapi.com
        val runs = (1..3).map {
            async {
                val emitted = Collections.synchronizedList(mutableListOf<ExtractorLink>())
                val ok = provider.loadLinks(payload, false, {}, { emitted.add(it) })
                ok to emitted.toList()
            }
        }.awaitAll()

        assertTrue(runs.all { it.first && it.second.size == 1 })
        assertEquals("Concurrent loadLinks must coalesce to 1 single playlist GET", listOf(mockM3u8Url), requestedUrls.toList())
        val proxiedLink = runs.first().second.first()
        assertEquals("KKPhim - Phụ Đề", proxiedLink.name)
        assertTrue(proxiedLink.url.startsWith("http://127.0.0.1:"))

        // Verify the proxied playlist stripped the /v9/ ad and resolved relative seg1.ts/seg2.ts to absolute HTTPS CDN URLs
        val rewritten = okHttpClient.newCall(Request.Builder().url(proxiedLink.url).get().build()).execute().use {
            assertEquals(200, it.code)
            it.body.string()
        }
        assertFalse(rewritten.contains("/v9/"))
        assertTrue(rewritten.contains("https://a.kvp1226.com/20261226/TestHash/seg1.ts"))
        assertTrue(rewritten.contains("https://a.kvp1226.com/20261226/TestHash/seg2.ts"))

        // Casting mode (isCasting = true) must emit direct HTTPS URL so Chromecast can reach CDN directly
        val castLinks = Collections.synchronizedList(mutableListOf<ExtractorLink>())
        assertTrue(provider.loadLinks(payload, true, {}, { castLinks.add(it) }))
        assertEquals(mockM3u8Url, castLinks.first().url)

        // Verify adapter bounded retry & 404 fast-fail
        val retryCounter = AtomicInteger(0)
        val retryAdapter = KKPhimAdapter(
            httpFetcher = { url, _, _ ->
                retryCounter.incrementAndGet()
                if (url.contains("404-slug")) {
                    NguonCApi.HttpResult(404, "Not found")
                } else {
                    NguonCApi.HttpResult(503, "Unavailable")
                }
            }
        )
        assertNull(retryAdapter.getFilmDetail("404-slug"))
        // Primary /phim/404-slug (1 call, no retry) + fallback /v1/api/phim/404-slug (1 call, no retry) = 2 total, zero retries per endpoint
        assertEquals(2, retryCounter.get())

        retryCounter.set(0)
        assertNull(retryAdapter.searchFilms("503-query", 1))
        assertEquals("HTTP 503 must retry at most once (2 total attempts)", 2, retryCounter.get())

        resolver.close()
        mockAdapter.close()
        retryAdapter.close()
    }
}
