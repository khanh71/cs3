package com.lotusstream

import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.MovieLoadResponse
import com.lagradost.cloudstream3.SearchQuality
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvSeriesLoadResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lotusstream.sources.vsmov.VSMOVAdapter
import com.lotusstream.sources.vsmov.VSMOVProvider
import com.lotusstream.sources.vsmov.VSMOVStreamProxy
import com.lotusstream.sources.vsmov.VSMOVStreamResolver
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Collections
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class VSMOVIntegrationTest {

    init {
        System.setProperty("java.net.preferIPv4Stack", "true")
    }

    private val okHttpClient: OkHttpClient = OkHttpClient.Builder()
        .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    @Before
    fun setUp() {
        VSMOVStreamProxy.customClientOverride = okHttpClient
        VSMOVStreamProxy.start()
    }

    @After
    fun tearDown() {
        VSMOVStreamProxy.customClientOverride = null
    }

    private fun createLiveEnrichmentApi(): NguonCApi = NguonCApi(
        httpFetcher = { url, headers, _ ->
            val reqBuilder = Request.Builder().url(url).get()
            headers.forEach { (k, v) -> reqBuilder.header(k, v) }
            okHttpClient.newCall(reqBuilder.build()).execute().use { resp ->
                NguonCApi.HttpResult(resp.code, resp.body.string())
            }
        }
    )

    private fun createLiveVsmovProvider(sharedEnrichmentApi: NguonCApi = createLiveEnrichmentApi()): VSMOVProvider {
        val adapter = VSMOVAdapter(
            httpFetcher = { url, headers, _ ->
                val reqBuilder = Request.Builder().url(url).get()
                headers.forEach { (k, v) -> reqBuilder.header(k, v) }
                okHttpClient.newCall(reqBuilder.build()).execute().use { resp ->
                    NguonCApi.HttpResult(resp.code, resp.body.string())
                }
            }
        )
        val resolver = VSMOVStreamResolver(
            siteUrl = adapter.siteUrl,
            customHttpTransport = object : VSMOVStreamResolver.HttpTransport {
                override suspend fun get(
                    url: String,
                    headers: Map<String, String>,
                    timeoutSec: Long,
                ): VSMOVStreamResolver.TransportResponse {
                    val reqBuilder = Request.Builder().url(url).get()
                    headers.forEach { (k, v) -> reqBuilder.header(k, v) }
                    return okHttpClient.newCall(reqBuilder.build()).execute().use { resp ->
                        VSMOVStreamResolver.TransportResponse(
                            code = resp.code,
                            body = resp.body.string(),
                            finalUrl = resp.request.url.toString(),
                        )
                    }
                }
            }
        )
        return VSMOVProvider(
            vsmovAdapter = adapter,
            vsmovResolver = resolver,
            enrichmentApi = sharedEnrichmentApi,
        )
    }

    @Test
    fun `test live VSMOV homepage catalogs pagination taxonomy genres countries and subteam`() = runBlocking {
        val provider = createLiveVsmovProvider()

        assertEquals("VSMOV", provider.name)
        assertEquals("vi", provider.lang)
        assertEquals("https://vsmov.com", provider.mainUrl)

        val expectedCatalogs = listOf(
            "danh-sach/phim-le" to "Phim lẻ",
            "danh-sach/phim-bo" to "Phim bộ",
            "the-loai/truyen-hinh-thuc-te" to "TV Shows",
            "the-loai/hoat-hinh" to "Hoạt hình",
            "quoc-gia/viet-nam" to "Phim Việt Nam",
            "quoc-gia/trung-quoc" to "Phim Trung Quốc",
            "quoc-gia/han-quoc" to "Phim Hàn Quốc",
            "quoc-gia/au-my" to "Phim Âu Mỹ",
        )
        assertEquals(
            "VSMOV homepage must expose exact 8 UI catalogs in order",
            expectedCatalogs,
            provider.mainPage.map { it.data to it.name },
        )

        for (req in provider.mainPage) {
            val page1 = provider.getMainPage(1, MainPageRequest(req.name, req.data, req.horizontalImages))
            val list = page1.items.first().list
            assertTrue("VSMOV catalog '${req.name}' (${req.data}) must return non-empty items", list.isNotEmpty())
            list.forEach { card ->
                assertTrue("Card URL must point to vsmov.com/phim/: ${card.url}", card.url.startsWith("https://vsmov.com/phim/"))
                if (card.quality != null) {
                    assertTrue(
                        "Non-CAM quality must not clutter poster card",
                        card.quality in setOf(SearchQuality.Cam, SearchQuality.HdCam, SearchQuality.CamRip),
                    )
                }
            }
        }

        // Verify pagination on Phim lẻ & Latest films endpoint
        val phimLeReq = MainPageRequest("Phim lẻ", "danh-sach/phim-le", false)
        val p1 = provider.getMainPage(1, phimLeReq)
        val p2 = provider.getMainPage(2, phimLeReq)
        assertTrue("Phim lẻ page 1 must indicate hasNext", p1.hasNext)
        assertTrue("Phim lẻ page 2 must return items", p2.items.first().list.isNotEmpty())
        assertFalse(
            "Page 1 and Page 2 must return distinct films",
            p1.items.first().list.first().url == p2.items.first().list.first().url,
        )

        val latest = provider.vsmovAdapter.getLatestFilms(page = 1)
        assertNotNull(latest)
        assertTrue("Latest films (/api/danh-sach/phim-moi-cap-nhat) must return films", latest!!.items.orEmpty().isNotEmpty())

        // Verify official taxonomy & filter endpoints
        val genres = provider.vsmovAdapter.getGenres()
        val countries = provider.vsmovAdapter.getCountries()
        val years = provider.vsmovAdapter.getYears()
        assertTrue("Genres (/api/the-loai) must not be empty", genres.isNotEmpty())
        assertTrue("Countries (/api/quoc-gia) must include han-quoc", countries.any { it.slug == "han-quoc" })
        assertTrue("Years (/api/nam) must not be empty", years.isNotEmpty())

        val subteam = provider.vsmovAdapter.getSubteamFilms(page = 1, filters = VSMOVAdapter.FilterOptions(limit = 10))
        assertNotNull(subteam)
        assertTrue("Subteam (/api/danh-sach/subteam) must return films", subteam!!.items.orEmpty().isNotEmpty())

        val filteredAll = provider.vsmovAdapter.getCatalogFilms(
            catalogSlug = null,
            page = 1,
            filters = VSMOVAdapter.FilterOptions(limit = 10, type = "single", status = "completed"),
        )
        assertNotNull(filteredAll)
        assertTrue("Filtered /api/danh-sach?type=single&status=completed must return films", filteredAll!!.items.orEmpty().isNotEmpty())
    }

    @Test
    fun `test live VSMOV search pagination empty results and duplicate request coalescing`() = runBlocking {
        val provider = createLiveVsmovProvider()

        val s1 = provider.search("avengers", 1)
        assertTrue("Search 'avengers' page 1 must return results", s1.items.isNotEmpty())
        assertTrue(
            "Search results must expose original English title alongside Vietnamese title",
            s1.items.any { it.name.contains("Avengers", ignoreCase = true) },
        )

        val broad1 = provider.search("tinh", 1)
        assertTrue("Broad search 'tinh' page 1 must have hasNext", broad1.hasNext == true)
        val broad2 = provider.search("tinh", 2)
        assertTrue("Broad search 'tinh' page 2 must return items", broad2.items.isNotEmpty())
        assertFalse(
            "Search page 1 and page 2 must return distinct leading films",
            broad1.items.first().url == broad2.items.first().url,
        )

        val emptyHit = provider.search("zzzzxxxxqqqq99998888nonexistent", 1)
        assertTrue("Non-existent search query must return empty list cleanly", emptyHit.items.isEmpty())
        assertFalse("Empty search result must have hasNext = false", emptyHit.hasNext == true)

        // Verify concurrent in-flight deduplication
        val networkCalls = AtomicInteger(0)
        val coalescedAdapter = VSMOVAdapter(
            httpFetcher = { _, _, _ ->
                networkCalls.incrementAndGet()
                delay(80)
                NguonCApi.HttpResult(
                    code = 200,
                    body = """{"status":true,"items":[{"_id":1,"name":"Phim Test","origin_name":"Test Movie","slug":"phim-test","year":2026}],"pagination":{"totalItems":1,"totalItemsPerPage":20,"currentPage":1,"totalPages":1}}""",
                )
            }
        )
        val jobs = (1..10).map { async { coalescedAdapter.searchFilms("phim test", 1) } }
        val results = jobs.awaitAll()
        assertEquals("10 concurrent identical searches must coalesce into 1 HTTP call", 1, networkCalls.get())
        assertTrue(results.all { it?.items?.size == 1 })
        coalescedAdapter.close()
    }

    @Test
    fun `test live VSMOV single and multi-server MovieLoadResponse external VTT subtitles and PNG-stripped MPEG-TS sync`() = runBlocking {
        val provider = createLiveVsmovProvider()

        // 1. Phim lẻ with external Vietnamese + English subtitles (`mau-xanh-cuoi-cung`)
        val loadResp = provider.load("https://vsmov.com/phim/mau-xanh-cuoi-cung")
        assertNotNull("Live detail for mau-xanh-cuoi-cung must load", loadResp)
        assertTrue("Single movie must map to MovieLoadResponse (got ${loadResp!!::class.simpleName})", loadResp is MovieLoadResponse)
        val movieResp = loadResp as MovieLoadResponse
        assertEquals(TvType.Movie, movieResp.type)
        assertTrue("Title must include Vietnamese and Original name", movieResp.name.contains("Màu Xanh Cuối Cùng") && movieResp.name.contains("The Blue Trail"))
        assertNotNull("Vertical poster must be present", movieResp.posterUrl)
        assertNotNull("Horizontal backdrop must be present", movieResp.backgroundPosterUrl)
        assertNotEqualsPosterAndBackdropIfBothAvailable(movieResp.posterUrl, movieResp.backgroundPosterUrl)
        assertEquals(2025, movieResp.year)
        assertNotNull("Actors must be populated", movieResp.actors)
        assertTrue(movieResp.actors!!.isNotEmpty())

        val links = Collections.synchronizedList(mutableListOf<ExtractorLink>())
        val subs = Collections.synchronizedList(mutableListOf<SubtitleFile>())
        val ok = provider.loadLinks(movieResp.dataUrl, false, { subs.add(it) }, { links.add(it) })
        assertTrue("loadLinks() must succeed for mau-xanh-cuoi-cung", ok)
        assertTrue("Must emit playable ExtractorLink", links.isNotEmpty())
        assertTrue("Must emit external subtitles (got ${subs.map { it.lang }})", subs.size >= 2)
        assertEquals("Vietnamese subtitle must always be prioritized first", "Tiếng Việt", subs.first().lang)
        assertTrue("English subtitle must remain available for selection", subs.any { it.lang == "Tiếng Anh" })

        // Verify normalized WebVTT subtitle playback (zero SRT commas left on cue timing lines!)
        for (sub in subs) {
            assertFalse("Subtitle URL must never be an .m3u8/.mp4 video URL", sub.url.endsWith(".m3u8") || sub.url.endsWith(".mp4"))
            okHttpClient.newCall(Request.Builder().url(sub.url).get().build()).execute().use { subResp ->
                assertEquals("Subtitle HTTP 200 for ${sub.lang}", 200, subResp.code)
                val vttText = subResp.body.string()
                assertTrue("Subtitle must start with WEBVTT header", vttText.startsWith("WEBVTT"))
                val arrowLines = vttText.lines().filter { it.contains("-->") }
                assertTrue("Subtitle must contain cue timing lines", arrowLines.isNotEmpty())
                assertTrue(
                    "All WebVTT cue timing lines must use dot milliseconds (no SRT comma timestamps)",
                    arrowLines.all { line -> !Regex("""\d{2}:\d{2},\d{3}\s*-->""").containsMatchIn(line) },
                )
            }
        }

        // Verify actual HLS playlist + PNG-prefix-stripped 188-byte MPEG-TS segments + HTTP 206 Range seeking
        val primaryLink = links.first()
        assertFalse("Must NEVER emit embed HTML URL as video link", primaryLink.url.contains("/video/"))
        assertEquals(ExtractorLinkType.M3U8, primaryLink.type)
        verifyProxiedHlsAndMpegTsSync(primaryLink)

        // Verify Casting mode (isCasting = true) emits direct HTTPS stream & subtitle URLs (no 127.0.0.1)
        val castLinks = Collections.synchronizedList(mutableListOf<ExtractorLink>())
        val castSubs = Collections.synchronizedList(mutableListOf<SubtitleFile>())
        val castOk = provider.loadLinks(movieResp.dataUrl, true, { castSubs.add(it) }, { castLinks.add(it) })
        assertTrue(castOk)
        assertTrue(castLinks.first().url.startsWith("https://"))
        assertTrue(castSubs.all { it.url.startsWith("https://") })

        // 2. Multi-server Phim lẻ (`tro-tan-vung-len`: "4K" + "vietsub #1") -> MUST STILL BE MovieLoadResponse (no fake episodes!)
        val multiMovieLoad = provider.load("https://vsmov.com/phim/tro-tan-vung-len")
        assertNotNull(multiMovieLoad)
        assertTrue(
            "Multi-server Phim lẻ must still map to MovieLoadResponse without fake episodes",
            multiMovieLoad is MovieLoadResponse,
        )
        val multiMovieLinks = Collections.synchronizedList(mutableListOf<ExtractorLink>())
        val multiMovieOk = provider.loadLinks(
            (multiMovieLoad as MovieLoadResponse).dataUrl,
            false,
            {},
            { multiMovieLinks.add(it) },
        )
        assertTrue("Multi-server Phim lẻ loadLinks() must succeed", multiMovieOk)
        assertTrue("Multi-server Phim lẻ must emit multiple servers (4K + Phụ Đề)", multiMovieLinks.size >= 2)
        assertTrue("4K server must expose 2160p quality", multiMovieLinks.any { it.name.contains("4K") && it.quality == Qualities.P2160.value })
        verifyProxiedHlsAndMpegTsSync(multiMovieLinks.first())
    }

    @Test
    fun `test live VSMOV TvSeries multi-server tabs episode sorting season awareness and cross-server subtitle preservation`() = runBlocking {
        val provider = createLiveVsmovProvider()

        // `chuyen-nang-ok` has 3 servers: Lồng tiếng #1, Thuyết minh #1, Vietsub #1 (where external VTT subs live on Vietsub #1)
        val seriesLoad = provider.load("https://vsmov.com/phim/chuyen-nang-ok")
        assertNotNull("Live series chuyen-nang-ok must load", seriesLoad)
        assertTrue("Series must map to TvSeriesLoadResponse", seriesLoad is TvSeriesLoadResponse)
        val tv = seriesLoad as TvSeriesLoadResponse
        assertTrue("Multi-server series must expose >= 2 server tabs", (tv.seasonNames?.size ?: 0) >= 2)

        // Check strict ascending episode order within each server tab
        val bySeason = tv.episodes.groupBy { it.season }
        for ((seasonIdx, eps) in bySeason) {
            val epNums = eps.mapNotNull { it.episode }
            assertEquals("Episodes in server tab $seasonIdx must be sorted ascending", epNums.sorted(), epNums)
        }

        // Click Episode 1 specifically from a non-Vietsub tab (e.g. Lồng Tiếng or Thuyết Minh)
        // and verify: (a) that server's ExtractorLink is emitted FIRST, AND (b) external subtitles from sibling Vietsub server are STILL preserved!
        val nonVietsubSeason = tv.seasonNames!!.firstOrNull {
            it.name?.contains("Lồng Tiếng", ignoreCase = true) == true ||
                it.name?.contains("Thuyết Minh", ignoreCase = true) == true
        }
        assertNotNull("chuyen-nang-ok must have Lồng Tiếng or Thuyết Minh tab", nonVietsubSeason)
        val expectedTabName = nonVietsubSeason!!.name.orEmpty()
        val ep1FromDubTab = tv.episodes.first { it.season == nonVietsubSeason.season && it.episode == 1 }

        val epLinks = Collections.synchronizedList(mutableListOf<ExtractorLink>())
        val epSubs = Collections.synchronizedList(mutableListOf<SubtitleFile>())
        val epOk = provider.loadLinks(ep1FromDubTab.data, false, { epSubs.add(it) }, { epLinks.add(it) })
        assertTrue("Series episode loadLinks() must succeed", epOk)
        assertTrue("Must emit multiple server links for in-player switching", epLinks.size >= 2)
        assertTrue(
            "Leading emitted link must match the clicked server tab ($expectedTabName), got ${epLinks.first().name}",
            epLinks.first().name.contains(expectedTabName, ignoreCase = true),
        )
        assertTrue(
            "Subtitles from sibling Vietsub server MUST NOT be lost when playing/switching to $expectedTabName",
            epSubs.any { it.lang == "Tiếng Việt" },
        )
        verifyProxiedHlsAndMpegTsSync(epLinks.first())

        // Verify explicit Season 2 series (`van-de-gia-dinh-phan-2`, tmdb.season = 2)
        val s2Load = provider.load("https://vsmov.com/phim/van-de-gia-dinh-phan-2")
        assertTrue(s2Load is TvSeriesLoadResponse)
        val s2Eps = (s2Load as TvSeriesLoadResponse).episodes
        assertTrue("Season 2 series must have sorted episodes starting at 1", s2Eps.first().episode == 1)
    }

    @Test
    fun `test defensive JSON edge cases PNG prefix stripping offsets WebVTT normalization and broken host resilience`() = runBlocking {
        // 1. Malformed `poster_url: {}`, `drive.google.com/.../view`, string pagination `"totalItemsPerPage": "5"`
        val trickyListJson = """
            {
              "status": true,
              "items": [
                {
                  "_id": 13024,
                  "name": "Băng Đảng, Súng Và Xác Sống",
                  "origin_name": "Gangsters, Guns and Zombies",
                  "slug": "bang-dang-sung-va-xac-song",
                  "poster_url": {},
                  "thumb_url": "https://drive.google.com/file/d/15acNZCdOMT7U-UXJfxwr_PzbylZYr-t2/view?usp=sharing",
                  "year": "2012"
                },
                {
                  "_id": "56165",
                  "name": "Phim Chuẩn",
                  "origin_name": "Valid Film",
                  "slug": "phim-chuan",
                  "poster_url": "backdrop.jpg",
                  "thumb_url": "poster.jpg",
                  "year": 2026
                }
              ],
              "pathImage": "https://vsmov.com/storage/images/",
              "pagination": {
                "totalItems": "100",
                "totalItemsPerPage": "5",
                "currentPage": "1",
                "totalPages": "20"
              }
            }
        """.trimIndent()

        val parsedList = VSMOVAdapter.parseListJson(trickyListJson)
        assertNotNull("List with poster_url:{} and string pagination must parse cleanly", parsedList)
        val parsedItems = parsedList!!.items!!
        assertEquals(2, parsedItems.size)
        assertNull("Non-image Google Drive /view link and {} object must resolve to null cleanly", parsedItems[0].thumbUrl)
        assertEquals("https://vsmov.com/storage/images/poster.jpg", parsedItems[1].thumbUrl)
        assertEquals("https://vsmov.com/storage/images/backdrop.jpg", parsedItems[1].posterUrl)
        assertEquals(20, parsedList.paginate?.totalPage)
        assertEquals(5, parsedList.paginate?.itemsPerPage)

        // 2. Variable-length PNG prefix detection (260, 499, 637 bytes) before 0x47 MPEG-TS packets
        for (prefixLen in listOf(0, 260, 478, 499, 501, 637, 1500)) {
            val synthetic = buildSyntheticPngPrefixedTs(prefixLen, packetCount = 8)
            val detected = VSMOVStreamProxy.findMpegTsSyncOffset(synthetic, synthetic.size)
            assertEquals("Must detect exact MPEG-TS sync offset for prefixLen=$prefixLen", prefixLen, detected)
            assertEquals(0x47.toByte(), synthetic[detected])
            assertEquals(0x47.toByte(), synthetic[detected + 188])
        }

        // 3. WebVTT normalization from SRT-comma WebVTT & raw SRT
        val malformedVtt = "\uFEFFWEBVTT\r\n\r\n1\r\n00:00:53,916 --> 00:00:56,531\r\nXin chào!\r\n"
        val cleanVtt = VSMOVStreamProxy.normalizeToWebVtt(malformedVtt)
        assertTrue(cleanVtt.startsWith("WEBVTT\n"))
        assertTrue("Comma timestamps must become WebVTT dot timestamps", cleanVtt.contains("00:00:53.916 --> 00:00:56.531"))

        // 4. API 500 single retry + 404 zero retry + expired stream / broken embed isolation
        val attempts500 = AtomicInteger(0)
        val retryAdapter = VSMOVAdapter(
            httpFetcher = { url, _, _ ->
                if (url.contains("not-found")) {
                    attempts500.incrementAndGet()
                    NguonCApi.HttpResult(404, """{"status":false}""")
                } else {
                    val c = attempts500.incrementAndGet()
                    if (c == 1) throw IOException("Simulated timeout")
                    NguonCApi.HttpResult(200, """{"status":true,"items":[],"pagination":{"totalItems":0,"totalItemsPerPage":24,"currentPage":1,"totalPages":0}}""")
                }
            }
        )
        assertNotNull("Transient timeout on attempt 1 must recover on attempt 2", retryAdapter.getLatestFilms(1))
        assertEquals(2, attempts500.get())
        attempts500.set(0)
        assertNull("HTTP 404 must not retry", retryAdapter.getFilmDetail("not-found"))
        assertEquals(1, attempts500.get())
        retryAdapter.close()

        // Broken / expired embed host must return false and NEVER emit raw embed URL
        val deadResolver = VSMOVStreamResolver(
            customHttpTransport = object : VSMOVStreamResolver.HttpTransport {
                override suspend fun get(url: String, headers: Map<String, String>, timeoutSec: Long): VSMOVStreamResolver.TransportResponse {
                    return if (url.contains("/video/")) {
                        VSMOVStreamResolver.TransportResponse(
                            code = 200,
                            body = """<script>const playerOptions = { subtitles: [], enableSignedUrl: true, signedMasterUrl: "https://v1.streamvsmov.com/stream/expired/master.m3u8?expires=1" };</script>""",
                            finalUrl = url,
                        )
                    } else {
                        VSMOVStreamResolver.TransportResponse(403, "Expired signature", url)
                    }
                }
            }
        )
        val deadLinks = mutableListOf<ExtractorLink>()
        val deadOk = deadResolver.resolveAndEmit(
            providerName = "VSMOV",
            movieSlug = "expired-film",
            qualityHint = "HD",
            source = NguonCServerSource("Vietsub", "Full", "tap-full", embed = "https://v1.streamvsmov.com/video/11111111-2222-3333-4444-555555555555"),
            isCasting = false,
            subtitleCallback = {},
            callback = { deadLinks.add(it) },
        )
        assertFalse("Expired 403 stream must return false cleanly", deadOk)
        assertTrue("Expired stream must never emit raw embed URL or dead m3u8", deadLinks.isEmpty())
        deadResolver.close()
    }

    private fun verifyProxiedHlsAndMpegTsSync(link: ExtractorLink) {
        assertTrue("Local playback link must route via VSMOVStreamProxy 127.0.0.1", link.url.startsWith("http://127.0.0.1:"))

        val playlistText = okHttpClient.newCall(Request.Builder().url(link.url).get().build()).execute().use { resp ->
            assertEquals("Proxied playlist HTTP 200", 200, resp.code)
            resp.body.string()
        }
        assertTrue("Proxied playlist must start with #EXTM3U", playlistText.startsWith("#EXTM3U"))

        val mediaPlaylist = if (playlistText.contains("/sub.m3u8?")) {
            val subUrl = playlistText.lineSequence().map { it.trim() }.first { it.startsWith("http://127.0.0.1:") && it.contains("/sub.m3u8?") }
            okHttpClient.newCall(Request.Builder().url(subUrl).get().build()).execute().use { resp ->
                assertEquals(200, resp.code)
                resp.body.string()
            }
        } else {
            playlistText
        }

        val segUrls = mediaPlaylist.lineSequence()
            .map { it.trim() }
            .filter { it.startsWith("http://127.0.0.1:") && it.contains("/seg/") && it.endsWith(".ts") }
            .take(2)
            .toList()
        assertTrue("Rewritten media playlist must contain .ts segment URLs", segUrls.isNotEmpty())

        // Verify first 2 segments both start cleanly at MPEG-TS sync byte 0x47 (even when upstream offsets differ per segment!)
        for ((idx, segUrl) in segUrls.withIndex()) {
            okHttpClient.newCall(Request.Builder().url(segUrl).get().build()).execute().use { segResp ->
                assertEquals("Segment $idx HTTP 200", 200, segResp.code)
                assertEquals("video/mp2t", segResp.header("Content-Type"))
                val bytes = segResp.body.bytes()
                assertTrue("Segment $idx must contain real video payload (> 10KB)", bytes.size > 10 * 1024)
                assertEquals("Segment $idx byte 0 MUST be MPEG-TS 0x47 after PNG stripping", 0x47.toByte(), bytes[0])
                assertEquals("Segment $idx byte 188 MUST be MPEG-TS 0x47", 0x47.toByte(), bytes[188])
                assertEquals("Segment $idx byte 376 MUST be MPEG-TS 0x47", 0x47.toByte(), bytes[376])
                assertEquals("Stripped segment length must align to 188-byte TS packets", 0, bytes.size % 188)
            }
        }

        // Verify HTTP 206 Partial Content Range request aligns to 188-byte MPEG-TS packets
        val rangeReq = Request.Builder()
            .url(segUrls.first())
            .header("Range", "bytes=1880-3759")
            .get()
            .build()
        okHttpClient.newCall(rangeReq).execute().use { rangeResp ->
            assertEquals(206, rangeResp.code)
            val slice = rangeResp.body.bytes()
            assertEquals(1880, slice.size)
            assertEquals("Range-aligned byte 0 must be 0x47", 0x47.toByte(), slice[0])
            assertEquals("Range-aligned byte 188 must be 0x47", 0x47.toByte(), slice[188])
        }
    }

    private fun assertNotEqualsPosterAndBackdropIfBothAvailable(poster: String?, backdrop: String?) {
        if (poster != null && backdrop != null) {
            assertFalse("Vertical poster and horizontal backdrop must not be swapped/collapsed", poster == backdrop)
        }
    }

    private fun buildSyntheticPngPrefixedTs(prefixLength: Int, packetCount: Int): ByteArray {
        val out = ByteArrayOutputStream(prefixLength + packetCount * 188)
        if (prefixLength >= 20) {
            // Minimal valid PNG signature + IEND chunk at bytes 0..19, followed by 0xFF padding up to prefixLength
            val pngSigAndIend = byteArrayOf(
                0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
                0x00, 0x00, 0x00, 0x00, 0x49, 0x45, 0x4E, 0x44,
                0xAE.toByte(), 0x42, 0x60, 0x82.toByte(),
            )
            out.write(pngSigAndIend)
            repeat(prefixLength - pngSigAndIend.size) { out.write(0xFF) }
        } else {
            repeat(prefixLength) { out.write(0xFF) }
        }
        repeat(packetCount) { pkt ->
            out.write(0x47)
            for (b in 1 until 188) {
                out.write((pkt + b) and 0xFF)
            }
        }
        return out.toByteArray()
    }
}
