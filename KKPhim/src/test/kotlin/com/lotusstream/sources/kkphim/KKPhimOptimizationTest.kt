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

        // Single-movie prewarm check: seriesOnly=true must NOT fire TMDB requests for phim-le-thieu-lang
        requestedUrls.clear()
        enrichmentApi.prewarmExternalMetaBySlug(
            "https://kkphim1.com/phim/phim-le-thieu-lang",
            sourceSiteUrl = adapter.siteUrl,
            sourceApiBaseUrl = adapter.apiBaseUrl,
            seriesOnly = true,
        )
        kotlinx.coroutines.delay(50)
        assertTrue("Movie hint must not prewarm TMDB when seriesOnly=true", requestedUrls.none { it.contains("themoviedb.org") })

        // Series load(): prewarms TMDB 219246 + loads detail
        val loaded = provider.load("https://kkphim1.com/phim/khi-cuoc-doi-cho-ban-qua-quyt") as TvSeriesLoadResponse
        assertEquals("https://kkphim1.com/phim/khi-cuoc-doi-cho-ban-qua-quyt", loaded.url)
        assertTrue(requestedUrls.any { it.contains("api.themoviedb.org/3/tv/219246") })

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
            resolver.close()
        } finally {
            runCatching { upstreamServer.close() }
            acceptThread.join(500)
        }
    }
}
