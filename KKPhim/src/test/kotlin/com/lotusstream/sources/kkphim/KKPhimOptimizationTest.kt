package com.lotusstream.sources.kkphim

import com.lagradost.cloudstream3.AnimeSearchResponse
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.MovieSearchResponse
import com.lagradost.cloudstream3.TvSeriesLoadResponse
import com.lagradost.cloudstream3.TvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lotusstream.FilmServerSource
import com.lotusstream.LocalHlsProxy
import com.lotusstream.NguonCApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

class KKPhimOptimizationTest {

    @After
    fun tearDown() {
        LocalHlsProxy.stop()
    }

    @Test
    fun listParserSkipsUnusedFieldsAndRecordsSeriesTmdbPrewarmHints() = runBlocking {
        LocalHlsProxy.stop()
        val sampleListJson = """
            {
              "status": true,
              "data": {
                "APP_DOMAIN_CDN_IMAGE": "https://phimimg.com",
                "items": [
                  {
                    "name": "Khi Cuộc Đời Cho Bạn Quả Quýt",
                    "slug": "khi-cuoc-doi-cho-ban-qua-quyt",
                    "origin_name": "When Life Gives You Tangerines",
                    "alternative_names": ["Alt 1", "Alt 2"],
                    "type": "series",
                    "poster_url": "upload/vertical-poster.jpg",
                    "thumb_url": "upload/horizontal-backdrop.jpg",
                    "episode_current": "Hoàn Tất (16/16)",
                    "episode_total": "16",
                    "quality": "FHD",
                    "lang": "Vietsub + Lồng Tiếng",
                    "year": 2025,
                    "tmdb": {"type": "tv", "id": "219246", "season": 1},
                    "last_episodes": [{"server_name": "#Hà Nội (Thuyết Minh)"}]
                  },
                  {
                    "name": "Phim Lẻ Thiếu Lang",
                    "slug": "phim-le-thieu-lang",
                    "origin_name": "Missing Lang Movie",
                    "type": "single",
                    "poster_url": "",
                    "thumb_url": "upload/fallback-thumb.jpg",
                    "episode_current": "Full",
                    "lang": "",
                    "tmdb": {"type": "movie", "id": "550"},
                    "last_episodes": [{"server_name": "Thuyết Minh"}]
                  }
                ],
                "params": {"pagination": {"totalItems": 48, "totalItemsPerPage": 24, "currentPage": 1, "totalPages": 2}}
              }
            }
        """.trimIndent()

        val requestedUrls = Collections.synchronizedList(ArrayList<String>())
        val enrichmentApi = NguonCApi(
            httpFetcher = { url, _, _ ->
                requestedUrls.add(url)
                NguonCApi.HttpResult(200, """{"id":219246,"name":"Tangerines","episodes":[]}""")
            }
        )
        val adapter = KKPhimAdapter(
            httpFetcher = { url, _, _ ->
                requestedUrls.add(url)
                if (url.contains("/phim/khi-cuoc-doi-cho-ban-qua-quyt")) {
                    NguonCApi.HttpResult(
                        200,
                        """
                        {
                          "status": true,
                          "movie": {
                            "name": "Khi Cuộc Đời Cho Bạn Quả Quýt",
                            "slug": "khi-cuoc-doi-cho-ban-qua-quyt",
                            "origin_name": "When Life Gives You Tangerines",
                            "type": "series",
                            "poster_url": "https://phimimg.com/upload/vertical-poster.jpg",
                            "thumb_url": "https://phimimg.com/upload/horizontal-backdrop.jpg",
                            "episode_current": "Tập 2",
                            "episode_total": "16",
                            "tmdb": {"type": "tv", "id": "219246", "season": 1}
                          },
                          "episodes": [
                            {"server_name": "#Hà Nội (Vietsub)", "server_data": [{"name": "1", "slug": "tap-1", "link_m3u8": "https://a.kvp1226.com/1/index.m3u8"}]}
                          ]
                        }
                        """.trimIndent()
                    )
                } else {
                    NguonCApi.HttpResult(200, sampleListJson)
                }
            }
        )
        val provider = KKPhimProvider(kkPhimAdapter = adapter, enrichmentApi = enrichmentApi)

        val mainPage = provider.getMainPage(1, MainPageRequest("Phim bộ", "v1/api/danh-sach/phim-bo", false))
        assertFalse("LocalHlsProxy must not start during getMainPage", LocalHlsProxy.isRunning())
        val cards = mainPage.items.first().list
        assertEquals(2, cards.size)

        // Card 1: lang was non-empty -> last_episodes ("Thuyết Minh") skipped, only Vietsub(4) + Lồng Tiếng(1) = mask 5
        assertEquals("Khi Cuộc Đời Cho Bạn Quả Quýt", cards[0].name)
        val card0Year = (cards[0] as? AnimeSearchResponse)?.year
            ?: (cards[0] as? MovieSearchResponse)?.year
            ?: (cards[0] as? TvSeriesSearchResponse)?.year
        assertNull(card0Year)
        assertEquals("https://phimimg.com/upload/vertical-poster.jpg#lotus_badge=5", cards[0].posterUrl)
        assertEquals(mapOf("Referer" to "https://kkphim1.com/"), cards[0].posterHeaders)

        // Card 2: poster_url blank -> falls back to thumb_url; lang blank -> falls back to last_episodes ("Thuyết Minh" = mask 2)
        assertEquals("https://phimimg.com/upload/fallback-thumb.jpg#lotus_badge=2", cards[1].posterUrl)

        // Single-movie prewarm check: seriesOnly=true prewarms ONLY lightweight /movie/550/credits
        requestedUrls.clear()
        enrichmentApi.prewarmExternalMetaBySlug(
            "https://kkphim1.com/phim/phim-le-thieu-lang",
            sourceSiteUrl = adapter.siteUrl,
            sourceApiBaseUrl = adapter.apiBaseUrl,
            seriesOnly = true,
        )
        kotlinx.coroutines.delay(50)
        val moviePrewarmTmdb = requestedUrls.filter { it.contains("themoviedb.org") }
        assertEquals(1, moviePrewarmTmdb.size)
        assertTrue(moviePrewarmTmdb.single().contains("/movie/550/credits?"))
        assertFalse(moviePrewarmTmdb.single().contains("append_to_response"))

        // Series load(): prewarms TMDB 219246 (without aggregate_credits) + loads detail
        requestedUrls.clear()
        val loaded = provider.load("https://kkphim1.com/phim/khi-cuoc-doi-cho-ban-qua-quyt") as TvSeriesLoadResponse
        assertEquals("https://kkphim1.com/phim/khi-cuoc-doi-cho-ban-qua-quyt", loaded.url)
        assertTrue(requestedUrls.any { it.contains("api.themoviedb.org/3/tv/219246") })
        assertTrue(requestedUrls.none { it.contains("aggregate_credits") })

        provider.close()
        adapter.close()
        enrichmentApi.close()
    }

    @Test
    fun singleMovieLoadsLightweightCreditsInParallelLimitsTo10PrioritizesPhotoAndSkipsSearchWhenNoTmdbId() = runBlocking {
        val castEntriesJson = (0 until 14).joinToString(",") { idx ->
            // Top-1 cast (order 0) has null profile_path; order >= 1 have profile_path
            val profile = if (idx == 0) "null" else "\"/actor_$idx.jpg\""
            """{"id":${100 + idx},"name":"Actor $idx","character":"Role $idx","profile_path":$profile,"order":$idx}"""
        }
        val tmdbUrls = Collections.synchronizedList(ArrayList<String>())
        val enrichmentApi = NguonCApi(
            httpFetcher = { url, _, _ ->
                tmdbUrls.add(url)
                when {
                    url.contains("/movie/550/credits") ->
                        NguonCApi.HttpResult(200, """{"id":550,"cast":[$castEntriesJson]}""")
                    else -> NguonCApi.HttpResult(500, "")
                }
            }
        )
        val sourceActorsJson = (1..15).joinToString(",") { "\"Source Actor $it\"" }
        val adapter = KKPhimAdapter(
            httpFetcher = { url, _, _ ->
                when {
                    url.contains("danh-sach/phim-le") -> NguonCApi.HttpResult(
                        200,
                        """
                        {
                          "status": true,
                          "data": {
                            "APP_DOMAIN_CDN_IMAGE": "https://phimimg.com",
                            "items": [
                              {"name":"Fight Club","slug":"fight-club","type":"single","poster_url":"fc.jpg","episode_current":"Full","lang":"Vietsub","tmdb":{"type":"movie","id":"550"}},
                              {"name":"No Tmdb","slug":"no-tmdb","type":"single","poster_url":"nt.jpg","episode_current":"Full","lang":"Vietsub"}
                            ],
                            "params": {"pagination": {"totalItems": 2, "totalItemsPerPage": 24, "currentPage": 1, "totalPages": 1}}
                          }
                        }
                        """.trimIndent(),
                    )
                    url.contains("/phim/fight-club") -> NguonCApi.HttpResult(
                        200,
                        """
                        {
                          "status": true,
                          "movie": {
                            "name": "Fight Club",
                            "slug": "fight-club",
                            "origin_name": "Fight Club",
                            "content": "Một bộ phim tâm lý kịch tính.",
                            "type": "single",
                            "poster_url": "https://phimimg.com/fc.jpg",
                            "thumb_url": "https://phimimg.com/fc-bg.jpg",
                            "episode_current": "Full",
                            "actor": [$sourceActorsJson],
                            "director": ["David Fincher"],
                            "tmdb": {"type": "movie", "id": "550", "vote_average": 8.4, "vote_count": 29000}
                          },
                          "episodes": [{"server_name": "Vietsub", "server_data": [{"name": "Full", "slug": "full", "link_m3u8": "https://a.kvp1226.com/fc/index.m3u8"}]}]
                        }
                        """.trimIndent(),
                    )
                    url.contains("/phim/no-tmdb") -> NguonCApi.HttpResult(
                        200,
                        """
                        {
                          "status": true,
                          "movie": {
                            "name": "No Tmdb",
                            "slug": "no-tmdb",
                            "content": "Phim không có tmdbId.",
                            "type": "single",
                            "poster_url": "https://phimimg.com/nt.jpg",
                            "episode_current": "Full",
                            "actor": [$sourceActorsJson],
                            "tmdb": {"type": null, "id": null, "vote_average": 7.5, "vote_count": 100}
                          },
                          "episodes": [{"server_name": "Vietsub", "server_data": [{"name": "Full", "slug": "full", "link_m3u8": "https://a.kvp1226.com/nt/index.m3u8"}]}]
                        }
                        """.trimIndent(),
                    )
                    else -> NguonCApi.HttpResult(404, "")
                }
            }
        )
        val provider = KKPhimProvider(kkPhimAdapter = adapter, enrichmentApi = enrichmentApi)
        provider.getMainPage(1, MainPageRequest("Phim lẻ", "v1/api/danh-sach/phim-le", false))

        // 1. Movie with tmdbId=550: strictly 1 /movie/550/credits request, max 10 actors, photo-bearing actor promoted to [0]
        tmdbUrls.clear()
        val loadedWithTmdb = provider.load("https://kkphim1.com/phim/fight-club")!!
        assertEquals("Expected strictly 1 TMDB /credits call: $tmdbUrls", 1, tmdbUrls.size)
        assertTrue(tmdbUrls.single().contains("/movie/550/credits?"))
        val actors = loadedWithTmdb.actors.orEmpty()
        assertEquals(10, actors.size)
        assertTrue("First actor must have non-blank avatar URL so CloudStream renders circular avatars", !actors.first().actor.image.isNullOrBlank())
        assertEquals("Actor 1", actors.first().actor.name)
        assertEquals("Role 1", actors.first().roleString)
        // Photo-less Actor 0 is moved after photo-bearing actors
        assertEquals("Actor 0", actors.last().actor.name)
        assertNull(actors.last().actor.image)

        // 2. Movie without tmdbId: ZERO TMDB /search or /credits requests, fallback actors capped at 10
        tmdbUrls.clear()
        val loadedNoTmdb = provider.load("https://kkphim1.com/phim/no-tmdb")!!
        assertTrue("Must fire 0 TMDB requests when tmdbId is missing: $tmdbUrls", tmdbUrls.isEmpty())
        assertEquals(10, loadedNoTmdb.actors.orEmpty().size)
        assertEquals("Source Actor 1", loadedNoTmdb.actors!!.first().actor.name)

        provider.close()
        adapter.close()
        enrichmentApi.close()
    }

    @Test
    fun getFilmDetailBundleNeverCallsFallbackOn404OrNetworkErrorOnlyOn200SchemaMismatch() = runBlocking {
        val calls404 = AtomicInteger(0)
        val adapter404 = KKPhimAdapter(
            httpFetcher = { _, _, _ ->
                calls404.incrementAndGet()
                NguonCApi.HttpResult(404, """{"status":false,"msg":"Not found"}""")
            }
        )
        assertNull(adapter404.getFilmDetailBundle("missing-slug"))
        assertEquals("Must NOT call /v1/api/phim/{slug} after HTTP 404", 1, calls404.get())
        adapter404.close()

        val callsTimeout = AtomicInteger(0)
        val adapterTimeout = KKPhimAdapter(
            httpFetcher = { _, _, _ ->
                callsTimeout.incrementAndGet()
                throw java.net.SocketTimeoutException("Read timed out")
            }
        )
        assertNull(adapterTimeout.getFilmDetailBundle("timeout-slug"))
        // MAX_ATTEMPTS = 2 retries on primary URL, 0 calls to /v1/api/phim/{slug}
        assertEquals(2, callsTimeout.get())
        adapterTimeout.close()

        val calls200Mismatch = Collections.synchronizedList(ArrayList<String>())
        val adapterFallback = KKPhimAdapter(
            httpFetcher = { url, _, _ ->
                calls200Mismatch.add(url)
                if (!url.contains("/v1/api/phim/")) {
                    NguonCApi.HttpResult(200, """{"unexpected_root": {}}""")
                } else {
                    NguonCApi.HttpResult(
                        200,
                        """{"status":true,"data":{"item":{"slug":"schema-shift","name":"Phim V1","type":"single","episode_current":"Full"}}}""",
                    )
                }
            }
        )
        val resolved = adapterFallback.getFilmDetailBundle("schema-shift")
        assertNotNull(resolved)
        assertEquals("Phim V1", resolved!!.detailResponse.movie?.name)
        assertEquals(2, calls200Mismatch.size)
        assertTrue(calls200Mismatch[1].contains("/v1/api/phim/schema-shift"))
        adapterFallback.close()

        // Explicit HTTP 200 with `status: false` must NOT call /v1/api/phim/{slug} AND must be negative-cached!
        val callsStatusFalse = AtomicInteger(0)
        val adapterNeg = KKPhimAdapter(
            httpFetcher = { _, _, _ ->
                callsStatusFalse.incrementAndGet()
                NguonCApi.HttpResult(200, """{"status":false,"msg":"Không tìm thấy phim"}""")
            }
        )
        assertNull(adapterNeg.getFilmDetailBundle("deleted-film"))
        assertEquals("Must NOT hit /v1/api/phim/{slug} when status:false is explicit", 1, callsStatusFalse.get())
        assertNull(adapterNeg.getFilmDetailBundle("deleted-film"))
        assertEquals("Repeat lookup within negative TTL must hit negative cache with 0 network calls", 1, callsStatusFalse.get())
        adapterNeg.close()
    }

    @Test
    fun loadLinksEmitsFastServerImmediatelyWithoutHeadOfLineBlocking() = runBlocking {
        val slowGate = CompletableDeferred<Unit>()
        val firstLink = CompletableDeferred<ExtractorLink>()
        val transport = object : KKPhimStreamResolver.HttpTransport {
            override suspend fun get(url: String, headers: Map<String, String>, timeoutSec: Long): KKPhimStreamResolver.TransportResponse {
                if (url.contains("slow")) slowGate.await()
                return KKPhimStreamResolver.TransportResponse(
                    200,
                    "#EXTM3U\n#EXTINF:5.0,\nhttps://a.kvp1226.com/seg0.ts\n#EXT-X-ENDLIST",
                    url,
                )
            }
        }
        val resolver = KKPhimStreamResolver(customHttpTransport = transport)
        val provider = KKPhimProvider(kkPhimResolver = resolver)
        val payload = com.lotusstream.NguonCParser.serializeFilmLinkPayload(
            movieSlug = "kk-hol-test",
            quality = "FHD",
            sources = listOf(
                FilmServerSource("Lồng Tiếng", "Full", "full", m3u8 = "https://a.kvp1226.com/slow/index.m3u8"),
                FilmServerSource("Vietsub", "Full", "full", m3u8 = "https://a.kvp1226.com/fast/index.m3u8"),
            ),
        )
        val emitted = Collections.synchronizedList(ArrayList<ExtractorLink>())
        coroutineScope {
            val job = async {
                provider.loadLinks(payload, true, {}, { link ->
                    emitted.add(link)
                    firstLink.complete(link)
                })
            }
            val fast = firstLink.await()
            assertTrue(fast.url.contains("fast"))
            assertFalse("Fast server must emit before slow server completes", job.isCompleted)
            slowGate.complete(Unit)
            assertTrue(job.await())
        }
        assertEquals(2, emitted.size)
        provider.close()
        resolver.close()
    }

    @Test
    fun lazyMasterM3u8DefersDownloadUntilPlayerOpensAndFiltersAds() = runBlocking {
        val upstreamHits = AtomicInteger(0)
        val upstreamServer = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val upstreamPort = upstreamServer.localPort
        val acceptThread = Thread {
            try {
                while (!upstreamServer.isClosed) {
                    val sock = upstreamServer.accept()
                    sock.use { s ->
                        val reqLine = s.getInputStream().bufferedReader().readLine().orEmpty()
                        upstreamHits.incrementAndGet()
                        val body = if (reqLine.contains("/master.m3u8")) {
                            """
                            #EXTM3U
                            #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1920x1080
                            /20261226/movieA/hls/index.m3u8
                            """.trimIndent()
                        } else {
                            """
                            #EXTM3U
                            #EXT-X-VERSION:3
                            #EXT-X-TARGETDURATION:6
                            #EXTINF:5.0,
                            segA1.ts
                            #EXT-X-DISCONTINUITY
                            #EXTINF:4.0,
                            /v9/0123456789abcdef0123456789abcdef/segment_0001.ts
                            #EXT-X-DISCONTINUITY
                            #EXTINF:5.0,
                            segA2.ts
                            #EXT-X-ENDLIST
                            """.trimIndent()
                        }
                        val bytes = body.toByteArray(StandardCharsets.UTF_8)
                        val hdr = "HTTP/1.1 200 OK\r\nContent-Type: application/vnd.apple.mpegurl\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                        val out = s.getOutputStream()
                        out.write(hdr.toByteArray(StandardCharsets.US_ASCII))
                        out.write(bytes)
                        out.flush()
                    }
                }
            } catch (_: Throwable) {
            }
        }.apply {
            isDaemon = true
            start()
        }

        try {
            val resolver = KKPhimStreamResolver()
            val emitted = ArrayList<ExtractorLink>()
            val source = FilmServerSource(
                serverName = "Vietsub",
                episodeName = "Full",
                episodeSlug = "full",
                m3u8 = "http://127.0.0.1:$upstreamPort/master.m3u8",
            )

            // 1. Non-casting resolveAndEmit: ZERO upstream HTTP requests during loadLinks!
            val ok = resolver.resolveAndEmit(
                providerName = "KKPhim",
                movieSlug = "test-movie",
                qualityHint = "FHD",
                source = source,
                isCasting = false,
                subtitleCallback = {},
                callback = { emitted.add(it) },
            )
            assertTrue(ok)
            assertEquals("Must NOT pre-download master.m3u8 before ExoPlayer opens link", 0, upstreamHits.get())
            val proxyMasterUrl = emitted.single().url
            assertTrue(proxyMasterUrl.startsWith("http://127.0.0.1:"))

            // 2. Casting mode: returns direct upstream URL untouched with 0 HTTP requests
            val castLinks = ArrayList<ExtractorLink>()
            resolver.resolveAndEmit(
                providerName = "KKPhim",
                movieSlug = "test-movie",
                qualityHint = "FHD",
                source = source,
                isCasting = true,
                subtitleCallback = {},
                callback = { castLinks.add(it) },
            )
            assertEquals("http://127.0.0.1:$upstreamPort/master.m3u8", castLinks.single().url)
            assertEquals(0, upstreamHits.get())

            // 3. Simulate ExoPlayer opening lazy Master .m3u8 -> Variant .m3u8: verifies HlsAdFilter strips /v9/ ad!
            val client = OkHttpClient()
            val masterText = client.newCall(Request.Builder().url(proxyMasterUrl).build()).execute().use { it.body.string() }
            assertEquals(1, upstreamHits.get())
            val subUrl = masterText.lines().first { it.startsWith("http://127.0.0.1:") && it.contains("/sub.m3u8") }

            val variantText = client.newCall(Request.Builder().url(subUrl).build()).execute().use { it.body.string() }
            assertEquals(2, upstreamHits.get())
            assertFalse("Spliced /v9/ ad segment must be stripped", variantText.contains("segment_0001.ts"))
            assertTrue(variantText.contains("http://127.0.0.1:$upstreamPort/20261226/movieA/hls/segA1.ts"))
            assertTrue(variantText.contains("http://127.0.0.1:$upstreamPort/20261226/movieA/hls/segA2.ts"))
            assertTrue("Loopback 127.0.0.1 ExtractorLink must omit redundant headers map", emitted.single().headers.isEmpty())
            assertTrue("Casting direct ExtractorLink must retain upstream headers", castLinks.single().headers.isNotEmpty())
            resolver.close()
        } finally {
            runCatching { upstreamServer.close() }
            acceptThread.join(500)
        }
    }

    @Test
    fun taxonomyListsCacheParsedItemsInMemoryWithoutRepeatNetworkOrReparse() = runBlocking {
        val genreHits = AtomicInteger(0)
        val countryHits = AtomicInteger(0)
        val adapter = KKPhimAdapter(
            httpFetcher = { url, _, _ ->
                when {
                    url.endsWith("/the-loai") -> {
                        genreHits.incrementAndGet()
                        NguonCApi.HttpResult(200, """{"status":true,"data":{"items":[{"name":"Hành Động","slug":"hanh-dong"}]}}""")
                    }
                    url.endsWith("/quoc-gia") -> {
                        countryHits.incrementAndGet()
                        NguonCApi.HttpResult(200, """{"status":true,"data":{"items":[{"name":"Hàn Quốc","slug":"han-quoc"}]}}""")
                    }
                    else -> NguonCApi.HttpResult(404, "{}")
                }
            }
        )
        val g1 = adapter.getGenres()
        val g2 = adapter.getGenres()
        val c1 = adapter.getCountries()
        val c2 = adapter.getCountries()
        assertEquals(1, g1.size)
        assertTrue("Cached genre list must return exact memoized instance", g1 === g2)
        assertTrue("Cached country list must return exact memoized instance", c1 === c2)
            assertEquals(1, genreHits.get())
        assertEquals(1, countryHits.get())
        adapter.close()
    }

    @Test
    fun hlsAdFilterHandles3200SegmentPlaylistPreservesConvertvMovieChunksAndStripsSplicedAds() {
        val sb = StringBuilder(220_000)
        sb.append("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:6\n#EXT-X-MEDIA-SEQUENCE:0\n")
        for (i in 0 until 1500) {
            sb.append("#EXTINF:3.600000,\n")
            sb.append("PS91eO").append(String.format("%04d", i)).append(".ts\n")
        }
        // Legitimate KKPhim in-place watermarked movie chunks inside convertv9/ -> MUST be kept along with #EXT-X-DISCONTINUITY
        sb.append("#EXT-X-DISCONTINUITY\n")
        for (i in 1..6) {
            sb.append("#EXTINF:4.166667,\n")
            sb.append("convertv9/wmChunk0").append(i).append(".ts\n")
        }
        sb.append("#EXT-X-DISCONTINUITY\n")
        for (i in 1500 until 2400) {
            sb.append("#EXTINF:3.600000,\n")
            sb.append("PS91eO").append(String.format("%04d", i)).append(".ts\n")
        }
        // Spliced commercial ad block in /v9/<32-hex>/segment_000X.ts + #EXT-X-KEY:METHOD=NONE -> MUST be excised cleanly
        sb.append("#EXT-X-DISCONTINUITY\n#EXT-X-KEY:METHOD=NONE\n")
        for (i in 1..8) {
            sb.append("#EXTINF:3.000000,\n")
            sb.append("/v9/0123456789abcdef0123456789abcdef/segment_000").append(i).append(".ts\n")
        }
        sb.append("#EXT-X-DISCONTINUITY\n")
        for (i in 2400 until 3200) {
            sb.append("#EXTINF:3.600000,\n")
            sb.append("PS91eO").append(String.format("%04d", i)).append(".ts\n")
        }
        sb.append("#EXT-X-ENDLIST\n")

        val res = com.lotusstream.hls.HlsAdFilter.analyzeAndFilter(
            rawM3u8 = sb.toString(),
            basePlaylistUrl = "https://a.kvp1226.com/20261226/SopWXsw0/6000kb/hls/index.m3u8",
        )
        assertTrue(res.modified)
        assertEquals(8, res.removedSegmentCount)
        assertEquals(1, res.removedBlockCount)
        assertEquals(3206, res.keptSegmentCount)
        assertTrue("convertv9/ movie chunks must be preserved", res.playlist.contains("convertv9/wmChunk01.ts"))
        assertFalse("Spliced /v9/ ad segments must be removed", res.playlist.contains("segment_0001.ts"))
        // The 2 discontinuities around convertv9/ stay; the stitcher discontinuity pair around the ad block is collapsed
        val discontinuityCount = res.playlist.lineSequence().count { it.trim() == "#EXT-X-DISCONTINUITY" }
        assertEquals(2, discontinuityCount)
    }

    @Test
    fun kkPhimExposesTheatricalRowMapsSourceApiScoresAndBottomCamWithoutExternalCalls() = runBlocking {
        val hitUrls = Collections.synchronizedList(ArrayList<String>())
        val theatricalJson = """
            {
              "status": true,
              "data": {
                "APP_DOMAIN_CDN_IMAGE": "https://phimimg.com",
                "items": [
                  {
                    "name": "Avengers: Ngày Tận Thế",
                    "slug": "biet-doi-sieu-anh-hung-5-ngay-tan-the",
                    "origin_name": "Avengers: Doomsday",
                    "type": "single",
                    "poster_url": "uploads/avengers-poster.webp",
                    "episode_current": "Full",
                    "quality": "CAM",
                    "lang": "Vietsub",
                    "tmdb": {"id": "1003596", "type": "movie", "vote_average": 7.4, "vote_count": 97},
                    "imdb": {"id": "tt21357150", "vote_average": 0, "vote_count": 0}
                  },
                  {
                    "name": "Phim Chỉ Có Điểm IMDb",
                    "slug": "phim-chi-co-imdb",
                    "origin_name": "IMDb Score Only",
                    "type": "single",
                    "poster_url": "uploads/imdb-only.webp",
                    "episode_current": "Full",
                    "quality": "FHD",
                    "lang": "Thuyết Minh",
                    "tmdb": {"id": "9991", "type": "movie", "vote_average": 0, "vote_count": 0},
                    "imdb": {"id": "tt43515101", "vote_average": 8.1, "vote_count": 1200}
                  },
                  {
                    "name": "Phim Chưa Có Điểm",
                    "slug": "phim-chua-co-diem",
                    "type": "single",
                    "poster_url": "uploads/unrated.webp",
                    "episode_current": "Trailer",
                    "quality": "HD",
                    "lang": "Vietsub",
                    "tmdb": {"id": "9992", "type": "movie", "vote_average": 0, "vote_count": 0},
                    "imdb": {"id": null, "vote_average": 0, "vote_count": 0}
                  }
                ],
                "params": {"pagination": {"totalItems": 3, "totalItemsPerPage": 24, "currentPage": 1, "totalPages": 1}}
              }
            }
        """.trimIndent()

        val enrichment = NguonCApi(
            httpFetcher = { url, _, _ ->
                hitUrls.add(url)
                NguonCApi.HttpResult(500, "")
            }
        )
        val adapter = KKPhimAdapter(
            httpFetcher = { url, _, _ ->
                hitUrls.add(url)
                NguonCApi.HttpResult(200, theatricalJson)
            }
        )
        val provider = KKPhimProvider(kkPhimAdapter = adapter, enrichmentApi = enrichment)

        // 1. "Phim chiếu rạp" is the last row on KKPhim homepage
        assertEquals(9, provider.mainPage.size)
        val lastRow = provider.mainPage.last()
        assertEquals("Phim chiếu rạp", lastRow.name)
        assertEquals("v1/api/danh-sach/phim-chieu-rap", lastRow.data)

        // 2. Homepage & Search map API score directly (TMDB -> IMDb fallback -> null) & encode CAM bit without external HTTP calls
        val homeResp = provider.getMainPage(1, MainPageRequest(lastRow.name, lastRow.data, lastRow.horizontalImages))
        val cards = homeResp.items.single().list
        assertEquals(3, cards.size)

        assertEquals(7.4, cards[0].score!!.toDouble(10), 0.05)
        assertNull("Native top-left quality must be null when CAM is drawn at bottom-center", cards[0].quality)
        assertEquals("https://phimimg.com/uploads/avengers-poster.webp#lotus_badge=20", cards[0].posterUrl)

        assertEquals(8.1, cards[1].score!!.toDouble(10), 0.05)
        assertEquals("https://phimimg.com/uploads/imdb-only.webp#lotus_badge=2", cards[1].posterUrl)

        assertNull(cards[2].score)

        val searchCards = provider.search("avengers", 1).items
        assertEquals(7.4, searchCards[0].score!!.toDouble(10), 0.05)
        assertTrue(
            "Must NEVER call TMDB/IMDb/Cinemeta during getMainPage or search: $hitUrls",
            hitUrls.none { it.contains("themoviedb") || it.contains("cinemeta") || it.contains("imdb") },
        )

        provider.close()
        adapter.close()
        enrichment.close()
    }

    @Suppress("DEPRECATION")
    @Test
    fun kkPhimTruncatedJsonEofSafetyPlaceholderFallbackAndUiHiddenMemoryTrim() = runBlocking {
        // 1. Truncated JSON at multiple nesting depths terminates immediately
        assertNull(KKPhimAdapter.parseListJson("""{"status":true,"data":{"items":[{"name":"Cut"""))
        assertNull(KKPhimAdapter.parseListJson("""{"status":true,"data":{"params":{"pagination":{"totalItems":1"""))

        // 2. Placeholder "null" / "N/A" / "Đang cập nhật" on poster_url and lang falls back cleanly to thumb_url and last_episodes
        val placeholderJson = """
            {
              "status": true,
              "data": {
                "APP_DOMAIN_CDN_IMAGE": "https://phimimg.com",
                "items": [
                  {
                    "name": "Phim Placeholder",
                    "slug": "phim-placeholder",
                    "type": "single",
                    "poster_url": "null",
                    "thumb_url": "uploads/valid-thumb.webp",
                    "episode_current": "Full",
                    "last_episodes": [{"server_name": "Lồng Tiếng"}],
                    "lang": "N/A"
                  }
                ]
              }
            }
        """.trimIndent()
        val parsed = KKPhimAdapter.parseListJson(placeholderJson)
        assertNotNull(parsed)
        val item = parsed!!.items!!.single()
        assertEquals("https://phimimg.com/uploads/valid-thumb.webp", item.thumbUrl)
        assertEquals("Lồng Tiếng", item.language)

        // 3. TRIM_MEMORY_UI_HIDDEN preserves recent detail cache instead of clearing all entries
        val hits = AtomicInteger(0)
        val adapter = KKPhimAdapter(
            httpFetcher = { _, _, _ ->
                hits.incrementAndGet()
                NguonCApi.HttpResult(
                    200,
                    """{"status":true,"movie":{"slug":"ui-hidden-film","name":"UI Hidden","type":"single","episode_current":"Full"}}""",
                )
            }
        )
        assertNotNull(adapter.getFilmDetailBundle("ui-hidden-film"))
        assertEquals(1, hits.get())
        adapter.onTrimMemory(android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
        assertNotNull("Hot detail entry must survive TRIM_MEMORY_UI_HIDDEN", adapter.getCachedFilmDetailBundle("ui-hidden-film"))
        assertEquals(1, hits.get())
        adapter.onTrimMemory(android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL)
        assertNull("TRIM_MEMORY_RUNNING_CRITICAL must clear detail cache", adapter.getCachedFilmDetailBundle("ui-hidden-film"))
        adapter.close()
    }
}
