package com.nguonc

import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.MovieLoadResponse
import com.lagradost.cloudstream3.SearchQuality
import com.lagradost.cloudstream3.ShowStatus
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvSeriesLoadResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.Collections
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class NguonCProviderTest {

    init {
        System.setProperty("java.net.preferIPv4Stack", "true")
    }

    // Uses the exact same OkHttp HTTP/2 + HTTP/1.1 ALPN stack used by Cloudstream on Android
    private val okHttpClient: OkHttpClient = OkHttpClient.Builder()
        .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private fun createLiveProvider(): NguonCProvider {
        val liveApi = NguonCApi(
            httpFetcher = { url, headers, _ ->
                val reqBuilder = Request.Builder().url(url).get()
                headers.forEach { (k, v) -> reqBuilder.header(k, v) }
                okHttpClient.newCall(reqBuilder.build()).execute().use { resp ->
                    NguonCApi.HttpResult(resp.code, resp.body.string())
                }
            }
        )
        val liveResolver = NguonCResolver(
            customHttpTransport = object : NguonCResolver.HttpTransport {
                override suspend fun get(
                    url: String,
                    headers: Map<String, String>,
                    timeoutSec: Long,
                ): NguonCResolver.TransportResponse {
                    val reqBuilder = Request.Builder().url(url).get()
                    headers.forEach { (k, v) -> reqBuilder.header(k, v) }
                    return okHttpClient.newCall(reqBuilder.build()).execute().use { resp ->
                        NguonCResolver.TransportResponse(resp.code, resp.body.string())
                    }
                }

                override suspend fun postJson(
                    url: String,
                    jsonBody: String,
                    headers: Map<String, String>,
                    timeoutSec: Long,
                ): NguonCResolver.TransportResponse {
                    val reqBuilder = Request.Builder()
                        .url(url)
                        .post(jsonBody.toRequestBody(jsonMediaType))
                    headers.forEach { (k, v) -> reqBuilder.header(k, v) }
                    return okHttpClient.newCall(reqBuilder.build()).execute().use { resp ->
                        NguonCResolver.TransportResponse(resp.code, resp.body.string())
                    }
                }
            }
        )
        return NguonCProvider(api = liveApi, resolver = liveResolver)
    }

    @Test
    fun `test live homepage and all official filter categories with pagination`() = runBlocking {
        val provider = createLiveProvider()

        val expectedCatalogs = listOf(
            "films/danh-sach/phim-le" to "Phim lẻ",
            "films/danh-sach/phim-bo" to "Phim bộ",
            "films/danh-sach/tv-shows" to "TV Shows",
            "films/danh-sach/hoat-hinh" to "Hoạt hình",
            "films/quoc-gia/viet-nam" to "Phim Việt Nam",
            "films/quoc-gia/trung-quoc" to "Phim Trung Quốc",
            "films/quoc-gia/han-quoc" to "Phim Hàn Quốc",
            "films/quoc-gia/my" to "Phim Âu Mỹ",
        )
        assertEquals(
            "Homepage must expose exact 8 requested catalogs in order",
            expectedCatalogs,
            provider.mainPage.map { it.data to it.name },
        )

        val firstCatalogReq = MainPageRequest("Phim lẻ", "films/danh-sach/phim-le", false)
        val page1 = provider.getMainPage(1, firstCatalogReq)
        val page2 = provider.getMainPage(2, firstCatalogReq)

        assertTrue("Page 1 must return items", page1.items.first().list.isNotEmpty())
        assertTrue("Page 1 must indicate hasNext", page1.hasNext)
        assertTrue("Page 2 must return items", page2.items.first().list.isNotEmpty())
        assertFalse(
            "Page 1 and Page 2 must return distinct films",
            page1.items.first().list.first().url == page2.items.first().list.first().url
        )

        page1.items.first().list.forEach { item ->
            assertNotNull("Poster must be present for ${item.name}", item.posterUrl)
            assertTrue(
                "Poster URL must route through LocalHlsProxy /poster endpoint",
                item.posterUrl!!.startsWith("http://127.0.0.1:") && item.posterUrl!!.contains("/poster?"),
            )
            // Only CAM releases may show a quality badge
            if (item.quality != null) {
                assertTrue(
                    "Non-CAM quality must never appear on poster (got ${item.quality})",
                    item.quality in setOf(SearchQuality.Cam, SearchQuality.HdCam, SearchQuality.CamRip),
                )
            }
        }

        for ((path, title) in expectedCatalogs) {
            val resp = provider.getMainPage(1, MainPageRequest(title, path, false))
            assertTrue("Category '$title' ($path) should not be empty", resp.items.first().list.isNotEmpty())
        }
    }

    @Test
    fun `test live search multilingual queries and pagination`() = runBlocking {
        val provider = createLiveProvider()

        val page1 = provider.search("conan", 1)
        assertTrue("Search 'conan' page 1 must have results", page1.items.isNotEmpty())
        assertTrue("Search 'conan' page 1 must have next page", page1.hasNext == true)

        val page2 = provider.search("conan", 2)
        assertTrue("Search 'conan' page 2 must have results", page2.items.isNotEmpty())
        assertFalse(page1.items.first().url == page2.items.first().url)

        val englishSearch = provider.search("Hotaru no Yomeiri")
        assertTrue("Romaji alias search should find film", englishSearch.isNotEmpty())
        assertTrue(
            "Search display name should expose original alias",
            englishSearch.first().name.contains("Hotaru no Yomeiri", ignoreCase = true)
        )
    }

    @Test
    fun `test live MovieLoadResponse TvSeriesLoadResponse and multi-server OkHttp playback verification`() = runBlocking {
        val provider = createLiveProvider()

        // 1. MovieLoadResponse (Phim lẻ) + real HLS & MPEG-TS playback verification via OkHttp
        val movieLoad = provider.load("https://phim.nguonc.com/phim/conan-nguoi-hung-barbarian")
        assertNotNull("Movie LoadResponse must not be null", movieLoad)
        assertTrue("Expected MovieLoadResponse, got ${movieLoad!!::class.simpleName}", movieLoad is MovieLoadResponse)
        val movie = movieLoad as MovieLoadResponse
        assertEquals(2011, movie.year)
        assertEquals(113, movie.duration)
        assertNotNull(movie.posterUrl)
        assertNotNull(movie.backgroundPosterUrl)
        assertFalse("Vertical poster and horizontal backdrop must be distinct URLs", movie.posterUrl == movie.backgroundPosterUrl)
        assertTrue("Movie actors should include Marcus Nispel / Jason Momoa", movie.actors.orEmpty().isNotEmpty())

        val movieLinks = Collections.synchronizedList(mutableListOf<ExtractorLink>())
        val movieSubs = Collections.synchronizedList(mutableListOf<SubtitleFile>())
        val movieResolved = provider.loadLinks(movie.dataUrl, false, { movieSubs.add(it) }, { movieLinks.add(it) })
        assertTrue("Movie loadLinks() must succeed", movieResolved)
        assertTrue("Movie must emit at least 1 playable link", movieLinks.isNotEmpty())
        verifyActualHlsPlaybackAndMpegTsSync(movieLinks.first())

        // 2. TvSeriesLoadResponse with multiple separated selectable servers (Thuyết Minh + Vietsub)
        val multiServerMovie = provider.load("https://phim.nguonc.com/phim/san-nha-co-em")
        assertNotNull(multiServerMovie)
        assertTrue(multiServerMovie is TvSeriesLoadResponse)
        val series = multiServerMovie as TvSeriesLoadResponse
        assertTrue("Series must have episodes", series.episodes.isNotEmpty())
        assertEquals(ShowStatus.Ongoing, series.showStatus)
        val seasons = series.seasonNames.orEmpty()
        assertTrue(
            "Multi-server series must expose each server as a separate selectable SeasonData tab (got $seasons)",
            seasons.size >= 2,
        )
        assertEquals(listOf("Thuyết Minh", "Phụ Đề"), seasons.take(2).map { it.name })

        for (seasonData in seasons.take(2)) {
            val firstEpInServer = series.episodes.firstOrNull { it.season == seasonData.season }
            assertNotNull("Server '${seasonData.name}' must have its own episodes", firstEpInServer)
            val serverLinks = Collections.synchronizedList(mutableListOf<ExtractorLink>())
            val resolved = provider.loadLinks(firstEpInServer!!.data, false, {}, { serverLinks.add(it) })
            assertTrue("Server '${seasonData.name}' episode 1 must resolve", resolved)
            assertEquals("Each unmerged server tab must emit its single dedicated server stream", 1, serverLinks.size)
            val link = serverLinks.first()
            assertFalse("Must NEVER emit embed.php as stream link", link.url.contains("embed.php"))
            assertEquals(ExtractorLinkType.M3U8, link.type)
            verifyActualHlsPlaybackAndMpegTsSync(link)
        }

        // 3. Completed Anime / Series check
        val animeLoad = provider.load("https://phim.nguonc.com/phim/dam-cuoi-dom-dom")
        assertNotNull(animeLoad)
        assertTrue(animeLoad is TvSeriesLoadResponse)
        val anime = animeLoad as TvSeriesLoadResponse
        assertEquals(TvType.Anime, anime.type)
        assertEquals(ShowStatus.Completed, anime.showStatus)
        assertEquals(12, anime.episodes.size)
        assertEquals(1, anime.episodes.first().episode)
        assertEquals(12, anime.episodes.last().episode)
    }

    private fun verifyActualHlsPlaybackAndMpegTsSync(link: ExtractorLink) {
        val plReqBuilder = Request.Builder()
            .url(link.url)
            .header("Referer", link.referer)
            .get()
        link.headers.forEach { (k, v) -> plReqBuilder.header(k, v) }

        val m3u8 = okHttpClient.newCall(plReqBuilder.build()).execute().use { plResp ->
            assertEquals("Playlist HTTP status must be 200 for ${link.name} (protocol=${plResp.protocol})", 200, plResp.code)
            plResp.body.string()
        }

        assertTrue("Playlist must start with #EXTM3U", m3u8.trimStart().startsWith("#EXTM3U"))
        assertFalse("Playlist must not remain #ENC-AESGCM encrypted", m3u8.contains("#ENC-AESGCM"))

        val firstSegLine = m3u8.lineSequence()
            .map { line -> line.trim() }
            .firstOrNull { line -> line.isNotEmpty() && !line.startsWith("#") }
        assertNotNull("Playlist must contain media segments", firstSegLine)

        val segUrl = if (firstSegLine!!.startsWith("http")) {
            firstSegLine
        } else {
            URI.create(link.url).resolve(firstSegLine).toString()
        }

        val segReqBuilder = Request.Builder()
            .url(segUrl)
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

    @Test
    fun `test episode natural numeric sorting multi-server preservation and missing data resilience`() = runBlocking {
        val servers = listOf(
            NguonCEpisodeServer(
                serverName = "Vietsub #1",
                items = listOf(
                    NguonCEpisodeItem(name = "1", slug = "tap-1", embed = "https://embed1.streamc.xyz/embed.php?hash=a1"),
                    NguonCEpisodeItem(name = "10", slug = "tap-10", embed = "https://embed1.streamc.xyz/embed.php?hash=a10"),
                    NguonCEpisodeItem(name = "2", slug = "tap-2", embed = "https://embed1.streamc.xyz/embed.php?hash=a2"),
                    NguonCEpisodeItem(name = "OVA Đặc Biệt", slug = "tap-ova", embed = "https://embed1.streamc.xyz/embed.php?hash=aova"),
                )
            ),
            NguonCEpisodeServer(
                serverName = "Thuyết minh #1",
                items = listOf(
                    NguonCEpisodeItem(name = "01", slug = "tap-01", embed = "https://embed2.streamc.xyz/embed.php?hash=b1"),
                    NguonCEpisodeItem(name = "02", slug = "tap-02", embed = "https://embed2.streamc.xyz/embed.php?hash=b2"),
                )
            )
        )

        val sorted = NguonCParser.groupAndSortEpisodes(servers)
        assertEquals(4, sorted.size)
        assertEquals(listOf(1, 2, 10, null), sorted.map { it.episodeNumber })
        assertEquals(2, sorted[0].sources.size)
        assertEquals(listOf("Thuyết minh #1", "Vietsub #1"), sorted[0].sources.map { it.serverName })
        assertEquals("tap-01", sorted[0].sources[0].episodeSlug)
        assertEquals("tap-1", sorted[0].sources[1].episodeSlug)
        assertEquals("OVA Đặc Biệt", sorted[3].rawName)

        val emptyCategoryJson = """
            {
              "status": "success",
              "movie": {
                "name": "Phim Sắp Chiếu",
                "slug": "phim-sap-chieu",
                "year": "2026",
                "total_episodes": 16,
                "current_episode": "Trailer",
                "category": [],
                "episodes": []
              }
            }
        """.trimIndent()

        val parsed = NguonCParser.parseDetailResponse(emptyCategoryJson)
        assertNotNull(parsed?.movie)
        val provider = createLiveProvider()
        val loadResp = with(NguonCParser) { provider.toLoadResponse(parsed!!.movie!!) }
        assertTrue(loadResp is TvSeriesLoadResponse)
        assertTrue(loadResp!!.comingSoon)
        assertEquals(0, (loadResp as TvSeriesLoadResponse).episodes.size)
    }

    @Test
    fun `test in-flight request deduplication bounded retry and error handling`() = runBlocking {
        val networkCalls = AtomicInteger(0)
        val mockApi = NguonCApi(
            httpFetcher = { url, _, _ ->
                networkCalls.incrementAndGet()
                delay(120)
                when {
                    url.contains("not-found") -> NguonCApi.HttpResult(404, """{"status":"error","message":"Not found"}""")
                    url.contains("server-error") -> NguonCApi.HttpResult(503, "Service Unavailable")
                    else -> NguonCApi.HttpResult(
                        200,
                        """{"status":"success","paginate":{"current_page":1,"total_page":1},"items":[{"name":"Test","slug":"test"}]}"""
                    )
                }
            }
        )

        val concurrent = (1..5).map {
            async { mockApi.searchFilms("conan", 1) }
        }.awaitAll()
        assertEquals("Concurrent identical requests must be deduplicated", 1, networkCalls.get())
        assertTrue(concurrent.all { it?.items?.size == 1 })

        mockApi.searchFilms("conan", 1)
        assertEquals(1, networkCalls.get())

        networkCalls.set(0)
        val missing = mockApi.getFilmDetail("not-found")
        assertNull(missing)
        assertEquals("HTTP 404 must not retry", 1, networkCalls.get())

        networkCalls.set(0)
        val failed = mockApi.getFilmDetail("server-error")
        assertNull(failed)
        assertEquals("HTTP 503 must cap at 2 attempts (1 retry)", 2, networkCalls.get())
    }

    @Test
    fun `test aesgcm-v1 bootstrap envelope decryption subtitle extraction and broken embed safety`() = runBlocking {
        val apiUrl = "https://embed99.streamc.xyz/embed.php?hash=0123456789abcdef0123456789abcdef"
        val innerJson = """
            {
              "video": "0123456789abcdef0123456789abcdef",
              "preissued": {
                "playlist": "https://embed99.streamc.xyz/token_playlist_hls",
                "playlistFormat": "hls"
              },
              "tracks": [
                {"file": "/subs/vi.vtt", "label": "Tiếng Việt", "kind": "captions"}
              ]
            }
        """.trimIndent()

        val aad = "stream-bootstrap-v1\n$apiUrl".toByteArray(StandardCharsets.UTF_8)
        val key = NguonCResolver.sha256(aad)
        val iv = ByteArray(12) { (it + 1).toByte() }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        cipher.updateAAD(aad)
        val ciphertext = cipher.doFinal(innerJson.toByteArray(StandardCharsets.UTF_8))
        val ivHex = iv.joinToString("") { "%02x".format(it) }
        val b64 = java.util.Base64.getEncoder().encodeToString(ciphertext)
        val sealedEnvelope = """{"format":"aesgcm-v1","iv":"$ivHex","data":"$b64"}"""

        val mockM3u8 = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-TARGETDURATION:6
            #EXT-X-PLAYLIST-TYPE:VOD
            #EXTINF:5.000,
            chunks/seg_000.png
            #EXTINF:5.000,
            chunks/seg_001.png
            #EXT-X-ENDLIST
        """.trimIndent()

        val resolver = NguonCResolver(
            customHttpTransport = object : NguonCResolver.HttpTransport {
                override suspend fun get(url: String, headers: Map<String, String>, timeoutSec: Long) =
                    if (url == "https://embed99.streamc.xyz/token_playlist_hls") {
                        NguonCResolver.TransportResponse(200, mockM3u8)
                    } else {
                        NguonCResolver.TransportResponse(404, "")
                    }

                override suspend fun postJson(url: String, jsonBody: String, headers: Map<String, String>, timeoutSec: Long) =
                    if (url == apiUrl) {
                        NguonCResolver.TransportResponse(200, sealedEnvelope)
                    } else {
                        NguonCResolver.TransportResponse(404, "Not found")
                    }
            }
        )

        val provider = NguonCProvider(api = NguonCApi(), resolver = resolver)
        val payload = NguonCParser.toJson(
            NguonCLinkPayload(
                movieSlug = "test-film",
                quality = "FHD",
                sources = listOf(
                    NguonCServerSource("Broken #1", "1", "tap-1", embed = "https://embed00.streamc.xyz/embed.php?hash=dead"),
                    NguonCServerSource("Vietsub #1", "1", "tap-1", embed = apiUrl),
                )
            )
        )

        val links = Collections.synchronizedList(mutableListOf<ExtractorLink>())
        val subs = Collections.synchronizedList(mutableListOf<SubtitleFile>())
        val ok = provider.loadLinks(payload, false, { subs.add(it) }, { links.add(it) })

        assertTrue("Healthy server must succeed even when sibling server fails", ok)
        assertEquals("Only playable stream must be emitted (never broken embed)", 1, links.size)
        assertTrue("Playlist must be routed through LocalHlsProxy", links[0].url.startsWith("http://127.0.0.1:"))
        val proxiedM3u8 = okHttpClient.newCall(Request.Builder().url(links[0].url).get().build()).execute().use {
            assertEquals(200, it.code)
            it.body.string()
        }
        assertTrue("Proxied playlist must rewrite .png segments to .ts", proxiedM3u8.contains(".ts"))
        assertFalse("Proxied playlist must not expose .png segments", proxiedM3u8.contains(".png"))
        assertEquals(1, subs.size)
        assertEquals("https://embed99.streamc.xyz/subs/vi.vtt", subs[0].url)
    }

    @Test
    fun `test poster badges CAM-only quality per-server episode counts movie servers and priority order`() = runBlocking {
        // 1. Quality badge: hidden unless CAM
        assertNull(NguonCParser.parseSearchQuality("HD", "FULL"))
        assertNull(NguonCParser.parseSearchQuality("FHD", "Tập 12"))
        assertNull(NguonCParser.parseSearchQuality("4K", "Hoàn tất (16/16)"))
        assertNull(NguonCParser.parseSearchQuality("BluRay", null))
        assertEquals(SearchQuality.Cam, NguonCParser.parseSearchQuality("CAM", "FULL"))
        assertEquals(SearchQuality.HdCam, NguonCParser.parseSearchQuality("HDCAM", "FULL"))
        assertEquals(SearchQuality.HdCam, NguonCParser.parseSearchQuality("HDTC", null))
        assertEquals(SearchQuality.CamRip, NguonCParser.parseSearchQuality("CAMRIP", null))

        // 2. Series: multiple sources of same server type (e.g. Lồng Tiếng FPTPlay + VieON) collapse into 1 badge
        // showing the max episode number across those sources, keeping all 3 canonical labels (Lồng tiếng -> Thuyết minh -> Phụ đề)
        val seriesDetail = NguonCMovieDetail(
            name = "Phim Bộ Đa Nguồn",
            slug = "phim-bo-da-nguon",
            totalEpisodes = 30,
            currentEpisode = "Tập 25",
            episodes = listOf(
                NguonCEpisodeServer(
                    serverName = "Vietsub #1",
                    items = (1..25).map {
                        NguonCEpisodeItem(name = "$it", slug = "tap-$it", embed = "https://embed1.streamc.xyz/embed.php?hash=vs$it")
                    } + NguonCEpisodeItem(name = "Trailer", slug = "trailer", embed = "https://embed1.streamc.xyz/embed.php?hash=tr")
                ),
                NguonCEpisodeServer(
                    serverName = "Vietsub #2",
                    items = (1..20).map {
                        NguonCEpisodeItem(name = "$it", slug = "tap-$it", embed = "https://embed2.streamc.xyz/embed.php?hash=vsb$it")
                    }
                ),
                NguonCEpisodeServer(
                    serverName = "Thuyết minh #1",
                    items = (1..18).map {
                        NguonCEpisodeItem(name = "$it", slug = "tap-$it", embed = "https://embed3.streamc.xyz/embed.php?hash=tm$it")
                    }
                ),
                NguonCEpisodeServer(
                    serverName = "Lồng Tiếng (FPTPlay)",
                    items = (1..12).map {
                        NguonCEpisodeItem(name = "$it", slug = "tap-$it", embed = "https://embed4.streamc.xyz/embed.php?hash=ltf$it")
                    }
                ),
                NguonCEpisodeServer(
                    serverName = "Lồng Tiếng (VieON)",
                    items = (1..16).map {
                        NguonCEpisodeItem(name = "$it", slug = "tap-$it", embed = "https://embed5.streamc.xyz/embed.php?hash=ltv$it")
                    }
                ),
            ),
        )
        val seriesBadges = NguonCParser.computePosterBadgesFromDetail(seriesDetail, "films/danh-sach/phim-bo")
        assertEquals(
            listOf("Lồng tiếng 16", "Thuyết minh 18", "Phụ đề 25"),
            seriesBadges.map { it.displayText },
        )

        // 3. Movie (Phim lẻ): show all 3 available server types without episode counts, ordered Lồng tiếng -> Thuyết minh -> Phụ đề
        val movieDetail = NguonCMovieDetail(
            name = "Phim Lẻ Đa Server",
            slug = "phim-le-da-server",
            totalEpisodes = 1,
            currentEpisode = "FULL",
            episodes = listOf(
                NguonCEpisodeServer(
                    serverName = "Vietsub #1",
                    items = listOf(NguonCEpisodeItem(name = "FULL", slug = "full", embed = "https://embed1.streamc.xyz/embed.php?hash=m1"))
                ),
                NguonCEpisodeServer(
                    serverName = "Thuyết minh #1",
                    items = listOf(NguonCEpisodeItem(name = "FULL", slug = "full", embed = "https://embed2.streamc.xyz/embed.php?hash=m2"))
                ),
                NguonCEpisodeServer(
                    serverName = "Lồng Tiếng (FPTPlay)",
                    items = listOf(NguonCEpisodeItem(name = "FULL", slug = "full", embed = "https://embed3.streamc.xyz/embed.php?hash=m3"))
                ),
                NguonCEpisodeServer(
                    serverName = "Lồng Tiếng (VieON)",
                    items = listOf(NguonCEpisodeItem(name = "FULL", slug = "full", embed = "https://embed4.streamc.xyz/embed.php?hash=m4"))
                ),
            ),
        )
        val movieBadges = NguonCParser.computePosterBadgesFromDetail(movieDetail, "films/danh-sach/phim-le")
        assertEquals(
            listOf("Lồng tiếng", "Thuyết minh", "Phụ đề"),
            movieBadges.map { it.displayText },
        )

        // 4. Trailer badge when film has no playable sources (empty servers or trailer-only items)
        val emptyUpcomingDetail = NguonCMovieDetail(
            name = "Phim Sắp Chiếu",
            slug = "phim-sap-chieu",
            totalEpisodes = 16,
            currentEpisode = "Trailer",
            episodes = emptyList(),
        )
        assertEquals(
            listOf("Trailer"),
            NguonCParser.computePosterBadgesFromDetail(emptyUpcomingDetail, "films/danh-sach/phim-bo").map { it.displayText },
        )

        val trailerOnlyDetail = NguonCMovieDetail(
            name = "Phim Chỉ Có Trailer",
            slug = "phim-chi-co-trailer",
            totalEpisodes = 1,
            currentEpisode = "Trailer",
            episodes = listOf(
                NguonCEpisodeServer(
                    serverName = "Vietsub #1",
                    items = listOf(
                        NguonCEpisodeItem(name = "Trailer", slug = "tap-trailer", embed = "https://embed1.streamc.xyz/embed.php?hash=tr1")
                    ),
                )
            ),
        )
        assertEquals(
            listOf("Trailer"),
            NguonCParser.computePosterBadgesFromDetail(trailerOnlyDetail, "films/danh-sach/phim-le").map { it.displayText },
        )
        assertEquals(
            listOf("Trailer"),
            NguonCParser.computePosterBadgesFromListItem("Vietsub", "Trailer", isSeries = true).map { it.displayText },
        )
        assertEquals(
            listOf("Phụ đề 7"),
            NguonCParser.computePosterBadgesFromListItem("Vietsub", "Tập 07", isSeries = true).map { it.displayText },
        )
        assertEquals(
            listOf("Phụ đề 1"),
            NguonCParser.computePosterBadgesFromListItem("Vietsub", "Tập 01", isSeries = true).map { it.displayText },
        )
        assertEquals(
            listOf("Trailer"),
            NguonCParser.computePosterBadgesFromListItem("Vietsub", "Tập 0", isSeries = true).map { it.displayText },
        )
        assertEquals(
            listOf("Trailer"),
            NguonCParser.computePosterBadgesFromListItem("Vietsub", "Tập 0/12", isSeries = true).map { it.displayText },
        )
        assertEquals(
            listOf("Trailer"),
            NguonCParser.computePosterBadgesFromListItem("Vietsub", "Tập 00", isSeries = true).map { it.displayText },
        )

        // 5. Top-right safe viewport & crisp HD upscaling math (including tall 9:16 posters like 338x600 / 369x600)
        val safeBox = LocalHlsProxy.computeTopRightSafeViewport(336, 504)
        assertTrue("Left/Right centerCrop inset must be > 8px on 336x504 poster (got ${safeBox.left})", safeBox.left > 8f)
        assertEquals(336f - safeBox.left, safeBox.right, 0.01f)
        assertTrue("Top/Bottom centerCrop inset must protect 2:3 poster on 0.69 card (got ${safeBox.top})", safeBox.top > 0f)
        assertEquals(504f - safeBox.top, safeBox.bottom, 0.01f)

        val tallSafeBox = LocalHlsProxy.computeTopRightSafeViewport(720, 1278)
        // On a 0.67 centerCrop card, 720x1278 crops (1278 - 720/0.67)/2 = 101.7px from top
        val actualCardCropY = (1278f - 720f / 0.67f) * 0.5f
        val tallMetrics = LocalHlsProxy.computeBadgeLayoutMetrics(720, 1278)
        assertTrue(
            "Tall poster safeBox.top (${tallSafeBox.top}) + marginTop (${tallMetrics.marginTop}) must stay well below 0.67 card crop ($actualCardCropY)",
            tallSafeBox.top + tallMetrics.marginTop >= actualCardCropY + 20f,
        )

        assertEquals(720 to 1080, LocalHlsProxy.computeCrispCanvasDimensions(300, 450))
        assertEquals(720 to 1080, LocalHlsProxy.computeCrispCanvasDimensions(336, 504))
        assertEquals(720 to 1080, LocalHlsProxy.computeCrispCanvasDimensions(720, 1080))
        assertEquals(1080 to 1620, LocalHlsProxy.computeCrispCanvasDimensions(1200, 1800))

        // Verify 1.5x badge scaling metrics while preserving crisp layout bounds
        assertEquals(1.5f, LocalHlsProxy.BADGE_SIZE_SCALE, 0.001f)
        val baseMetrics = LocalHlsProxy.computeBadgeLayoutMetrics(720, 1080, badgeSizeMultiplier = 1.0f)
        val scaledMetrics = LocalHlsProxy.computeBadgeLayoutMetrics(720, 1080)
        assertEquals(baseMetrics.baseTextSize * 1.5f, scaledMetrics.baseTextSize, 0.05f)
        assertEquals(kotlin.math.round(baseMetrics.pillHeight * 1.5f), scaledMetrics.pillHeight, 1.5f)
        assertEquals(kotlin.math.round(baseMetrics.padX * 1.5f), scaledMetrics.padX, 1.5f)
        assertTrue(
            "3 stacked 1.5x badges must fit cleanly in the upper half of a 720x1080 poster",
            scaledMetrics.marginTop + scaledMetrics.pillHeight * 3f + scaledMetrics.gapY * 2f < 1080f * 0.45f,
        )

        // 6. Gap + SP episode max calculation
        val gapDetail = NguonCMovieDetail(
            name = "Gap",
            slug = "gap",
            totalEpisodes = 30,
            currentEpisode = "Tập 28",
            episodes = listOf(
                NguonCEpisodeServer(
                    "Vietsub #1",
                    listOf(
                        NguonCEpisodeItem(name = "1", slug = "tap-1", embed = "https://e1.streamc.xyz/embed.php?hash=a"),
                        NguonCEpisodeItem(name = "28", slug = "tap-28", embed = "https://e1.streamc.xyz/embed.php?hash=b"),
                        NguonCEpisodeItem(name = "SP 3", slug = "sp-3", embed = "https://e1.streamc.xyz/embed.php?hash=c"),
                    ),
                ),
            ),
        )
        assertEquals(
            listOf("Phụ đề 28"),
            NguonCParser.computePosterBadgesFromDetail(gapDetail, "films/danh-sach/phim-bo").map { it.displayText },
        )

        // 7. Live end-to-end /poster proxy check
        val liveProvider = createLiveProvider()
        val liveDetail = liveProvider.api.getFilmDetail("cau-lac-bo-bao-thu")?.movie
        assertNotNull("cau-lac-bo-bao-thu must exist on live API", liveDetail)
        val rawThumb = NguonCParser.resolveVerticalPoster(
            liveDetail!!.thumbUrl,
            liveDetail.thumbUrlWebp,
            liveDetail.posterUrl,
            liveDetail.posterUrlWebp,
        )
        assertNotNull(rawThumb)
        val proxyPosterUrl = LocalHlsProxy.buildPosterUrl(
            slug = "cau-lac-bo-bao-thu",
            rawPosterUrl = rawThumb!!,
            fallbackLanguage = liveDetail.language,
            fallbackCurrentEpisode = liveDetail.currentEpisode,
            isSeriesHint = true,
            catalogPath = "films/danh-sach/phim-bo",
        )
        assertTrue("Poster URL must include cache-busting v12 version param", proxyPosterUrl.contains("v=v12&"))
        okHttpClient.newCall(Request.Builder().url(proxyPosterUrl).get().build()).execute().use { resp ->
            assertEquals(200, resp.code)
            val bodyBytes = resp.body.bytes()
            assertTrue("Proxied poster must contain valid image bytes", bodyBytes.size > 1024)
            val rawBadgeHdr = resp.header("X-NguonC-Badges").orEmpty()
            val decodedBadges = rawBadgeHdr.split('|')
                .filter { it.isNotBlank() }
                .map { java.net.URLDecoder.decode(it, "UTF-8") }
            assertEquals(listOf("Thuyết minh 17", "Phụ đề 12"), decodedBadges)
        }
    }
    @Test
    fun `test rapid HLS seeking Broken pipe resistance Range 206 and uncaught exception safety`() = runBlocking {
        // Build a synthetic 1.5 MB valid MPEG-TS segment (8,192 x 188-byte packets starting with 0x47)
        val packetCount = 8192
        val tsPayload = ByteArray(packetCount * 188) { idx ->
            if (idx % 188 == 0) 0x47.toByte() else (idx and 0xFF).toByte()
        }

        // Start a local mock StreamC CDN serving .png MPEG-TS segments with Range support
        val upstreamServer = java.net.ServerSocket(0, 64, java.net.InetAddress.getByName("127.0.0.1"))
        val upstreamPort = upstreamServer.localPort
        val upstreamThread = Thread({
            while (!upstreamServer.isClosed) {
                val sock = try {
                    upstreamServer.accept()
                } catch (_: Throwable) {
                    break
                }
                Thread({
                    try {
                        sock.use { s ->
                            val reader = s.getInputStream().bufferedReader(StandardCharsets.US_ASCII)
                            val reqLine = reader.readLine() ?: return@use
                            var rangeHeader: String? = null
                            while (true) {
                                val h = reader.readLine() ?: break
                                if (h.isEmpty()) break
                                if (h.startsWith("Range:", ignoreCase = true)) {
                                    rangeHeader = h.substringAfter(':').trim()
                                }
                            }
                            val out = s.getOutputStream()
                            if (reqLine.contains("/variant.m3u8")) {
                                val body = """
                                    #EXTM3U
                                    #EXT-X-VERSION:3
                                    #EXT-X-TARGETDURATION:4
                                    #EXT-X-PLAYLIST-TYPE:VOD
                                    ${(0 until 30).joinToString("\n") { "#EXTINF:4.0,\nhttp://127.0.0.1:$upstreamPort/seg_$it.png" }}
                                    #EXT-X-ENDLIST
                                """.trimIndent().toByteArray(StandardCharsets.UTF_8)
                                val hdr = "HTTP/1.1 200 OK\r\nContent-Type: application/vnd.apple.mpegurl\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                                out.write(hdr.toByteArray(StandardCharsets.US_ASCII))
                                out.write(body)
                                out.flush()
                            } else if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
                                val spec = rangeHeader.removePrefix("bytes=")
                                val start = spec.substringBefore('-').toIntOrNull() ?: 0
                                val end = spec.substringAfter('-', "").toIntOrNull()?.coerceAtMost(tsPayload.lastIndex) ?: tsPayload.lastIndex
                                val sliceLen = (end - start + 1).coerceAtLeast(0)
                                val hdr = "HTTP/1.1 206 Partial Content\r\n" +
                                    "Content-Type: image/png\r\n" +
                                    "Accept-Ranges: bytes\r\n" +
                                    "Content-Range: bytes $start-$end/${tsPayload.size}\r\n" +
                                    "Content-Length: $sliceLen\r\n" +
                                    "Connection: close\r\n\r\n"
                                out.write(hdr.toByteArray(StandardCharsets.US_ASCII))
                                out.write(tsPayload, start, sliceLen)
                                out.flush()
                            } else {
                                val hdr = "HTTP/1.1 200 OK\r\n" +
                                    "Content-Type: image/png\r\n" +
                                    "Content-Length: ${tsPayload.size}\r\n" +
                                    "Connection: close\r\n\r\n"
                                out.write(hdr.toByteArray(StandardCharsets.US_ASCII))
                                // Stream in chunks with tiny pauses so mid-stream client aborts hit active socket writes
                                var off = 0
                                while (off < tsPayload.size) {
                                    val len = minOf(16 * 1024, tsPayload.size - off)
                                    out.write(tsPayload, off, len)
                                    out.flush()
                                    off += len
                                    Thread.sleep(2)
                                }
                            }
                        }
                    } catch (_: Throwable) {
                    }
                }, "mock-streamc-cdn").apply { isDaemon = true; start() }
            }
        }, "mock-streamc-accept").apply { isDaemon = true; start() }

        val uncaughtErrors = Collections.synchronizedList(mutableListOf<Throwable>())
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            if (t.name.startsWith("nguonc-hls")) {
                uncaughtErrors.add(e)
            }
            previousHandler?.uncaughtException(t, e)
        }

        try {
            val masterM3u8 = """
                #EXTM3U
                #EXT-X-STREAM-INF:BANDWIDTH=3500000,RESOLUTION=1920x1080
                http://127.0.0.1:$upstreamPort/variant.m3u8
            """.trimIndent()

            val masterProxyUrl = LocalHlsProxy.registerPlaylist(
                rawM3u8 = masterM3u8,
                basePlaylistUrl = "http://127.0.0.1:$upstreamPort/master.m3u8",
                referer = "http://127.0.0.1:$upstreamPort/",
                userAgent = NguonCApi.USER_AGENT,
            )

            // 1. Fetch master playlist -> follow rewritten variant sub-playlist
            val rewrittenMaster = okHttpClient.newCall(Request.Builder().url(masterProxyUrl).get().build()).execute().use {
                assertEquals(200, it.code)
                it.body.string()
            }
            val subPlaylistUrl = rewrittenMaster.lineSequence().first { it.startsWith("http://127.0.0.1:") }
            val rewrittenMedia = okHttpClient.newCall(Request.Builder().url(subPlaylistUrl).get().build()).execute().use {
                assertEquals(200, it.code)
                it.body.string()
            }
            val segmentUrls = rewrittenMedia.lineSequence().filter { it.startsWith("http://127.0.0.1:") }.toList()
            assertEquals(30, segmentUrls.size)

            // 2. Simulate 24 rapid seeks: open raw TCP sockets to segments, read 4 KB, and abruptly close/RST mid-stream!
            val proxyUri = URI.create(segmentUrls.first())
            (0 until 24).map { idx ->
                async(kotlinx.coroutines.Dispatchers.IO) {
                    val segUri = URI.create(segmentUrls[idx % segmentUrls.size])
                    java.net.Socket("127.0.0.1", proxyUri.port).use { rawSock ->
                        if (idx % 2 == 0) {
                            // Force TCP RST on close -> triggers Broken pipe / Connection reset on proxy writer
                            rawSock.setSoLinger(true, 0)
                        }
                        val req = "GET ${segUri.rawPath} HTTP/1.1\r\nHost: 127.0.0.1:${proxyUri.port}\r\n\r\n"
                        rawSock.getOutputStream().write(req.toByteArray(StandardCharsets.US_ASCII))
                        rawSock.getOutputStream().flush()
                        val smallBuf = ByteArray(4096)
                        rawSock.getInputStream().read(smallBuf)
                    }
                }
            }.awaitAll()

            // Give proxy worker threads time to hit Broken pipe on their next write
            delay(250)
            assertTrue(
                "Zero uncaught exceptions may escape nguonc-hls-proxy threads (got $uncaughtErrors)",
                uncaughtErrors.isEmpty(),
            )

            // 3. Verify HTTP Range (206 Partial Content) seek request immediately after rapid aborts
            val rangeReq = Request.Builder()
                .url(segmentUrls[25])
                .header("Range", "bytes=1880-3759")
                .get()
                .build()
            okHttpClient.newCall(rangeReq).execute().use { resp ->
                assertEquals(206, resp.code)
                assertEquals("video/mp2t", resp.header("Content-Type"))
                assertEquals("bytes 1880-3759/${tsPayload.size}", resp.header("Content-Range"))
                val slice = resp.body.bytes()
                assertEquals(1880, slice.size)
                assertEquals("Range-aligned MPEG-TS sync byte must be 0x47", 0x47.toByte(), slice[0])
                assertEquals("Next packet MPEG-TS sync byte must be 0x47", 0x47.toByte(), slice[188])
            }

            // 4. Verify full segment playback after seeking still succeeds with 200 OK & video/mp2t
            okHttpClient.newCall(Request.Builder().url(segmentUrls.last()).get().build()).execute().use { resp ->
                assertEquals(200, resp.code)
                assertEquals("video/mp2t", resp.header("Content-Type"))
                val full = resp.body.bytes()
                assertEquals(tsPayload.size, full.size)
                assertEquals(0x47.toByte(), full[0])
            }
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previousHandler)
            runCatching { upstreamServer.close() }
            upstreamThread.join(500)
        }
    }

    @Test
    fun `test detail page title deduplication pure plot movie vs series type and genre-only tags`() = runBlocking {
        val provider = createLiveProvider()

        // 1. Title formatting: "Tên phim - Tên gốc", deduplicated when identical
        assertEquals(
            "Nghỉ Hè Sợ Nghỉ Hưu - Zero Meets Hero",
            NguonCParser.formatDetailTitle("Nghỉ Hè Sợ Nghỉ Hưu", "Zero Meets Hero"),
        )
        assertEquals(
            "Interstellar",
            NguonCParser.formatDetailTitle("Interstellar", "Interstellar"),
        )
        assertEquals(
            "Interstellar",
            NguonCParser.formatDetailTitle("  Interstellar ", "interstellar"),
        )
        assertEquals(
            "Phim Việt",
            NguonCParser.formatDetailTitle("Phim Việt", "   "),
        )
        assertEquals(
            "Only Original",
            NguonCParser.formatDetailTitle(null, "Only Original"),
        )

        // 2. Live verification on https://phim.nguonc.com/api/film/nghi-he-so-nghi-huu
        // (NguonC API returns Định dạng = Phim lẻ, total_episodes = 1, current_episode = FULL, but tmdb.type = "tv")
        val liveLoad = provider.load("https://phim.nguonc.com/api/film/nghi-he-so-nghi-huu")
        assertNotNull("nghi-he-so-nghi-huu must load from live API", liveLoad)
        assertTrue(
            "nghi-he-so-nghi-huu must be MovieLoadResponse (Phim lẻ), got ${liveLoad!!::class.simpleName}",
            liveLoad is MovieLoadResponse,
        )
        val nghiHeMovie = liveLoad as MovieLoadResponse
        assertEquals(TvType.Movie, nghiHeMovie.type)
        assertEquals("Nghỉ Hè Sợ Nghỉ Hưu - Zero Meets Hero", nghiHeMovie.name)
        assertEquals(118, nghiHeMovie.duration)
        assertEquals(listOf("Tâm Lý", "Tình Cảm"), nghiHeMovie.tags)
        assertNotNull(nghiHeMovie.plot)
        assertTrue(nghiHeMovie.plot!!.startsWith("Trí Bình, một chàng trai Gen Z"))
        assertFalse("Plot must not contain Tên gốc metadata", nghiHeMovie.plot!!.contains("Tên gốc:"))
        assertFalse("Plot must not contain Trạng thái metadata", nghiHeMovie.plot!!.contains("Trạng thái:"))
        assertFalse("Plot must not contain Thời lượng metadata", nghiHeMovie.plot!!.contains("Thời lượng:"))
        assertFalse("Plot must not contain Quốc gia metadata", nghiHeMovie.plot!!.contains("Quốc gia:"))
        assertFalse("Plot must not contain Đạo diễn metadata", nghiHeMovie.plot!!.contains("Đạo diễn:"))

        val searchHits = provider.search("Nghỉ Hè Sợ Nghỉ Hưu")
        val matchingSearchHit = searchHits.firstOrNull { it.url.endsWith("/nghi-he-so-nghi-huu") }
        assertNotNull(matchingSearchHit)
        assertEquals(TvType.Movie, matchingSearchHit!!.type)

        // 3. Synthetic unit verification for identical title, HTML plot, and strict genre-only tags
        val sameTitleMovieJson = """
            {
              "status": "success",
              "movie": {
                "name": "Avatar",
                "original_name": "avatar",
                "slug": "avatar",
                "year": 2009,
                "description": "<p>Một cựu lính thủy đánh bộ đến hành tinh Pandora.</p>",
                "total_episodes": 1,
                "current_episode": "FULL",
                "time": "162 phút",
                "quality": "FHD",
                "language": "Vietsub + Thuyết Minh",
                "director": "James Cameron",
                "casts": "Sam Worthington, Zoe Saldana",
                "tmdb": { "id": 19995, "type": "tv" },
                "category": {
                  "1": { "group": { "name": "Định dạng" }, "list": [{ "name": "Phim lẻ" }] },
                  "2": {
                    "group": { "name": "Thể loại" },
                    "list": [
                      { "name": "Hành Động" },
                      { "name": "Viễn Tưởng" },
                      { "name": "FHD" },
                      { "name": "Vietsub" },
                      { "name": "Phim lẻ" }
                    ]
                  },
                  "3": { "group": { "name": "Quốc gia" }, "list": [{ "name": "Âu Mỹ" }] }
                },
                "episodes": [
                  {
                    "server_name": "Vietsub #1",
                    "items": [{ "name": "FULL", "slug": "full", "embed": "https://embed1.streamc.xyz/embed.php?hash=av1" }]
                  }
                ]
              }
            }
        """.trimIndent()

        val parsedSameTitle = NguonCParser.parseDetailResponse(sameTitleMovieJson)!!.movie!!
        val sameTitleLoad = with(NguonCParser) { provider.toLoadResponse(parsedSameTitle) }
        assertTrue(sameTitleLoad is MovieLoadResponse)
        assertEquals("Avatar", sameTitleLoad!!.name)
        assertEquals("Một cựu lính thủy đánh bộ đến hành tinh Pandora.", sameTitleLoad.plot)
        assertEquals(listOf("Hành Động", "Viễn Tưởng"), sameTitleLoad.tags)
    }

    @Test
    fun `test TMDB cast avatars roles score selectable server seasons and unified episode names`() = runBlocking {
        val provider = createLiveProvider()

        // 1. Server display name normalization: rename Vietsub -> Phụ Đề, strip #1/#2/noise, preserve platform suffixes
        assertEquals("Phụ Đề", NguonCParser.normalizeServerDisplayName("Vietsub #1"))
        assertEquals("Phụ Đề", NguonCParser.normalizeServerDisplayName("Vietsub #2"))
        assertEquals("Phụ Đề", NguonCParser.normalizeServerDisplayName("Viet sub #1"))
        assertEquals("Phụ Đề", NguonCParser.normalizeServerDisplayName("Phụ đề #1"))
        assertEquals("Phụ Đề (Netflix)", NguonCParser.normalizeServerDisplayName("Vietsub (Netflix) #1"))
        assertEquals("Phụ Đề - FPTPlay", NguonCParser.normalizeServerDisplayName("Vietsub - FPTPlay #1"))
        assertEquals("Thuyết Minh", NguonCParser.normalizeServerDisplayName("Thuyết minh #1"))
        assertEquals("Lồng Tiếng", NguonCParser.normalizeServerDisplayName("Lồng Tiếng #1"))
        assertEquals("Lồng Tiếng (FPTPlay)", NguonCParser.normalizeServerDisplayName("Lồng Tiếng (FPTPlay)"))
        assertEquals("Lồng Tiếng (VieON)", NguonCParser.normalizeServerDisplayName("Lồng Tiếng (VieON)"))
        assertEquals("Lồng Tiếng (FPTPlay)", NguonCParser.normalizeServerDisplayName("Lồng tiếng #1 (FPTPlay)"))
        assertEquals("Lồng Tiếng (VieON)", NguonCParser.normalizeServerDisplayName("Lồng Tiếng (VieON) #2"))
        assertEquals("Thuyết Minh (TV360)", NguonCParser.normalizeServerDisplayName("Thuyết minh (TV360) #1"))
        assertEquals("Lồng Tiếng - FPTPlay", NguonCParser.normalizeServerDisplayName("Lồng tiếng - FPTPlay #1"))
        assertEquals("Phụ Đề", NguonCParser.normalizeServerDisplayName("SV1 - Vietsub 01"))

        // 2. Unified episode normalization across messy server formats -> single standard
        val epVariantsForOne = listOf(
            "1" to "tap-1",
            "01" to "tap-01",
            "001" to "tap-001",
            "Tập 1" to "tap-1",
            "Tập 01" to "tap-01",
            "Tap 01" to "tap-1",
            "EP 01" to "ep-1",
            "Episode 01" to "episode-1",
            "1 End" to "tap-1-end",
            "Tập 01 (Cuối)" to "tap-1-cuoi",
        )
        for ((rawName, rawSlug) in epVariantsForOne) {
            val spec = NguonCParser.normalizeEpisodeSpec(rawName, rawSlug)
            assertEquals("Failed episodeNumber for '$rawName'", 1, spec.episodeNumber)
            assertNull("Standard numbered episode '$rawName' must have null cloudstreamName to render native 'Tập 1'", spec.cloudstreamName)
            assertEquals("Tập 1", spec.canonicalLabel)
        }
        assertEquals("Full", NguonCParser.normalizeEpisodeSpec("FULL", "full").cloudstreamName)
        assertEquals("Full", NguonCParser.normalizeEpisodeSpec("Tập Full", "tap-full").cloudstreamName)
        assertEquals("OVA 1", NguonCParser.normalizeEpisodeSpec("OVA 01", "tap-ova-1").cloudstreamName)
        assertEquals("Đặc biệt 2", NguonCParser.normalizeEpisodeSpec("SP 02", "sp-2").cloudstreamName)
        assertEquals("Tập 1.5", NguonCParser.normalizeEpisodeSpec("01.5", "tap-1-5").cloudstreamName)

        // 3. Unmerged servers as selectable seasons (including duplicate Vietsub #1 & Vietsub #2 + FPTPlay & VieON)
        val unmergedDetail = NguonCMovieDetail(
            name = "Phim Đa Máy Chủ",
            slug = "phim-da-may-chu",
            totalEpisodes = 12,
            currentEpisode = "Tập 2",
            episodes = listOf(
                NguonCEpisodeServer(
                    serverName = "Vietsub #1",
                    items = listOf(
                        NguonCEpisodeItem(name = "01", slug = "tap-01", embed = "https://embed1.streamc.xyz/embed.php?hash=v11"),
                        NguonCEpisodeItem(name = "02", slug = "tap-02", embed = "https://embed1.streamc.xyz/embed.php?hash=v12"),
                    ),
                ),
                NguonCEpisodeServer(
                    serverName = "Vietsub #2",
                    items = listOf(
                        NguonCEpisodeItem(name = "Tập 1", slug = "tap-1", embed = "https://embed2.streamc.xyz/embed.php?hash=v21"),
                    ),
                ),
                NguonCEpisodeServer(
                    serverName = "Thuyết minh #1",
                    items = listOf(
                        NguonCEpisodeItem(name = "1", slug = "tap-1", embed = "https://embed3.streamc.xyz/embed.php?hash=tm1"),
                        NguonCEpisodeItem(name = "2 End", slug = "tap-2", embed = "https://embed3.streamc.xyz/embed.php?hash=tm2"),
                    ),
                ),
                NguonCEpisodeServer(
                    serverName = "Lồng Tiếng (FPTPlay)",
                    items = listOf(
                        NguonCEpisodeItem(name = "Tap 01", slug = "tap-1", embed = "https://embed4.streamc.xyz/embed.php?hash=fpt1"),
                    ),
                ),
                NguonCEpisodeServer(
                    serverName = "Lồng Tiếng (VieON)",
                    items = listOf(
                        NguonCEpisodeItem(name = "Episode 1", slug = "tap-1", embed = "https://embed5.streamc.xyz/embed.php?hash=vie1"),
                    ),
                ),
            ),
        )
        val unmergedLoad = with(NguonCParser) { provider.toLoadResponse(unmergedDetail) } as TvSeriesLoadResponse
        assertEquals(
            listOf(
                1 to "Lồng Tiếng (FPTPlay)",
                2 to "Lồng Tiếng (VieON)",
                3 to "Thuyết Minh",
                4 to "Phụ Đề",
                5 to "Phụ Đề",
            ),
            unmergedLoad.seasonNames!!.map { it.season to it.name },
        )
        assertEquals(7, unmergedLoad.episodes.size)
        assertTrue("All standard episodes across all 5 servers must use unified null name + integer episode", unmergedLoad.episodes.all { it.name == null && it.episode in 1..2 })

        // 4. Multi-server Phim lẻ keeps TvType.Movie ("Loại nội dung: Phim lẻ") while exposing selectable server tabs
        val multiServerSingleMovie = NguonCMovieDetail(
            name = "Phim Lẻ Nhiều Máy Chủ",
            originalName = "Multi Server Movie",
            slug = "phim-le-nhieu-may-chu",
            totalEpisodes = 1,
            currentEpisode = "FULL",
            episodes = listOf(
                NguonCEpisodeServer(
                    serverName = "Vietsub #1",
                    items = listOf(NguonCEpisodeItem(name = "FULL", slug = "full", embed = "https://embed1.streamc.xyz/embed.php?hash=ms1")),
                ),
                NguonCEpisodeServer(
                    serverName = "Lồng Tiếng (FPTPlay)",
                    items = listOf(NguonCEpisodeItem(name = "Tập Full", slug = "tap-full", embed = "https://embed2.streamc.xyz/embed.php?hash=ms2")),
                ),
            ),
        )
        val multiMovieResp = with(NguonCParser) { provider.toLoadResponse(multiServerSingleMovie) }
        assertTrue(multiMovieResp is TvSeriesLoadResponse)
        assertEquals("Multi-server movie must still report TvType.Movie (Phim lẻ)", TvType.Movie, multiMovieResp!!.type)
        assertEquals(
            listOf("Lồng Tiếng (FPTPlay)", "Phụ Đề"),
            (multiMovieResp as TvSeriesLoadResponse).seasonNames!!.map { it.name },
        )

        // 5. Live TMDB Cast (Vietnamese name + Role + Circular Avatar URL) & Movie Rating verification
        // 5a. Tân Liêu Trai: Trương Miểu Di (Xi Yue) & Thường Hoa Sâm (Xia Feixue) + score > 0
        val tanLieuTrai = provider.load("https://phim.nguonc.com/phim/tan-lieu-trai") as TvSeriesLoadResponse
        assertNotNull("tan-lieu-trai must have rating score from TMDB", tanLieuTrai.score)
        assertTrue("tan-lieu-trai score must be > 0", tanLieuTrai.score!!.toDouble(10) > 0.0)
        val tltActors = tanLieuTrai.actors.orEmpty()
        assertTrue("tan-lieu-trai must have actors", tltActors.size >= 2)
        assertTrue(
            "First actor must have non-blank image so Cloudstream enables circular ActorAdaptor UI",
            !tltActors.first().actor.image.isNullOrBlank(),
        )
        val truongMieuDi = tltActors.firstOrNull { it.actor.name == "Trương Miểu Di" }
        assertNotNull("Expected localized Vietnamese actor 'Trương Miểu Di' (got ${tltActors.map { it.actor.name }})", truongMieuDi)
        assertEquals("Xi Yue", truongMieuDi!!.roleString)
        assertTrue(truongMieuDi.actor.image!!.startsWith("https://image.tmdb.org/t/p/"))
        val thuongHoaSam = tltActors.firstOrNull { it.actor.name == "Thường Hoa Sâm" }
        assertNotNull("Expected localized Vietnamese actor 'Thường Hoa Sâm'", thuongHoaSam)
        assertEquals("Xia Feixue", thuongHoaSam!!.roleString)
        assertTrue(thuongHoaSam.actor.image!!.startsWith("https://image.tmdb.org/t/p/"))

        // 5b. Sân Nhà Có Em: Korean Hangul auto-upgraded to Romanized Latin names + character roles + avatars
        val sanNha = provider.load("https://phim.nguonc.com/phim/san-nha-co-em") as TvSeriesLoadResponse
        val sanNhaActors = sanNha.actors.orEmpty()
        assertTrue(sanNhaActors.isNotEmpty())
        val hanHyoJoo = sanNhaActors.firstOrNull { it.actor.name.equals("Han Hyo-joo", ignoreCase = true) }
        assertNotNull("Korean Hangul actor name must upgrade to Romanized 'Han Hyo-joo' (got ${sanNhaActors.map { it.actor.name }})", hanHyoJoo)
        assertEquals("Seo Hee-seung", hanHyoJoo!!.roleString)
        assertTrue(hanHyoJoo.actor.image!!.startsWith("https://image.tmdb.org/t/p/"))

        // 5c. Nghỉ Hè Sợ Nghỉ Hưu (mis-tagged tmdb.type="tv" resolved as TMDB movie 1635423): Vietnamese cast + roles + avatars
        val nghiHe = provider.load("https://phim.nguonc.com/api/film/nghi-he-so-nghi-huu") as MovieLoadResponse
        val nghiHeActors = nghiHe.actors.orEmpty()
        assertTrue(nghiHeActors.size >= 3)
        assertTrue(!nghiHeActors.first().actor.image.isNullOrBlank())
        val huynhLap = nghiHeActors.firstOrNull { it.actor.name == "Huỳnh Lập" }
        assertNotNull("nghi-he-so-nghi-huu must include Huỳnh Lập from TMDB movie/1635423", huynhLap)
        assertEquals("Hoàng Quân", huynhLap!!.roleString)

        // 5d. Conan Người Hùng Barbarian: TMDB Movie rating + contentRating (US R -> T18) + cast (Jason Momoa -> Conan)
        val conan = provider.load("https://phim.nguonc.com/phim/conan-nguoi-hung-barbarian") as MovieLoadResponse
        assertNotNull("Conan must have rating score", conan.score)
        assertTrue("Conan score out of 10 must be > 4.0", conan.score!!.toDouble(10) > 4.0)
        assertEquals("Conan contentRating (US R) must map to T18", "T18", conan.contentRating)
        val jason = conan.actors.orEmpty().firstOrNull { it.actor.name.equals("Jason Momoa", ignoreCase = true) }
        assertNotNull(jason)
        assertEquals("Conan", jason!!.roleString)
        assertTrue(jason.actor.image!!.startsWith("https://image.tmdb.org/t/p/"))
    }

    @Test
    fun `test age content rating duration normalization and per-episode thumbnail synopsis score airDate`() = runBlocking {
        val provider = createLiveProvider()

        // 1. Age / Content Rating normalization across Vietnam & international certification codes
        assertEquals("P", NguonCParser.normalizeAgeRatingLabel("P"))
        assertEquals("P", NguonCParser.normalizeAgeRatingLabel("G"))
        assertEquals("P", NguonCParser.normalizeAgeRatingLabel("TV-G"))
        assertEquals("P", NguonCParser.normalizeAgeRatingLabel("ALL"))
        assertEquals("K", NguonCParser.normalizeAgeRatingLabel("K"))
        assertEquals("K", NguonCParser.normalizeAgeRatingLabel("PG"))
        assertEquals("K", NguonCParser.normalizeAgeRatingLabel("TV-PG"))
        assertEquals("K", NguonCParser.normalizeAgeRatingLabel("TV-Y7"))
        assertEquals("T13", NguonCParser.normalizeAgeRatingLabel("T13"))
        assertEquals("T13", NguonCParser.normalizeAgeRatingLabel("C13"))
        assertEquals("T13", NguonCParser.normalizeAgeRatingLabel("PG-13"))
        assertEquals("T13", NguonCParser.normalizeAgeRatingLabel("TV-14"))
        assertEquals("T13", NguonCParser.normalizeAgeRatingLabel("12A"))
        assertEquals("T16", NguonCParser.normalizeAgeRatingLabel("T16"))
        assertEquals("T16", NguonCParser.normalizeAgeRatingLabel("15"))
        assertEquals("T16", NguonCParser.normalizeAgeRatingLabel("MA 15+"))
        assertEquals("T16", NguonCParser.normalizeAgeRatingLabel("NC16"))
        assertEquals("T16", NguonCParser.normalizeAgeRatingLabel("น 15+"))
        assertEquals("T18", NguonCParser.normalizeAgeRatingLabel("T18"))
        assertEquals("T18", NguonCParser.normalizeAgeRatingLabel("C18"))
        assertEquals("T18", NguonCParser.normalizeAgeRatingLabel("R"))
        assertEquals("T18", NguonCParser.normalizeAgeRatingLabel("TV-MA"))
        assertEquals("T18", NguonCParser.normalizeAgeRatingLabel("M18"))
        assertEquals("T18", NguonCParser.normalizeAgeRatingLabel("19"))
        assertNull(NguonCParser.normalizeAgeRatingLabel("NR"))
        assertNull(NguonCParser.normalizeAgeRatingLabel("Unrated"))

        // 2. Duration normalization across all Nguồn C formats & TMDB fallback
        assertEquals(118, NguonCParser.parseDurationMinutes("118"))
        assertEquals(113, NguonCParser.parseDurationMinutes("113 phút"))
        assertEquals(67, NguonCParser.parseDurationMinutes("67 phút/tập"))
        assertEquals(45, NguonCParser.parseDurationMinutes("45p/tập"))
        assertEquals(90, NguonCParser.parseDurationMinutes("90 mins"))
        assertEquals(90, NguonCParser.parseDurationMinutes("90'"))
        assertEquals(48, NguonCParser.parseDurationMinutes("45 - 50 phút/tập"))
        assertEquals(105, NguonCParser.parseDurationMinutes("1 giờ 45 phút"))
        assertEquals(90, NguonCParser.parseDurationMinutes("1h30p"))
        assertEquals(90, NguonCParser.parseDurationMinutes("1g30p"))
        assertEquals(105, NguonCParser.parseDurationMinutes("1h45"))
        assertEquals(90, NguonCParser.parseDurationMinutes("1.5 giờ"))
        assertEquals(90, NguonCParser.parseDurationMinutes("1,5 tiếng"))
        assertEquals(120, NguonCParser.parseDurationMinutes("2 tiếng"))
        assertEquals(118, NguonCParser.parseDurationMinutes("01:58:00"))
        assertEquals(90, NguonCParser.parseDurationMinutes("5400 giây"))
        assertEquals(90, NguonCParser.parseDurationMinutes("5400s"))
        assertNull(NguonCParser.parseDurationMinutes("0 phút"))
        assertNull(NguonCParser.parseDurationMinutes("Đang cập nhật"))
        assertNull(NguonCParser.parseDurationMinutes("?"))
        assertNull("Bogus year in time field must be rejected", NguonCParser.parseDurationMinutes("2026"))

        // TMDB duration fallback & total-season duration correction
        assertEquals(24, NguonCParser.resolveNormalizedDurationMinutes(null, 24, isSeries = true))
        assertEquals(117, NguonCParser.resolveNormalizedDurationMinutes("Đang cập nhật", 117, isSeries = false))
        assertEquals(
            "Series with total season minutes (540) must normalize to per-episode TMDB duration (45)",
            45,
            NguonCParser.resolveNormalizedDurationMinutes("540 phút", 45, isSeries = true),
        )

        // 3. External episode title normalization & fallback rules
        assertNull(NguonCParser.normalizeExternalEpisodeTitle("Tập 1", 1))
        assertNull(NguonCParser.normalizeExternalEpisodeTitle("Tập 01 (Cuối)", 1))
        assertNull(NguonCParser.normalizeExternalEpisodeTitle("Episode 1", 1))
        assertNull(NguonCParser.normalizeExternalEpisodeTitle("Ep. 02", 2))
        assertNull(NguonCParser.normalizeExternalEpisodeTitle("Season 1 Episode 3", 3))
        assertNull(NguonCParser.normalizeExternalEpisodeTitle("S01E04", 4))
        assertNull(NguonCParser.normalizeExternalEpisodeTitle("第1集", 1))
        assertNull(NguonCParser.normalizeExternalEpisodeTitle("第12話", 12))
        assertNull(NguonCParser.normalizeExternalEpisodeTitle("제1화", 1))
        assertNull(NguonCParser.normalizeExternalEpisodeTitle("Capítulo 1", 1))
        assertNull(NguonCParser.normalizeExternalEpisodeTitle("TBA", 1))
        assertEquals("Màn báo hiếu bất đắc dĩ", NguonCParser.normalizeExternalEpisodeTitle("Màn báo hiếu bất đắc dĩ", 1))
        assertEquals("Khởi Đầu Mới", NguonCParser.normalizeExternalEpisodeTitle("Tập 01: Khởi Đầu Mới", 1))
        assertEquals("Pilot", NguonCParser.normalizeExternalEpisodeTitle("Episode 1 - Pilot", 1))
        assertEquals("Khởi đầu", NguonCParser.normalizeExternalEpisodeTitle("1. Khởi đầu", 1))
        assertEquals("24 Giờ Sinh Tử", NguonCParser.normalizeExternalEpisodeTitle("24 Giờ Sinh Tử", 3))
        assertEquals("1 Năm Sau", NguonCParser.normalizeExternalEpisodeTitle("1 Năm Sau", 1))

        val defaultSpec = NguonCParser.normalizeEpisodeSpec("01", "tap-01")
        assertEquals(
            "Màn báo hiếu bất đắc dĩ",
            NguonCParser.resolveEpisodeDisplayName(defaultSpec, "Màn báo hiếu bất đắc dĩ", isSeries = true),
        )
        assertNull(
            "Untitled external 'Episode 1' must leave Episode.name null so Cloudstream renders default 'Tập 1'",
            NguonCParser.resolveEpisodeDisplayName(defaultSpec, "Episode 1", isSeries = true),
        )
        val splitPartSpec = NguonCParser.normalizeEpisodeSpec("Tập 05 Phần 2", "tap-5-phan-2")
        assertEquals(
            "Cuộc Chiến Cuối (Phần 2)",
            NguonCParser.resolveEpisodeDisplayName(splitPartSpec, "Cuộc Chiến Cuối", isSeries = true),
        )
        val fracSpec = NguonCParser.normalizeEpisodeSpec("12.5", "tap-12-5")
        assertEquals(
            "Tập 12.5",
            NguonCParser.resolveEpisodeDisplayName(fracSpec, "Tên Tập 12", isSeries = true),
        )

        // 4. Live per-episode metadata & Vietnamese episode titles on Đám Cưới Đom Đóm
        val damCuoi = provider.load("https://phim.nguonc.com/phim/dam-cuoi-dom-dom") as TvSeriesLoadResponse
        assertEquals("T18", damCuoi.contentRating)
        assertEquals(23, damCuoi.duration)
        assertEquals(listOf("Phụ Đề"), damCuoi.seasonNames!!.map { it.name })
        assertEquals(12, damCuoi.episodes.size)

        val ep1 = damCuoi.episodes.first()
        assertEquals(1, ep1.episode)
        assertEquals("Màn báo hiếu bất đắc dĩ", ep1.name)
        assertEquals("Đảo Thiên Nữ", damCuoi.episodes[1].name)
        assertNotNull("Episode 1 must have 16:9 TMDB still thumbnail", ep1.posterUrl)
        assertTrue(
            "Episode 1 thumbnail must come from TMDB w500 still_path (got ${ep1.posterUrl})",
            ep1.posterUrl!!.startsWith("https://image.tmdb.org/t/p/w500/"),
        )
        assertNotNull("Episode 1 must have Vietnamese synopsis from TMDB", ep1.description)
        assertTrue(
            "Episode 1 Vietnamese synopsis should mention Kirigaya Satoko (got ${ep1.description})",
            ep1.description!!.contains("Satoko", ignoreCase = true),
        )
        assertNotNull("Episode 1 must have TMDB episode rating", ep1.score)
        assertTrue("Episode 1 score must be > 0", ep1.score!!.toDouble(10) > 0.0)
        assertNotNull("Episode 1 must have air date epoch ms", ep1.date)
        assertEquals(NguonCParser.parseIsoDateToEpochMs("2026-10-09"), ep1.date)
        assertEquals(23, ep1.runTime)

        // 5. Live multi-server episode metadata + en-US title fallback (Tân Liêu Trai: vi-VN 'Episode 1' -> en-US "The Beauty's Head (1)")
        val tanLieuTrai = provider.load("https://phim.nguonc.com/phim/tan-lieu-trai") as TvSeriesLoadResponse
        val tltSeasonNames = tanLieuTrai.seasonNames!!.mapNotNull { it.name }
        assertTrue("Server names must use 'Phụ Đề' instead of 'Vietsub' (got $tltSeasonNames)", tltSeasonNames.contains("Phụ Đề"))
        assertFalse("Server names must NEVER contain 'Vietsub' (got $tltSeasonNames)", tltSeasonNames.any { it.contains("Vietsub", ignoreCase = true) })
        val ep1AcrossServers = tanLieuTrai.episodes.filter { it.episode == 1 }
        assertTrue(ep1AcrossServers.size >= 2)
        for (serverEp1 in ep1AcrossServers) {
            assertEquals("The Beauty's Head (1)", serverEp1.name)
            assertNotNull("Every server tab's Episode 1 must have thumbnail", serverEp1.posterUrl)
            assertTrue(serverEp1.posterUrl!!.startsWith("https://image.tmdb.org/t/p/w500/"))
            assertNotNull("Every server tab's Episode 1 must have air date", serverEp1.date)
            assertNotNull("Every server tab's Episode 1 must have episode rating", serverEp1.score)
        }

        // 6. Live untitled-episode series check (Sân Nhà Có Em: external only has generic 'Episode N' -> keeps null for default 'Tập N')
        val sanNha = provider.load("https://phim.nguonc.com/phim/san-nha-co-em") as TvSeriesLoadResponse
        assertTrue(
            "Series with only generic 'Episode N' externally must keep Episode.name == null for default 'Tập N'",
            sanNha.episodes.filter { it.episode != null }.all { it.name == null },
        )

        // 7. Live continuous-season arc offset check (Tokyo Revengers: Santen Sensou-hen 2026 -> TMDB S1 Ep 51 'Break Up')
        val tokyoArc = provider.load("https://phim.nguonc.com/phim/tokyo-revengers-santen-sensou-hen") as TvSeriesLoadResponse
        val tokyoEp1 = tokyoArc.episodes.first { it.episode == 1 }
        assertEquals("Break Up", tokyoEp1.name)
        assertEquals(NguonCParser.parseIsoDateToEpochMs("2026-10-03"), tokyoEp1.date)
    }

    @Test
    fun `test pagination guards relative URLs redirect bootstrap in-flight stream coalescing and lifecycle cleanup`() = runBlocking {
        // 1. Pagination guards: infinite-loop protection on stale current_page & total_items/items_per_page fallback
        assertFalse(
            "Empty items must never indicate hasNext",
            NguonCParser.hasNextPage(NguonCPaginate(currentPage = 1, totalPage = 5), requestedPage = 1, itemCount = 0),
        )
        assertFalse(
            "Buggy backend echoing current_page=1 on requestedPage=3/totalPage=3 must terminate pagination",
            NguonCParser.hasNextPage(NguonCPaginate(currentPage = 1, totalPage = 3), requestedPage = 3, itemCount = 10),
        )
        assertTrue(
            "Fallback totalItems/itemsPerPage (25 items / 10 per page = 3 pages) must enable page 2",
            NguonCParser.hasNextPage(NguonCPaginate(currentPage = 1, totalPage = null, totalItems = 25, itemsPerPage = 10), requestedPage = 1, itemCount = 10),
        )
        assertFalse(
            "Fallback totalItems/itemsPerPage must stop at page 3",
            NguonCParser.hasNextPage(NguonCPaginate(currentPage = 3, totalPage = null, totalItems = 25, itemsPerPage = 10), requestedPage = 3, itemCount = 5),
        )

        // 2. Relative & protocol-relative URL normalization + slug extraction with percent-encoding/spaces
        assertEquals(
            "https://img.nguonc.com/poster.webp",
            NguonCParser.normalizeHttpUrl("//img.nguonc.com/poster.webp"),
        )
        assertEquals(
            "https://phim.nguonc.com/uploads/thumb.jpg",
            NguonCParser.normalizeHttpUrl("/uploads/thumb.jpg"),
        )
        assertNull(NguonCParser.normalizeHttpUrl("null"))
        assertNull(NguonCParser.normalizeHttpUrl("N/A"))
        assertNull(NguonCParser.normalizeHttpUrl("javascript:alert(1)"))
        assertEquals(
            "conan-nguoi-hung",
            NguonCParser.extractSlug("https://phim.nguonc.com/phim/conan%2Dnguoi%2Dhung?ref=home#top"),
        )
        assertEquals(
            "phim-moi",
            NguonCParser.extractSlug("//phim.nguonc.com/api/film/phim-moi/"),
        )

        // 3. Cancellation resilience in NguonCApi: cancelling one caller must not poison cache or drop result for sibling caller
        val apiCallCount = AtomicInteger(0)
        val cancelSafeApi = NguonCApi(
            httpFetcher = { _, _, _ ->
                apiCallCount.incrementAndGet()
                delay(150)
                NguonCApi.HttpResult(
                    200,
                    """{"status":"success","paginate":{"current_page":1,"total_page":1},"items":[{"name":"Conan","slug":"conan"},{"name":"Conan Dup","slug":" CONAN "}]}"""
                )
            }
        )
        val cancelledCaller = async { cancelSafeApi.searchFilms("conan", 1) }
        val survivingCaller = async { cancelSafeApi.searchFilms("conan", 1) }
        delay(30)
        cancelledCaller.cancel()
        val survivedResp = survivingCaller.await()
        assertNotNull(survivedResp)
        assertEquals("Only 1 network request must fire even when first caller cancels", 1, apiCallCount.get())

        // Single-pass case-insensitive trimmed slug deduplication check
        val dummyProvider = NguonCProvider(api = cancelSafeApi)
        val dedupedResults = dummyProvider.search("conan")
        assertEquals("Cached parsed response must be reused with 0 additional HTTP calls", 1, apiCallCount.get())
        assertEquals("API already dedupes; mapper must return items as-is (no client-side slug filtering)", 2, dedupedResults.size)

        // 4. Cross-mirror HTTP redirect on embed.php + concurrent in-flight stream resolution coalescing + duplicate source elimination
        val postCalls = AtomicInteger(0)
        val getCalls = AtomicInteger(0)
        val oldEmbedUrl = "https://embed1.streamc.xyz/embed.php?hash=abcdef0123456789abcdef0123456789"
        val redirectedEmbedUrl = "https://embed18.streamc.xyz/embed.php?hash=abcdef0123456789abcdef0123456789"
        val redirectedPlaylistUrl = "https://embed18.streamc.xyz/hls/master_token.m3u8"
        val sampleM3u8 = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-TARGETDURATION:5
            #EXTINF:5.0,
            seg_0.png
            #EXT-X-ENDLIST
        """.trimIndent()

        val redirectResolver = NguonCResolver(
            customHttpTransport = object : NguonCResolver.HttpTransport {
                override suspend fun get(url: String, headers: Map<String, String>, timeoutSec: Long): NguonCResolver.TransportResponse {
                    getCalls.incrementAndGet()
                    delay(80)
                    return when (url) {
                        // Simulate 302 redirect from embed1 -> embed18
                        oldEmbedUrl -> NguonCResolver.TransportResponse(
                            code = 200,
                            body = """<html><body><script id="stream-bootstrap">{"api":"/embed.php?hash=abcdef0123456789abcdef0123456789"}</script></body></html>""",
                            finalUrl = redirectedEmbedUrl,
                        )
                        redirectedPlaylistUrl -> NguonCResolver.TransportResponse(200, sampleM3u8, redirectedPlaylistUrl)
                        else -> NguonCResolver.TransportResponse(404, "", url)
                    }
                }

                override suspend fun postJson(url: String, jsonBody: String, headers: Map<String, String>, timeoutSec: Long): NguonCResolver.TransportResponse {
                    postCalls.incrementAndGet()
                    delay(80)
                    return when (url) {
                        // Simulate 302 redirect downgrading POST on oldEmbedUrl into HTML response
                        oldEmbedUrl -> NguonCResolver.TransportResponse(200, "<html>Redirected</html>", redirectedEmbedUrl)
                        redirectedEmbedUrl -> NguonCResolver.TransportResponse(
                            code = 200,
                            body = """{"video":"abcdef0123456789abcdef0123456789","preissued":{"playlist":"/hls/master_token.m3u8","playlistFormat":"hls"}}""",
                            finalUrl = redirectedEmbedUrl,
                        )
                        else -> NguonCResolver.TransportResponse(404, "", url)
                    }
                }
            }
        )

        val testProvider = NguonCProvider(api = cancelSafeApi, resolver = redirectResolver)
        val duplicateSourcesPayload = NguonCParser.toJson(
            NguonCLinkPayload(
                movieSlug = "redirect-film",
                quality = "1080p",
                sources = listOf(
                    // Duplicate identical embed URL across two mirrors -> must deduplicate upfront to 1 resolution
                    NguonCServerSource("Vietsub #1", "1", "tap-1", embed = oldEmbedUrl),
                    NguonCServerSource("Lồng Tiếng #1", "1", "tap-1", embed = oldEmbedUrl),
                ),
            )
        )

        // Fire 4 concurrent loadLinks calls simultaneously -> must coalesce in-flight embed resolution!
        val concurrentLinkRuns = (1..4).map {
            async {
                val links = Collections.synchronizedList(mutableListOf<ExtractorLink>())
                val ok = testProvider.loadLinks(duplicateSourcesPayload, false, {}, { links.add(it) })
                ok to links.toList()
            }
        }.awaitAll()

        assertTrue(concurrentLinkRuns.all { it.first && it.second.size == 1 })
        assertEquals(
            "Priority sort + duplicate URL dedup must keep highest-priority 'Nguồn C - Lồng Tiếng' label",
            "Nguồn C - Lồng Tiếng",
            concurrentLinkRuns.first().second.first().name,
        )
        assertEquals("4 concurrent loadLinks on identical redirected embed must coalesce to 2 POSTs (old + redirected)", 2, postCalls.get())
        assertEquals("4 concurrent loadLinks on identical redirected embed must coalesce to 2 GETs (HTML + M3U8)", 2, getCalls.get())

        // Verify StreamCExtractor (ExtractorApi) direct resolution
        val extractorLinks = Collections.synchronizedList(mutableListOf<ExtractorLink>())
        StreamCExtractor(redirectResolver).getUrl(
            url = redirectedEmbedUrl,
            referer = "https://phim.nguonc.com/phim/redirect-film",
            subtitleCallback = {},
            callback = { extractorLinks.add(it) },
        )
        assertEquals(1, extractorLinks.size)
        assertTrue(extractorLinks.first().url.startsWith("http://127.0.0.1:"))

        // 5. Lifecycle teardown & clean auto-restart check (LocalHlsProxy.stop() + api.close() + resolver.close())
        cancelSafeApi.close()
        redirectResolver.close()
        LocalHlsProxy.stop()
        val restartedPort = LocalHlsProxy.start()
        assertTrue("LocalHlsProxy must cleanly re-bind after stop()", restartedPort > 0)
        // Re-verify api still works after close() auto-recreates scope
        assertNotNull(cancelSafeApi.searchFilms("conan", 1))
    }
}
