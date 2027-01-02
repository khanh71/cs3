package com.lotusstream.sources.vsmov

import com.lagradost.cloudstream3.AnimeSearchResponse
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.MovieSearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvSeriesSearchResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lotusstream.LocalHlsProxy
import com.lotusstream.NguonCApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections

class VSMOVOptimizationTest {

    @After
    fun tearDown() {
        LocalHlsProxy.stop()
        VSMOVStreamProxy.stop()
    }

    @Test
    fun vsmovSearchClassifiesTvSeriesVsMovieUsingTmdbTypeAndPrewarmsOnlySeries() = runBlocking {
        LocalHlsProxy.stop()
        val searchJson = """
            {
              "status": "success",
              "pathImage": "https://vsmov.me/storage/images",
              "items": [
                {
                  "_id": "101",
                  "name": "Trò Chơi Vương Quyền",
                  "origin_name": "Game of Thrones",
                  "slug": "tro-choi-vuong-quyen",
                  "thumb_url": "got-vertical.jpg",
                  "poster_url": "got-horizontal.jpg",
                  "year": 2011,
                  "tmdb": {"type": "tv", "id": 1399, "season": 1},
                  "imdb": {"id": "tt0944947"},
                  "modified": {"time": "2026-12-28"}
                },
                {
                  "_id": "102",
                  "name": "Kẻ Đánh Cắp Giấc Mơ",
                  "origin_name": "Inception",
                  "slug": "ke-danh-cap-giac-mo",
                  "thumb_url": {},
                  "poster_url": "inception-fallback.jpg",
                  "year": 2010,
                  "tmdb": {"type": "movie", "id": "27205"},
                  "imdb": {"id": "tt1375666"},
                  "modified": {"time": "2026-12-28"}
                }
              ],
              "pagination": {"totalItems": 2, "totalItemsPerPage": 24, "currentPage": 1, "totalPages": 1}
            }
        """.trimIndent()

        val tmdbRequests = Collections.synchronizedList(ArrayList<String>())
        val enrichmentApi = NguonCApi(
            httpFetcher = { url, _, _ ->
                tmdbRequests.add(url)
                NguonCApi.HttpResult(200, """{"id":1399,"name":"Game of Thrones","episodes":[]}""")
            }
        )
        val adapter = VSMOVAdapter(
            httpFetcher = { _, _, _ -> NguonCApi.HttpResult(200, searchJson) }
        )
        val provider = VSMOVProvider(vsmovAdapter = adapter, enrichmentApi = enrichmentApi)

        val results = provider.search("game", 1).items
        assertFalse("LocalHlsProxy must not start during VSMOV search", LocalHlsProxy.isRunning())
        assertEquals(2, results.size)

        val seriesCard = results[0]
        assertEquals(TvType.TvSeries, seriesCard.type)
        assertEquals("Trò Chơi Vương Quyền (Game of Thrones)", seriesCard.name)
        assertEquals("https://vsmov.me/phim/tro-choi-vuong-quyen", seriesCard.url)
        assertEquals("https://vsmov.me/storage/images/got-vertical.jpg", seriesCard.posterUrl)
        assertEquals(mapOf("Referer" to "https://vsmov.me/"), seriesCard.posterHeaders)
        val seriesYear = (seriesCard as? AnimeSearchResponse)?.year
            ?: (seriesCard as? MovieSearchResponse)?.year
            ?: (seriesCard as? TvSeriesSearchResponse)?.year
        assertNull(seriesYear)

        val movieCard = results[1]
        assertEquals(TvType.Movie, movieCard.type)
        assertEquals("Kẻ Đánh Cắp Giấc Mơ (Inception)", movieCard.name)
        assertEquals("https://vsmov.me/storage/images/inception-fallback.jpg", movieCard.posterUrl)

        // Prewarm with seriesOnly=true: Movie prewarms ONLY lightweight /movie/27205/credits, Series prewarms /tv/1399 (without aggregate_credits)
        enrichmentApi.prewarmExternalMetaBySlug(
            movieCard.url,
            sourceSiteUrl = adapter.siteUrl,
            sourceApiBaseUrl = adapter.apiBaseUrl,
            seriesOnly = true,
        )
        delay(50)
        assertEquals(1, tmdbRequests.size)
        assertTrue(tmdbRequests.single().contains("api.themoviedb.org/3/movie/27205/credits?"))

        tmdbRequests.clear()
        enrichmentApi.prewarmExternalMetaBySlug(
            seriesCard.url,
            sourceSiteUrl = adapter.siteUrl,
            sourceApiBaseUrl = adapter.apiBaseUrl,
            seriesOnly = true,
        )
        delay(80)
        assertTrue(tmdbRequests.any { it.contains("api.themoviedb.org/3/tv/1399?") })
        assertTrue(tmdbRequests.none { it.contains("aggregate_credits") })

        provider.close()
        adapter.close()
        enrichmentApi.close()
    }

    @Test
    fun vsmovSingleMovieLoadsLightweightCreditsAndSkipsSearchWhenTmdbIdMissing() = runBlocking {
        val castJson = (0 until 12).joinToString(",") { idx ->
            val profile = if (idx == 0) "null" else "\"/vsmov_$idx.jpg\""
            """{"id":${200 + idx},"name":"Cast $idx","character":"Char $idx","profile_path":$profile,"order":$idx}"""
        }
        val tmdbCalls = Collections.synchronizedList(ArrayList<String>())
        val enrichmentApi = NguonCApi(
            httpFetcher = { url, _, _ ->
                tmdbCalls.add(url)
                if (url.contains("/movie/27205/credits")) {
                    NguonCApi.HttpResult(200, """{"id":27205,"cast":[$castJson]}""")
                } else {
                    NguonCApi.HttpResult(500, "")
                }
            }
        )
        val actorsArray = (1..14).joinToString(",") { "\"Actor $it\"" }
        val adapter = VSMOVAdapter(
            httpFetcher = { url, _, _ ->
                when {
                    url.contains("/phim/inception") -> NguonCApi.HttpResult(
                        200,
                        """
                        {
                          "status": "success",
                          "movie": {
                            "name": "Kẻ Đánh Cắp Giấc Mơ",
                            "origin_name": "Inception",
                            "slug": "inception",
                            "content": "Dom Cobb đánh cắp bí mật từ tiềm thức.",
                            "type": "single",
                            "thumb_url": "https://vsmov.me/storage/images/inc-v.jpg",
                            "poster_url": "https://vsmov.me/storage/images/inc-h.jpg",
                            "episode_current": "Full",
                            "actor": [$actorsArray],
                            "tmdb": {"type": "movie", "id": 27205, "vote_average": 8.8, "vote_count": 35000}
                          },
                          "episodes": [{"server_name": "Vietsub #1", "server_data": [{"name": "Full", "slug": "full", "link_embed": "https://v1.streamvsmov.com/video/aaaa1111aaaa1111"}]}]
                        }
                        """.trimIndent(),
                    )
                    url.contains("/phim/no-tmdb-series") -> NguonCApi.HttpResult(
                        200,
                        """
                        {
                          "status": "success",
                          "movie": {
                            "name": "Phim Bộ Không TMDB",
                            "slug": "no-tmdb-series",
                            "content": "Phim bộ không có tmdbId.",
                            "type": "series",
                            "thumb_url": "https://vsmov.me/storage/images/s-v.jpg",
                            "episode_current": "Tập 2",
                            "episode_total": "10",
                            "actor": [$actorsArray]
                          },
                          "episodes": [{"server_name": "Vietsub #1", "server_data": [
                            {"name": "1", "slug": "tap-1", "link_embed": "https://v1.streamvsmov.com/video/1111"},
                            {"name": "2", "slug": "tap-2", "link_embed": "https://v1.streamvsmov.com/video/2222"}
                          ]}]
                        }
                        """.trimIndent(),
                    )
                    else -> NguonCApi.HttpResult(404, "")
                }
            }
        )
        val provider = VSMOVProvider(vsmovAdapter = adapter, enrichmentApi = enrichmentApi)

        val movieResp = provider.load("https://vsmov.me/phim/inception")!!
        assertEquals(1, tmdbCalls.size)
        assertTrue(tmdbCalls.single().contains("/movie/27205/credits?"))
        val movieActors = movieResp.actors.orEmpty()
        assertEquals(10, movieActors.size)
        assertTrue(!movieActors.first().actor.image.isNullOrBlank())
        assertEquals("Cast 1", movieActors.first().actor.name)

        tmdbCalls.clear()
        val seriesNoTmdb = provider.load("https://vsmov.me/phim/no-tmdb-series")!!
        assertTrue("Series without tmdbId/imdbId must fire 0 /search calls: $tmdbCalls", tmdbCalls.isEmpty())
        assertEquals(10, seriesNoTmdb.actors.orEmpty().size)

        provider.close()
        adapter.close()
        enrichmentApi.close()
    }

    @Test
    fun loadLinksEmitsFastServerImmediatelyBeforeSlowServerCompletesAndDeduplicatesSubs() = runBlocking {
        val releaseSlowServer = CompletableDeferred<Unit>()
        val firstLinkReceived = CompletableDeferred<ExtractorLink>()
        val emittedLinks = Collections.synchronizedList(ArrayList<ExtractorLink>())
        val emittedSubs = Collections.synchronizedList(ArrayList<SubtitleFile>())

        val transport = object : VSMOVStreamResolver.HttpTransport {
            override suspend fun get(url: String, headers: Map<String, String>, timeoutSec: Long): VSMOVStreamResolver.TransportResponse {
                if (url.contains("slow")) {
                    releaseSlowServer.await()
                }
                return when {
                    url.endsWith(".m3u8") -> VSMOVStreamResolver.TransportResponse(
                        200,
                        "#EXTM3U\n#EXTINF:5.0,\nhttps://cdn.streamvsmov.com/seg1.ts\n#EXT-X-ENDLIST",
                        url,
                    )
                    else -> VSMOVStreamResolver.TransportResponse(
                        200,
                        """
                        <html><script>
                        const baseUrl = "https://v1.streamvsmov.com";
                        const videoHash = "${if (url.contains("fast")) "aaaa1111aaaa1111" else "bbbb2222bbbb2222"}";
                        const playerOptions = {
                          enableSignedUrl: false,
                          subtitles: [
                            {"code": "vie", "url": "https://v1.streamvsmov.com/shared-vi.vtt"},
                            {"code": "eng", "url": "https://v1.streamvsmov.com/shared-en.vtt"}
                          ]
                        };
                        </script></html>
                        """.trimIndent(),
                        url,
                    )
                }
            }
        }

        val resolver = VSMOVStreamResolver(customHttpTransport = transport)
        val provider = VSMOVProvider(vsmovResolver = resolver)
        val payload = """
            {
              "movieSlug": "phim-test",
              "quality": "4K",
              "sources": [
                {"serverName": "4K", "rawServerName": "4K", "episodeName": "Full", "episodeSlug": "full", "embed": "https://v1.streamvsmov.com/video/aaaa1111aaaa1111?mode=fast"},
                {"serverName": "Phụ Đề", "rawServerName": "Vietsub #1", "episodeName": "Full", "episodeSlug": "full", "embed": "https://v1.streamvsmov.com/video/bbbb2222bbbb2222?mode=slow"}
              ]
            }
        """.trimIndent()

        coroutineScope {
            val loadJob = async {
                provider.loadLinks(
                    data = payload,
                    isCasting = true,
                    subtitleCallback = { sub -> emittedSubs.add(sub) },
                    callback = { link ->
                        emittedLinks.add(link)
                        firstLinkReceived.complete(link)
                    },
                )
            }

            // Fast server MUST emit while slow server is still blocked on releaseSlowServer!
            val first = firstLinkReceived.await()
            assertTrue(first.url.contains("aaaa1111aaaa1111"))
            assertFalse("loadLinks job is still waiting on slow server, proving streaming emission!", loadJob.isCompleted)

            releaseSlowServer.complete(Unit)
            assertTrue(loadJob.await())
        }

        assertEquals(2, emittedLinks.size)
        // Both servers referenced the exact same 2 subtitle URLs -> must be deduplicated thread-safely to 2!
        assertEquals(2, emittedSubs.size)

        provider.close()
        resolver.close()
    }

    @Test
    fun vsmov4kEpisodeLazyFallbackAndUnknownTmdbTypePrewarmSafetyAndEarlyStreamingTtfb() = runBlocking {
        // 1. Unknown tmdb.type on search card must NOT trigger blind /movie/{tvId}/credits 404 during prewarm
        val tmdbHits = Collections.synchronizedList(ArrayList<String>())
        val enrichmentApi = NguonCApi(
            httpFetcher = { url, _, _ ->
                tmdbHits.add(url)
                NguonCApi.HttpResult(404, "")
            }
        )
        val adapter = VSMOVAdapter(
            httpFetcher = { _, _, _ ->
                NguonCApi.HttpResult(
                    200,
                    """{"status":"success","items":[{"name":"Ẩn Type","slug":"an-type","thumb_url":"a.jpg","tmdb":{"id":93405}}]}""",
                )
            }
        )
        val providerForSearch = VSMOVProvider(vsmovAdapter = adapter, enrichmentApi = enrichmentApi)
        providerForSearch.search("an", 1)
        enrichmentApi.prewarmExternalMetaBySlug(
            "https://vsmov.me/phim/an-type",
            sourceSiteUrl = adapter.siteUrl,
            sourceApiBaseUrl = adapter.apiBaseUrl,
            seriesOnly = true,
        )
        delay(40)
        assertTrue("Must not fire /movie/93405/credits when tmdb.type is unknown: $tmdbHits", tmdbHits.isEmpty())
        providerForSearch.close()
        adapter.close()
        enrichmentApi.close()

        // 2. 4K episode with preserveLeadingSource=true skips Vietsub server when 4K already has Vietnamese subtitle
        val embedHits = Collections.synchronizedList(ArrayList<String>())
        var includeViOn4k = true
        val transport = object : VSMOVStreamResolver.HttpTransport {
            override suspend fun get(url: String, headers: Map<String, String>, timeoutSec: Long): VSMOVStreamResolver.TransportResponse {
                embedHits.add(url)
                if (url.endsWith(".m3u8")) {
                    return VSMOVStreamResolver.TransportResponse(200, "#EXTM3U\n#EXTINF:5.0,\nhttps://cdn.streamvsmov.com/s.ts\n#EXT-X-ENDLIST", url)
                }
                val is4k = url.contains("4444111144441111")
                val subsJson = if (!is4k || includeViOn4k) {
                    """[{"code":"vie","url":"https://v1.streamvsmov.com/vi.vtt"}]"""
                } else {
                    """[{"code":"eng","url":"https://v1.streamvsmov.com/en.vtt"}]"""
                }
                val hash = if (is4k) "4444111144441111" else "eeee2222eeee2222"
                return VSMOVStreamResolver.TransportResponse(
                    200,
                    """<script>const baseUrl="https://v1.streamvsmov.com";const videoHash="$hash";const playerOptions={enableSignedUrl:false,subtitles:$subsJson};</script>""",
                    url,
                )
            }
        }
        val resolver = VSMOVStreamResolver(customHttpTransport = transport)
        val provider = VSMOVProvider(vsmovResolver = resolver)
        val ep4kPayload = """
            {
              "movieSlug": "ep-4k",
              "quality": "4K",
              "preserveLeadingSource": true,
              "sources": [
                {"serverName": "4K", "rawServerName": "4K", "episodeName": "1", "episodeSlug": "tap-1", "embed": "https://v1.streamvsmov.com/video/4444111144441111"},
                {"serverName": "Phụ Đề", "rawServerName": "Vietsub", "episodeName": "1", "episodeSlug": "tap-1", "embed": "https://v1.streamvsmov.com/video/eeee2222eeee2222"}
              ]
            }
        """.trimIndent()

        assertTrue(provider.loadLinks(ep4kPayload, true, {}, {}))
        assertTrue("Sibling Vietsub server must NOT be hit when 4K has Vietnamese sub: $embedHits", embedHits.none { it.contains("eeee2222eeee2222") })

        // When 4K lacks Vietnamese sub -> lazily resolves sibling Vietsub server!
        embedHits.clear()
        includeViOn4k = false
        val borrowedSubs = ArrayList<SubtitleFile>()
        assertTrue(provider.loadLinks(ep4kPayload, true, { borrowedSubs.add(it) }, {}))
        assertTrue("Sibling Vietsub server MUST be resolved when 4K lacks Vietnamese sub", embedHits.any { it.contains("eeee2222eeee2222") })
        assertTrue(borrowedSubs.any { it.url.endsWith("vi.vtt") })
        provider.close()
        resolver.close()

        // 3. VSMOVStreamProxy real HTTP HEAD + early TTFB streaming before 32 KB completes
        val headReceived = java.util.concurrent.atomic.AtomicBoolean(false)
        val releaseTail = CompletableDeferred<Unit>()
        val upstream = java.net.ServerSocket(0, 16, java.net.InetAddress.getByName("127.0.0.1"))
        val pngPrefix = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x00, 0x49, 0x45, 0x4E, 0x44, 0xAE.toByte(), 0x42, 0x60, 0x82.toByte(),
        )
        val tsPackets = ByteArray(188 * 20) { idx -> if (idx % 188 == 0) 0x47 else 0x11 }
        val totalLen = pngPrefix.size + tsPackets.size
        val upstreamThread = Thread {
            try {
                while (!upstream.isClosed) {
                    val s = upstream.accept()
                    Thread {
                        s.use { sock ->
                            val reqLine = sock.getInputStream().bufferedReader().readLine().orEmpty()
                            val out = sock.getOutputStream()
                            if (reqLine.startsWith("HEAD ")) {
                                headReceived.set(true)
                                out.write("HTTP/1.1 200 OK\r\nContent-Type: image/png\r\nContent-Length: $totalLen\r\nConnection: close\r\n\r\n".toByteArray())
                                out.flush()
                            } else {
                                out.write("HTTP/1.1 200 OK\r\nContent-Type: image/png\r\nContent-Length: $totalLen\r\nConnection: close\r\n\r\n".toByteArray())
                                // Send only PNG prefix (20B) + first 4 TS packets (752B) << 32 KB, then pause!
                                out.write(pngPrefix)
                                out.write(tsPackets, 0, 188 * 4)
                                out.flush()
                                runBlocking { releaseTail.await() }
                                out.write(tsPackets, 188 * 4, tsPackets.size - 188 * 4)
                                out.flush()
                            }
                        }
                    }.start()
                }
            } catch (_: Throwable) {
            }
        }.apply { isDaemon = true; start() }

        try {
            val m3u8 = "#EXTM3U\n#EXTINF:5.0,\nhttp://127.0.0.1:${upstream.localPort}/seg0.png\n#EXT-X-ENDLIST"
            val plUrl = VSMOVStreamProxy.registerPlaylist(m3u8, "http://127.0.0.1:${upstream.localPort}/master.m3u8", "https://vsmov.me/")
            val client = okhttp3.OkHttpClient()
            val segProxyUrl = client.newCall(okhttp3.Request.Builder().url(plUrl).build()).execute().use { it.body.string() }
                .lines().first { it.contains("/seg/") }

            // Verify HEAD sends real upstream HEAD
            client.newCall(okhttp3.Request.Builder().url(segProxyUrl).head().build()).execute().use { resp ->
                assertEquals(200, resp.code)
            }
            assertTrue("Proxy must send real HTTP HEAD upstream", headReceived.get())

            // Verify GET flushes 200 OK + first 0x47 sync byte BEFORE upstream sends > 1 KB!
            val firstByteDef = CompletableDeferred<Int>()
            val getJob = async(kotlinx.coroutines.Dispatchers.IO) {
                client.newCall(okhttp3.Request.Builder().url(segProxyUrl).get().build()).execute().use { resp ->
                    val stream = resp.body.byteStream()
                    val first = stream.read()
                    firstByteDef.complete(first)
                    val rest = stream.readBytes()
                    1 + rest.size
                }
            }
            assertEquals(0x47, firstByteDef.await())
            releaseTail.complete(Unit)
            assertEquals(tsPackets.size, getJob.await())
        } finally {
            releaseTail.complete(Unit)
            runCatching { upstream.close() }
            upstreamThread.join(500)
        }
    }

    @Test
    fun phase2VsmovNegativeDetailCacheStreamingSubDeserializerAndCanonicalProxySubDedup() = runBlocking {
        // 1. HTTP 200 with status:false is negative-cached with 0 repeat network hits
        val negHits = java.util.concurrent.atomic.AtomicInteger(0)
        val negAdapter = VSMOVAdapter(
            httpFetcher = { url, _, _ ->
                if (url.endsWith("/dien-vien")) {
                    NguonCApi.HttpResult(200, """{"status":true,"data":{"items":[{"name":"Actor X","slug":"actor-x","thumb_url":{}}]}}""")
                } else {
                    negHits.incrementAndGet()
                    NguonCApi.HttpResult(200, """{"status":false,"msg":"Movie not found"}""")
                }
            }
        )
        assertNull(negAdapter.getFilmDetailBundle("deleted-vsmov-slug"))
        assertNull(negAdapter.getFilmDetailBundle("deleted-vsmov-slug"))
        assertEquals("HTTP 200 status:false must be negative-cached without re-fetching", 1, negHits.get())

        // Taxonomy list cache returns identical List reference without .filterIsInstance copy
        val a1 = negAdapter.getActors()
        val a2 = negAdapter.getActors()
        assertEquals(1, a1.size)
        assertNull(a1.first().thumbUrl)
        assertTrue("Taxonomy cache hit must not copy list via filterIsInstance", a1 === a2)
        negAdapter.close()

        // 2. Streaming subtitle deserializer (map, array, string, object) + StringBuilder serialization + canonical proxy sub dedup
        val detailWithAllSubShapes = """
            {
              "status": true,
              "movie": {
                "name": "Phim Đa Phụ Đề",
                "slug": "phim-da-phu-de",
                "type": "series",
                "thumb_url": {},
                "poster_url": "bg.jpg",
                "subtitle": {"vie": "https://subs.vsmov.com/movie-vi.vtt", "eng": "https://subs.vsmov.com/movie-en.srt"},
                "episodes": [
                  {
                    "server_name": "4K",
                    "server_data": [
                      {"name": "1", "slug": "tap-1", "link_embed": "https://v1.streamvsmov.com/video/1111222233334444", "subtitles": ["https://subs.vsmov.com/ep1-vi.vtt"]}
                    ]
                  },
                  {
                    "server_name": "Vietsub",
                    "server_data": [
                      {"name": "1", "slug": "tap-1", "link_embed": "https://v2.streamvsmov.com/video/5555666677778888", "subtitles": [{"code": "vie", "url": "https://subs.vsmov.com/ep1-vi.vtt"}]}
                    ]
                  }
                ]
              }
            }
        """.trimIndent()
        val subAdapter = VSMOVAdapter(
            httpFetcher = { _, _, _ -> NguonCApi.HttpResult(200, detailWithAllSubShapes) }
        )
        val enrichment = NguonCApi(httpFetcher = { _, _, _ -> NguonCApi.HttpResult(404, "") })
        val transport = object : VSMOVStreamResolver.HttpTransport {
            override suspend fun get(url: String, headers: Map<String, String>, timeoutSec: Long): VSMOVStreamResolver.TransportResponse {
                return if (url.endsWith(".m3u8")) {
                    VSMOVStreamResolver.TransportResponse(200, "#EXTM3U\n#EXTINF:5.0,\nhttps://cdn.vsmov.com/0.ts\n#EXT-X-ENDLIST", url)
                } else {
                    val h = if (url.contains("11112222")) "1111222233334444" else "5555666677778888"
                    VSMOVStreamResolver.TransportResponse(
                        200,
                        """<script>const baseUrl="https://v1.streamvsmov.com";const videoHash="$h";const playerOptions={enableSignedUrl:false,subtitles:[{"code":"vie","url":"https://subs.vsmov.com/ep1-vi.vtt"}]};</script>""",
                        url,
                    )
                }
            }
        }
        val subResolver = VSMOVStreamResolver(customHttpTransport = transport)
        val subProvider = VSMOVProvider(vsmovAdapter = subAdapter, vsmovResolver = subResolver, enrichmentApi = enrichment)

        val seriesLoad = subProvider.load("https://vsmov.me/phim/phim-da-phu-de") as com.lagradost.cloudstream3.TvSeriesLoadResponse
        val epData = seriesLoad.episodes.first().data
        val parsedPayload = VSMOVProvider.parseVsmovLinkPayload(epData)!!
        assertEquals(3, parsedPayload.sources.first().apiSubtitles.size)

        // Resolve in non-casting (127.0.0.1 proxy) mode: identical upstream ep1-vi.vtt from API + embed must deduplicate to 1!
        val multiServerMoviePayload = """
            {
              "movieSlug": "phim-da-phu-de",
              "sources": [
                {"serverName": "4K", "rawServerName": "4K", "episodeName": "1", "episodeSlug": "tap-1", "embed": "https://v1.streamvsmov.com/video/1111222233334444", "apiSubtitles": [{"code": "vie", "url": "https://subs.vsmov.com/ep1-vi.vtt"}]},
                {"serverName": "Phụ Đề", "rawServerName": "Vietsub", "episodeName": "1", "episodeSlug": "tap-1", "embed": "https://v2.streamvsmov.com/video/5555666677778888", "apiSubtitles": [{"code": "vie", "url": "https://subs.vsmov.com/ep1-vi.vtt"}]}
              ]
            }
        """.trimIndent()
        val localEmittedSubs = Collections.synchronizedList(ArrayList<SubtitleFile>())
        assertTrue(subProvider.loadLinks(multiServerMoviePayload, isCasting = false, { localEmittedSubs.add(it) }, {}))
        assertEquals("Duplicate upstream subtitle URLs across servers must deduplicate even via 127.0.0.1 proxy", 1, localEmittedSubs.size)

        subProvider.close()
        subResolver.close()
        subAdapter.close()
        enrichment.close()
    }

    @Test
    fun vsmovExposesTheatricalRowMapsStringScoresAndNoAudioCamWithoutExternalCalls() = runBlocking {
        val hitUrls = Collections.synchronizedList(ArrayList<String>())
        val chieuRapJson = """
            {
              "status": true,
              "items": [
                {
                  "_id": 56281,
                  "name": "Jumanji: Thế Giới Đảo Chiều",
                  "origin_name": "Jumanji: Open World",
                  "slug": "jumanji-the-gioi-dao-chieu",
                  "thumb_url": "https://vsmov.me/storage/images/jumanji.jpg",
                  "quality": "HDCAM",
                  "tmdb": {"type": "movie", "id": "1260649", "vote_average": "6.9", "vote_count": 91},
                  "imdb": {"id": "tt26735127"}
                },
                {
                  "_id": 54710,
                  "name": "Phim Chưa Đánh Giá",
                  "origin_name": "Unrated Film",
                  "slug": "phim-chua-danh-gia",
                  "thumb_url": "https://vsmov.me/storage/images/unrated.jpg",
                  "tmdb": {"type": "movie", "id": "326973", "vote_average": "0.0", "vote_count": 0}
                }
              ],
              "pagination": {"totalItems": 2, "totalItemsPerPage": 24, "currentPage": 1, "totalPages": 1}
            }
        """.trimIndent()

        val enrichment = NguonCApi(
            httpFetcher = { url, _, _ ->
                hitUrls.add(url)
                NguonCApi.HttpResult(500, "")
            }
        )
        val adapter = VSMOVAdapter(
            httpFetcher = { url, _, _ ->
                hitUrls.add(url)
                NguonCApi.HttpResult(200, chieuRapJson)
            }
        )
        val provider = VSMOVProvider(vsmovAdapter = adapter, enrichmentApi = enrichment)

        assertEquals(9, provider.mainPage.size)
        val lastRow = provider.mainPage.last()
        assertEquals("Phim chiếu rạp", lastRow.name)
        assertEquals("danh-sach/chieu-rap", lastRow.data)

        val homeCards = provider.getMainPage(1, MainPageRequest(lastRow.name, lastRow.data, lastRow.horizontalImages)).items.single().list
        assertEquals(2, homeCards.size)
        assertEquals(6.9, homeCards[0].score!!.toDouble(10), 0.05)
        assertNull(homeCards[0].quality)
        // BADGE_BIT_NO_AUDIO (32) | BADGE_BIT_CAM (16) = 48 -> draws ONLY bottom-center CAM, zero false top-left Trailer pill!
        assertEquals("https://vsmov.me/storage/images/jumanji.jpg#lotus_badge=48", homeCards[0].posterUrl)
        assertTrue(com.lotusstream.NguonCParser.badgesFromMask(48).isEmpty())
        assertTrue(com.lotusstream.NguonCParser.hasCamBadge(48))

        assertNull(homeCards[1].score)
        assertEquals("https://vsmov.me/storage/images/unrated.jpg", homeCards[1].posterUrl)

        val searchCards = provider.search("jumanji", 1).items
        assertEquals(6.9, searchCards[0].score!!.toDouble(10), 0.05)
        assertTrue(
            "Must fire ZERO external TMDB/IMDb requests on VSMOV list/search: $hitUrls",
            hitUrls.none { it.contains("themoviedb") || it.contains("cinemeta") },
        )

        provider.close()
        adapter.close()
        enrichment.close()
    }

    @Test
    fun vsmovTruncatedJsonSafetyStripedSubPlaylistCoalescingAndUiHiddenTrim() = runBlocking {
        // 1. Truncated list JSON & truncated subtitle object JSON terminate cleanly with zero hang
        assertNull(VSMOVAdapter.parseListJson("""{"status":"success","data":{"items":[{"slug":"cut","tmdb":{"id":1"""))
        val truncatedDetail = """{"status":true,"movie":{"slug":"s","name":"N","subtitle":{"vie":"https://vsmov.com/a.vtt""""
        assertNull(VSMOVAdapter.parseDetailBundleJson(truncatedDetail))

        // 2. VSMOVStreamProxy striped lock coalesces concurrent /sub.m3u8 requests without java.util.function.Function
        val subHits = java.util.concurrent.atomic.AtomicInteger(0)
        val upstream = java.net.ServerSocket(0, 16, java.net.InetAddress.getByName("127.0.0.1"))
        val acceptThread = Thread {
            try {
                while (!upstream.isClosed) {
                    val s = upstream.accept()
                    s.use { sock ->
                        sock.getInputStream().bufferedReader().readLine()
                        subHits.incrementAndGet()
                        Thread.sleep(30)
                        val body = "#EXTM3U\n#EXTINF:5.0,\nhttp://127.0.0.1:${upstream.localPort}/seg0.ts\n#EXT-X-ENDLIST"
                        val bytes = body.toByteArray(Charsets.UTF_8)
                        val out = sock.getOutputStream()
                        out.write("HTTP/1.1 200 OK\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        out.write(bytes)
                        out.flush()
                    }
                }
            } catch (_: Throwable) {
            }
        }.apply { isDaemon = true; start() }

        try {
            val master = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=2000000\nhttp://127.0.0.1:${upstream.localPort}/variant_stream\n"
            val plUrl = VSMOVStreamProxy.registerPlaylist(master, "http://127.0.0.1:${upstream.localPort}/master.m3u8", "https://vsmov.me/")
            val client = okhttp3.OkHttpClient()
            val subProxyUrl = client.newCall(okhttp3.Request.Builder().url(plUrl).build()).execute().use { it.body.string() }
                .lines().first { it.contains("/sub.m3u8") }

            val bodies = coroutineScope {
                (1..4).map {
                    async(kotlinx.coroutines.Dispatchers.IO) {
                        client.newCall(okhttp3.Request.Builder().url(subProxyUrl).build()).execute().use { it.body.string() }
                    }
                }.map { it.await() }
            }
            assertTrue(bodies.all { it.contains("/seg/") })
            assertEquals("Concurrent sub-playlist materializations must coalesce to 1 upstream fetch", 1, subHits.get())
        } finally {
            runCatching { upstream.close() }
            acceptThread.join(500)
        }

        // 3. TRIM_MEMORY_UI_HIDDEN retains hot VSMOV detail cache entry
        val detailHits = java.util.concurrent.atomic.AtomicInteger(0)
        val adapter = VSMOVAdapter(
            httpFetcher = { _, _, _ ->
                detailHits.incrementAndGet()
                NguonCApi.HttpResult(200, """{"status":true,"movie":{"slug":"hot-vsmov","name":"Hot VSMOV","type":"single"}}""")
            }
        )
        assertTrue(adapter.getFilmDetailBundle("hot-vsmov") != null)
        adapter.onTrimMemory(android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
        assertTrue("Hot VSMOV detail entry must survive TRIM_MEMORY_UI_HIDDEN", adapter.getCachedFilmDetailBundle("hot-vsmov") != null)
        assertEquals(1, detailHits.get())
        adapter.close()
    }

    @Test
    fun vsmovDomainMigrationAndLegacyBookmarkCompatibility() {
        assertEquals("https://vsmov.me", VSMOVAdapter.DEFAULT_SITE_URL)
        assertEquals("https://vsmov.me/api", VSMOVAdapter.DEFAULT_API_BASE_URL)
        assertEquals("https://vsmov.me/storage/images", VSMOVAdapter.DEFAULT_IMAGE_CDN_URL)

        assertEquals("van-tuong-truyen", VSMOVAdapter.extractSlug("https://vsmov.me/phim/van-tuong-truyen"))
        assertEquals("van-tuong-truyen", VSMOVAdapter.extractSlug("https://vsmov.me/api/phim/van-tuong-truyen"))
        // Legacy vsmov.com bookmarks must still resolve seamlessly
        assertEquals("van-tuong-truyen", VSMOVAdapter.extractSlug("https://vsmov.com/phim/van-tuong-truyen"))
        assertEquals("van-tuong-truyen", VSMOVAdapter.extractSlug("https://vsmov.com/api/phim/van-tuong-truyen"))

        assertTrue(VSMOVStreamResolver.isVsmovBroadcastEmbedUrl("https://v15.streamvsmov.com/video/9eedc84c-9a6d-40f5-9ee4-1fa4cc54ce31"))
        assertTrue(VSMOVStreamResolver.isVsmovBroadcastEmbedUrl("https://v1.streamvsmov.me/video/9eedc84c-9a6d-40f5-9ee4-1fa4cc54ce31"))
    }

    @Test
    fun vsmovGatesExternalSubtitlesStrictlyToSubtitleAudioSourcesAndTagsLinks() = runBlocking {
        val multiAudioDetail = """
            {
              "status": true,
              "movie": {
                "name": "Vân Tương Truyện",
                "slug": "van-tuong-truyen",
                "type": "series",
                "poster_url": "bg.jpg",
                "subtitle": {"vie": "https://subs.vsmov.me/movie-level-vi.vtt"},
                "episodes": [
                  {
                    "server_name": "Vietsub #1",
                    "server_data": [
                      {"name": "1", "slug": "tap-1", "link_embed": "https://v15.streamvsmov.com/video/1111111111111111", "subtitles": ["https://subs.vsmov.me/ep-vi.vtt"]}
                    ]
                  },
                  {
                    "server_name": "Thuyết minh",
                    "server_data": [
                      {"name": "1", "slug": "tap-1", "link_embed": "https://v15.streamvsmov.com/video/2222222222222222", "subtitles": ["https://subs.vsmov.me/tm-leak.vtt"]}
                    ]
                  },
                  {
                    "server_name": "Lồng tiếng #1",
                    "server_data": [
                      {"name": "1", "slug": "tap-1", "link_embed": "https://v8.streamvsmov.com/video/3333333333333333", "subtitles": ["https://subs.vsmov.me/lt-leak.vtt"]}
                    ]
                  }
                ]
              }
            }
        """.trimIndent()

        val adapter = VSMOVAdapter(httpFetcher = { _, _, _ -> NguonCApi.HttpResult(200, multiAudioDetail) })
        val enrichment = NguonCApi(httpFetcher = { _, _, _ -> NguonCApi.HttpResult(404, "") })
        val transport = object : VSMOVStreamResolver.HttpTransport {
            override suspend fun get(url: String, headers: Map<String, String>, timeoutSec: Long): VSMOVStreamResolver.TransportResponse {
                if (url.endsWith(".m3u8")) {
                    return VSMOVStreamResolver.TransportResponse(200, "#EXTM3U\n#EXTINF:6.0,\nhttps://p25.streamvsmov.com/seg0.png\n#EXT-X-ENDLIST", url)
                }
                val hash = url.substringAfterLast('/')
                return VSMOVStreamResolver.TransportResponse(
                    200,
                    """<script>const baseUrl="https://v15.streamvsmov.com";const videoHash="$hash";const playerOptions={enableSignedUrl:false,subtitles:[{"code":"vie","url":"https://v15.streamvsmov.com/embed-$hash.vtt"}]};</script>""",
                    url,
                )
            }
        }
        val resolver = VSMOVStreamResolver(customHttpTransport = transport)
        val provider = VSMOVProvider(vsmovAdapter = adapter, vsmovResolver = resolver, enrichmentApi = enrichment)

        val loadResp = provider.load("https://vsmov.me/phim/van-tuong-truyen") as com.lagradost.cloudstream3.TvSeriesLoadResponse
        val episodesBySeasonName = loadResp.seasonNames.orEmpty().associate { sd ->
            sd.name to loadResp.episodes.first { it.season == sd.season }
        }

        // 1. Lồng Tiếng & Thuyết Minh episode payloads omit apiSubtitles JSON and emit 0 SubtitleFiles even if embed HTML contains subtitles!
        for (nonSubAudio in listOf("Lồng Tiếng", "Thuyết Minh")) {
            val ep = episodesBySeasonName.getValue(nonSubAudio)
            val parsed = VSMOVProvider.parseVsmovLinkPayload(ep.data)!!
            assertTrue("$nonSubAudio payload must not carry apiSubtitles", parsed.sources.single().apiSubtitles.isEmpty())

            val subs = ArrayList<SubtitleFile>()
            val links = ArrayList<ExtractorLink>()
            assertTrue(provider.loadLinks(ep.data, isCasting = false, { subs.add(it) }, { links.add(it) }))
            assertTrue("$nonSubAudio must emit ZERO subtitles: $subs", subs.isEmpty())
            assertEquals(1, links.size)
            assertEquals(VSMOVStreamResolver.EXTRACTOR_DATA_SUB_OFF, links.single().extractorData)
            assertEquals(
                VSMOVPlayerSubtitleController.VsmovLinkSubMode.SUB_OFF,
                VSMOVPlayerSubtitleController.classifyExtractorLinkMode(links.single()),
            )
        }

        // 2. Phụ Đề episode emits subtitles and tags link with EXTRACTOR_DATA_SUB_ON
        val phuDeEp = episodesBySeasonName.getValue("Phụ Đề")
        val phuDeSubs = ArrayList<SubtitleFile>()
        val phuDeLinks = ArrayList<ExtractorLink>()
        assertTrue(provider.loadLinks(phuDeEp.data, isCasting = false, { phuDeSubs.add(it) }, { phuDeLinks.add(it) }))
        assertTrue("Phụ đề must emit external subtitles", phuDeSubs.isNotEmpty())
        assertEquals(1, phuDeLinks.size)
        assertEquals(VSMOVStreamResolver.EXTRACTOR_DATA_SUB_ON, phuDeLinks.single().extractorData)
        assertEquals(
            VSMOVPlayerSubtitleController.VsmovLinkSubMode.SUB_ON,
            VSMOVPlayerSubtitleController.classifyExtractorLinkMode(phuDeLinks.single()),
        )

        provider.close()
        resolver.close()
        adapter.close()
        enrichment.close()
    }

    @Test
    fun vsmovPlayerSubtitleSyncSelectsOnlyOnSubtitleAudioAndAutoDeselectsOthersWithoutReload() {
        data class FakeSub(val name: String, val lang: String)

        val viSub = FakeSub("Tiếng Việt", "vi")
        val enSub = FakeSub("Tiếng Anh", "en")
        var prefAutoSelect: String? = "vi"
        var playerActiveSub: FakeSub? = null
        var generatorSelectedSub: FakeSub? = null
        var availableSubs: MutableList<FakeSub> = mutableListOf()
        var reloadCount = 0

        val host = object : VSMOVPlayerSubtitleController.SubtitleSyncEngine.HostBridge<FakeSub> {
            override fun getPreferredAutoSelectLang(): String? = prefAutoSelect
            override fun setPreferredAutoSelectLang(lang: String?) {
                prefAutoSelect = lang
            }
            override fun getCurrentPreferredSubtitle(): FakeSub? = playerActiveSub
            override fun setGeneratorSelectedSubtitle(sub: FakeSub?) {
                generatorSelectedSub = sub
            }
            override fun applyPlayerPreferredSubtitle(sub: FakeSub?): Boolean {
                playerActiveSub = sub
                return false // IS_ACTIVE in-place DefaultTrackSelector update (zero reload)
            }
            override fun reloadPlayerForLateSubtitle() {
                reloadCount++
            }
            override fun getAvailableSubtitles(): Collection<FakeSub> = availableSubs
        }

        val engine = VSMOVPlayerSubtitleController.SubtitleSyncEngine<FakeSub>(
            initialUserAutoSelectLang = prefAutoSelect,
            subNameOf = { it.name },
            subLangOf = { it.lang },
        )

        // 1. Movie starts playing "VSMOV - Lồng tiếng" first while "VSMOV - Phụ đề" resolves in background:
        //    must pause auto-select, keep subtitles OFF, and cause 0 reloads when background .vtt arrives!
        engine.sync(
            linkIdentity = "VSMOV - Lồng tiếng|http://127.0.0.1:43841/pl.m3u8?id=lt",
            mode = VSMOVPlayerSubtitleController.VsmovLinkSubMode.SUB_OFF,
            trigger = VSMOVPlayerSubtitleController.SyncTrigger.PLAYER_ATTACHED,
            host = host,
        )
        assertEquals("", prefAutoSelect)
        assertNull(playerActiveSub)
        assertNull(generatorSelectedSub)

        availableSubs.add(enSub)
        availableSubs.add(viSub)
        engine.sync(
            linkIdentity = "VSMOV - Lồng tiếng|http://127.0.0.1:43841/pl.m3u8?id=lt",
            mode = VSMOVPlayerSubtitleController.VsmovLinkSubMode.SUB_OFF,
            trigger = VSMOVPlayerSubtitleController.SyncTrigger.SUBS_UPDATED,
            host = host,
        )
        assertNull("Background subtitle arrival during Lồng tiếng must NOT enable subtitles", playerActiveSub)
        assertEquals(0, reloadCount)

        // 2. User switches in-player to "VSMOV - Phụ đề": automatically selects Tiếng Việt and restores preference!
        engine.sync(
            linkIdentity = "VSMOV - Phụ đề|http://127.0.0.1:43841/pl.m3u8?id=pd",
            mode = VSMOVPlayerSubtitleController.VsmovLinkSubMode.SUB_ON,
            trigger = VSMOVPlayerSubtitleController.SyncTrigger.PLAYER_ATTACHED,
            host = host,
        )
        assertEquals("vi", prefAutoSelect)
        assertEquals(viSub, playerActiveSub)
        assertEquals(viSub, generatorSelectedSub)
        assertEquals(0, reloadCount)

        // 3. User switches in-player to "VSMOV - Thuyết minh": automatically deselects subtitles in-place (0 reloads)!
        engine.sync(
            linkIdentity = "VSMOV - Thuyết minh|http://127.0.0.1:43841/pl.m3u8?id=tm",
            mode = VSMOVPlayerSubtitleController.VsmovLinkSubMode.SUB_OFF,
            trigger = VSMOVPlayerSubtitleController.SyncTrigger.PLAYER_ATTACHED,
            host = host,
        )
        assertNull("Switching to Thuyết minh must auto-deselect subtitles", playerActiveSub)
        assertNull(generatorSelectedSub)
        assertEquals("", prefAutoSelect)
        assertEquals(0, reloadCount)

        // 4. Even if user previously had empty subs_auto_select, switching back to "VSMOV - Phụ đề" selects Tiếng Việt!
        val engineFromEmptyPref = VSMOVPlayerSubtitleController.SubtitleSyncEngine<FakeSub>(
            initialUserAutoSelectLang = "",
            subNameOf = { it.name },
            subLangOf = { it.lang },
        )
        prefAutoSelect = ""
        playerActiveSub = null
        generatorSelectedSub = null
        engineFromEmptyPref.sync(
            linkIdentity = "VSMOV - Phụ đề|http://127.0.0.1:43841/pl.m3u8?id=pd2",
            mode = VSMOVPlayerSubtitleController.VsmovLinkSubMode.SUB_ON,
            trigger = VSMOVPlayerSubtitleController.SyncTrigger.PLAYER_ATTACHED,
            host = host,
        )
        assertEquals(viSub, playerActiveSub)
        assertEquals(viSub, generatorSelectedSub)

        // 5. Switching to a non-VSMOV link restores saved auto-select language without mutating player tracks
        engine.sync(
            linkIdentity = "OtherSource|https://example.com/master.m3u8",
            mode = VSMOVPlayerSubtitleController.VsmovLinkSubMode.NOT_VSMOV,
            trigger = VSMOVPlayerSubtitleController.SyncTrigger.PLAYER_ATTACHED,
            host = host,
        )
        assertEquals("vi", prefAutoSelect)
    }
}
