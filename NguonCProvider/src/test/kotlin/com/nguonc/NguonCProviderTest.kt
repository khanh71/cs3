package com.nguonc

import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.MovieLoadResponse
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
                    NguonCApi.HttpResult(resp.code, resp.body?.string().orEmpty())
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
                        NguonCResolver.TransportResponse(resp.code, resp.body?.string().orEmpty())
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
                        NguonCResolver.TransportResponse(resp.code, resp.body?.string().orEmpty())
                    }
                }
            }
        )
        return NguonCProvider(api = liveApi, resolver = liveResolver)
    }

    @Test
    fun `test live homepage and all official filter categories with pagination`() = runBlocking {
        val provider = createLiveProvider()

        val latestReq = MainPageRequest("Phim mới cập nhật", "films/phim-moi-cap-nhat", false)
        val page1 = provider.getMainPage(1, latestReq)
        val page2 = provider.getMainPage(2, latestReq)

        assertTrue("Page 1 must return items", page1.items.first().list.isNotEmpty())
        assertTrue("Page 1 must indicate hasNext", page1.hasNext)
        assertTrue("Page 2 must return items", page2.items.first().list.isNotEmpty())
        assertFalse(
            "Page 1 and Page 2 must return distinct films",
            page1.items.first().list.first().url == page2.items.first().list.first().url
        )

        page1.items.first().list.forEach { item ->
            assertNotNull("Poster must be present for ${item.name}", item.posterUrl)
            assertTrue(item.posterUrl!!.startsWith("https://"))
        }

        val categoryPaths = listOf(
            "films/danh-sach/phim-bo" to "Phim bộ",
            "films/danh-sach/phim-le" to "Phim lẻ",
            "films/the-loai/hoat-hinh" to "Hoạt hình",
            "films/danh-sach/tv-shows" to "TV Shows",
            "films/ngon-ngu/thuyet-minh" to "Phim Thuyết minh",
            "films/quoc-gia/han-quoc" to "Phim Hàn Quốc",
            "films/nam-phat-hanh/2025" to "Phim Năm 2025",
        )

        for ((path, title) in categoryPaths) {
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

        // 2. TvSeriesLoadResponse with multiple servers (Vietsub + Thuyết minh)
        val multiServerMovie = provider.load("https://phim.nguonc.com/phim/san-nha-co-em")
        assertNotNull(multiServerMovie)
        assertTrue(multiServerMovie is TvSeriesLoadResponse)
        val series = multiServerMovie as TvSeriesLoadResponse
        assertTrue("Series must have episodes", series.episodes.isNotEmpty())
        assertEquals(ShowStatus.Ongoing, series.showStatus)

        val ep1Links = Collections.synchronizedList(mutableListOf<ExtractorLink>())
        val ep1Resolved = provider.loadLinks(series.episodes.first().data, false, {}, { ep1Links.add(it) })
        assertTrue("Multi-server series episode 1 must resolve", ep1Resolved)
        assertTrue(
            "Episode 1 should resolve multiple servers (got ${ep1Links.map { it.name }})",
            ep1Links.size >= 2
        )
        for (link in ep1Links) {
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
            plResp.body?.string().orEmpty()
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
            val bytes = segResp.body?.bytes() ?: ByteArray(0)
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
        assertEquals(listOf("Vietsub #1", "Thuyết minh #1"), sorted[0].sources.map { it.serverName })
        assertEquals("tap-1", sorted[0].sources[0].episodeSlug)
        assertEquals("tap-01", sorted[0].sources[1].episodeSlug)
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

        val resolver = NguonCResolver(
            customHttpTransport = object : NguonCResolver.HttpTransport {
                override suspend fun get(url: String, headers: Map<String, String>, timeoutSec: Long) =
                    NguonCResolver.TransportResponse(404, "")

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
        assertEquals("https://embed99.streamc.xyz/token_playlist_hls", links[0].url)
        assertEquals(1, subs.size)
        assertEquals("https://embed99.streamc.xyz/subs/vi.vtt", subs[0].url)
    }
}
