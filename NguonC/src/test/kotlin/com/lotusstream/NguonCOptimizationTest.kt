package com.lotusstream

import coil3.ComponentRegistry
import coil3.Image
import coil3.ImageLoader
import coil3.decode.DataSource
import coil3.intercept.Interceptor
import coil3.request.ImageRequest
import coil3.request.ImageResult
import coil3.request.Options
import coil3.request.SuccessResult
import coil3.size.Size
import com.lagradost.cloudstream3.AnimeSearchResponse
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.MovieLoadResponse
import com.lagradost.cloudstream3.MovieSearchResponse
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.TvSeriesSearchResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.newMovieSearchResponse
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

class NguonCOptimizationTest {

    @After
    fun tearDown() {
        LocalHlsProxy.customClientOverride = null
        LocalHlsProxy.stop()
    }

    @Test
    fun posterBadgeOverlayPreservesOriginalHttpsUrlAndNeverStartsLocalProxy() {
        LocalHlsProxy.stop()
        val cdnUrl = "https://phim.nguonc.com/public/images/Film/thumb.webp"
        val mask = NguonCParser.computePosterBadgeMask("Lồng tiếng + Vietsub", "Hoàn tất (12/12)")

        val badgedUrl = PosterBadgeOverlay.buildPosterUrl(cdnUrl, mask)
        assertEquals("https://phim.nguonc.com/public/images/Film/thumb.webp#lotus_badge=5", badgedUrl)
        assertFalse("LocalHlsProxy must not start for poster URLs", LocalHlsProxy.isRunning())

        val parsed = PosterBadgeOverlay.parseBadgeUrl(badgedUrl)
        assertNotNull(parsed)
        assertEquals(cdnUrl, parsed!!.cleanUrl)
        assertEquals(5, parsed.badgeMask)

        assertNull(PosterBadgeOverlay.parseBadgeUrl(cdnUrl))
        assertNull(PosterBadgeOverlay.parseBadgeUrl("https://example.com/a.jpg#other_fragment=1"))
        assertNull(PosterBadgeOverlay.parseBadgeUrl(12345))
    }

    @Test
    fun coilInterceptorStripsLotusBadgeFragmentForOriginalCdnCaching() = runBlocking {
        val interceptor = PosterBadgeOverlay.LotusBadgeCoilInterceptor(
            pluginId = "nguonc",
            marker = "${PosterBadgeOverlay.INTERCEPTOR_MARKER_PREFIX}nguonc",
        )
        val rawUrl = "https://phim.nguonc.com/public/images/Film/poster.webp#lotus_badge=3"
        val stubContext = android.content.ContextWrapper(null)
        val initialRequest = ImageRequest.Builder(stubContext)
            .data(rawUrl)
            .build()

        var downstreamData: Any? = null
        val fakeImage = object : Image {
            override val size: Long = 1024L
            override val width: Int = 336
            override val height: Int = 504
            override val shareable: Boolean = true
            override fun draw(canvas: android.graphics.Canvas) {}
        }

        val fakeChain = object : Interceptor.Chain {
            private var currentReq: ImageRequest = initialRequest
            override val request: ImageRequest get() = currentReq
            override val size: Size = Size.ORIGINAL
            override fun withRequest(request: ImageRequest): Interceptor.Chain {
                currentReq = request
                return this
            }
            override fun withSize(size: Size): Interceptor.Chain = this
            override suspend fun proceed(): ImageResult {
                downstreamData = currentReq.data
                return SuccessResult(
                    image = fakeImage,
                    request = currentReq,
                    dataSource = DataSource.NETWORK,
                )
            }
        }

        val res = interceptor.intercept(fakeChain)
        assertTrue(res is SuccessResult)
        assertEquals("https://phim.nguonc.com/public/images/Film/poster.webp", downstreamData)
    }

    @Test
    fun listAndSearchPrioritizeWebpMinimizeFieldsPreserveBookmarksAndSkipProxy() = runBlocking {
        LocalHlsProxy.stop()
        val listJson = """
            {
              "status": "success",
              "cat": {"name": "Phim bộ", "title": "Phim bộ", "slug": "phim-bo"},
              "paginate": {"current_page": 1, "total_page": 5, "total_items": 50, "items_per_page": 10},
              "items": [
                {
                  "name": "Trò Chơi Con Mực",
                  "slug": "tro-choi-con-muc",
                  "original_name": "Squid Game",
                  "thumb_url": "https://phim.nguonc.com/public/images/Film/squid.png",
                  "thumb_url_webp": "https://phim.nguonc.com/public/images/Film/squid.webp",
                  "poster_url": "https://phim.nguonc.com/public/images/Film/squid-bg.png",
                  "poster_url_webp": "https://phim.nguonc.com/public/images/Film/squid-bg.webp",
                  "year": 2024,
                  "quality": "HD",
                  "total_episodes": 8,
                  "current_episode": "Hoàn tất (8/8)",
                  "language": "Vietsub + Thuyết minh",
                  "tmdb": {"type": "tv", "id": 93405, "season": 2}
                }
              ]
            }
        """.trimIndent()

        val apiCalls = AtomicInteger(0)
        val api = NguonCApi(
            httpFetcher = { url, _, _ ->
                apiCalls.incrementAndGet()
                NguonCApi.HttpResult(200, listJson)
            }
        )
        val provider = NguonCProvider(api = api)

        // 1. Home Page catalog (`fromSearch = false`): WebP vertical poster, no year, no otherName, no origin_name in title
        val homeResp = provider.getMainPage(1, MainPageRequest("Phim bộ", "films/danh-sach/phim-bo", false))
        assertFalse("LocalHlsProxy must stay stopped on getMainPage", LocalHlsProxy.isRunning())
        assertEquals(1, homeResp.items.first().list.size)
        val homeCard = homeResp.items.first().list.first() as AnimeSearchResponse
        assertEquals("Trò Chơi Con Mực", homeCard.name)
        assertEquals("https://phim.nguonc.com/phim/tro-choi-con-muc", homeCard.url)
        assertNull("year must not be populated on list cards", homeCard.year)
        assertNull("otherName must not be populated on AnimeSearchResponse", homeCard.otherName)
        assertEquals(
            "https://phim.nguonc.com/public/images/Film/squid.webp#lotus_badge=6",
            homeCard.posterUrl,
        )
        assertEquals(mapOf("Referer" to "https://phim.nguonc.com/"), homeCard.posterHeaders)

        // 2. Search (`fromSearch = true`): includes original_name in display title `"Tên Việt (Tên gốc)"`
        val searchList = provider.search("squid", 1)
        assertFalse("LocalHlsProxy must stay stopped on search", LocalHlsProxy.isRunning())
        val searchCard = searchList.items.first()
        assertEquals("Trò Chơi Con Mực (Squid Game)", searchCard.name)
        assertNull(extractYear(searchCard))

        // 3. Detail page prioritizes WebP for both vertical poster and horizontal backdrop, and preserves bookmark slug extraction
        val detailJson = """
            {
              "status": "success",
              "movie": {
                "name": "Phim Lẻ Mẫu",
                "slug": "phim-le-mau",
                "original_name": "Sample Movie",
                "thumb_url": "https://phim.nguonc.com/thumb.png",
                "thumb_url_webp": "https://phim.nguonc.com/thumb.webp",
                "poster_url": "https://phim.nguonc.com/backdrop.png",
                "poster_url_webp": "https://phim.nguonc.com/backdrop.webp",
                "year": "2025",
                "total_episodes": 1,
                "current_episode": "Full",
                "episodes": [
                  {"server_name": "Vietsub #1", "items": [{"name": "Full", "slug": "full", "embed": "https://embed.streamc.xyz/embed.php?hash=abc"}]}
                ]
              }
            }
        """.trimIndent()
        val detailApi = NguonCApi(
            httpFetcher = { url, _, _ ->
                if (url.contains("/film/phim-le-mau")) NguonCApi.HttpResult(200, detailJson)
                else NguonCApi.HttpResult(404, "")
            }
        )
        val detailProvider = NguonCProvider(api = detailApi)
        val loaded = detailProvider.load("https://phim.nguonc.com/phim/phim-le-mau") as MovieLoadResponse
        assertEquals("https://phim.nguonc.com/thumb.webp", loaded.posterUrl)
        assertEquals("https://phim.nguonc.com/backdrop.webp", loaded.backgroundPosterUrl)
        assertEquals("https://phim.nguonc.com/phim/phim-le-mau", loaded.url)

        detailProvider.close()
        detailApi.close()
        provider.close()
        api.close()
    }

    @Test
    fun packedTmdbHintAndInFlightListCoalescingWithoutTier2ListCache() = runBlocking {
        val packed = NguonCApi.packTmdbHint(
            tmdbId = 1399,
            likelyIsSeries = true,
            tmdbType = "tv",
            tmdbSeason = 4,
        )
        assertEquals(1399, NguonCApi.unpackTmdbId(packed))
        assertTrue(NguonCApi.unpackIsSeries(packed))
        assertEquals("tv", NguonCApi.unpackTmdbType(packed))
        assertEquals(4, NguonCApi.unpackTmdbSeason(packed))

        val listJson = """{"status":"success","paginate":{"current_page":1,"total_page":2},"items":[{"slug":"a","name":"A"}]}"""
        val detailJson = """{"status":"success","movie":{"slug":"a","name":"A","total_episodes":1,"current_episode":"Full"}}"""
        val listHits = AtomicInteger(0)
        val detailHits = AtomicInteger(0)

        val api = NguonCApi(
            httpFetcher = { url, _, _ ->
                if (url.contains("/films/")) {
                    listHits.incrementAndGet()
                    delay(40)
                    NguonCApi.HttpResult(200, listJson)
                } else {
                    detailHits.incrementAndGet()
                    NguonCApi.HttpResult(200, detailJson)
                }
            }
        )

        // Concurrent identical list calls coalesce into 1 HTTP call
        coroutineScope {
            val d1 = async { api.getLatestFilms(1) }
            val d2 = async { api.getLatestFilms(1) }
            assertNotNull(d1.await())
            assertNotNull(d2.await())
        }
        assertEquals(1, listHits.get())

        // Subsequent direct API list call is NOT duplicated in metadataCache (PreparedCatalogPageCache owns list caching)
        assertNotNull(api.getLatestFilms(1))
        assertEquals(2, listHits.get())

        // Detail endpoint IS cached in metadataCache
        assertNotNull(api.getFilmDetail("a"))
        assertNotNull(api.getFilmDetail("a"))
        assertEquals(1, detailHits.get())

        api.close()
    }

    private fun extractYear(card: SearchResponse): Int? =
        (card as? AnimeSearchResponse)?.year
            ?: (card as? MovieSearchResponse)?.year
            ?: (card as? TvSeriesSearchResponse)?.year

    @Test
    fun compactTenItemPageTriggersEarlyTwoPagePrefetchAtPage2() = runBlocking {
        val cache = PreparedCatalogPageCache()
        val helperProvider = NguonCProvider()
        val loadedPages = Collections.synchronizedList(ArrayList<Int>())

        suspend fun loadFakeTenItemPage(p: Int): PreparedCatalogPageCache.PreparedPage {
            loadedPages.add(p)
            val items = (1..10).map { idx ->
                helperProvider.newMovieSearchResponse(
                    name = "Film $p-$idx",
                    url = "https://phim.nguonc.com/phim/f-$p-$idx",
                    type = TvType.Movie,
                )
            }
            return PreparedCatalogPageCache.PreparedPage(items = items, hasNext = p < 5)
        }

        // Page 1 (Home burst): 0 prefetches
        val p1 = cache.getOrLoad("cat|phim-bo|1", 60_000L) { loadFakeTenItemPage(1) }!!
        cache.scheduleAdaptivePrefetch(
            streamNamespace = "cat|phim-bo",
            currentPage = 1,
            hasNext = p1.hasNext,
            ttlMs = 60_000L,
            currentItemCount = p1.items.size,
            pageKeyBuilder = { "cat|phim-bo|$it" },
            pageLoader = ::loadFakeTenItemPage,
        )
        delay(80)
        assertEquals(listOf(1), loadedPages.toList())

        // Page 2 with 10 items/page: automatically prefetches page 3 AND chains page 4!
        val p2 = cache.getOrLoad("cat|phim-bo|2", 60_000L) { loadFakeTenItemPage(2) }!!
        cache.scheduleAdaptivePrefetch(
            streamNamespace = "cat|phim-bo",
            currentPage = 2,
            hasNext = p2.hasNext,
            ttlMs = 60_000L,
            currentItemCount = p2.items.size,
            pageKeyBuilder = { "cat|phim-bo|$it" },
            pageLoader = ::loadFakeTenItemPage,
        )
        delay(150)
        assertTrue("Expected pages 3 and 4 prefetched for 10-item catalog, got $loadedPages", loadedPages.containsAll(listOf(1, 2, 3, 4)))
        helperProvider.close()
        cache.close()
    }

    @Test
    fun tmdbEnrichmentOmitsAggregateCreditsLimitsTo10PrioritizesPhotosAndNeverSearchesWithoutTmdbId() = runBlocking {
        val requestedUrls = Collections.synchronizedList(ArrayList<String>())
        val viCastJson = (0 until 15).joinToString(",") { idx ->
            val name = if (idx == 1) "이정재" else "Diễn viên $idx"
            val profile = if (idx == 0) "null" else "\"/p_$idx.jpg\""
            """{"id":${500 + idx},"name":"$name","character":"Vai $idx","profile_path":$profile,"order":$idx}"""
        }
        val enCastJson = """{"id":501,"name":"Lee Jung-jae","character":"Seong Gi-hun","profile_path":"/p_1.jpg","order":1}"""

        val api = NguonCApi(
            httpFetcher = { url, _, _ ->
                requestedUrls.add(url)
                when {
                    url.contains("/film/squid-game") -> NguonCApi.HttpResult(
                        200,
                        """
                        {
                          "status": "success",
                          "movie": {
                            "name": "Trò Chơi Con Mực",
                            "slug": "squid-game",
                            "total_episodes": 8,
                            "current_episode": "Tập 2",
                            "tmdb": {"type": "tv", "id": 93405, "season": 1},
                            "episodes": [{"server_name": "Vietsub", "items": [
                              {"name": "1", "slug": "tap-1", "embed": "https://embed.streamc.xyz/1"},
                              {"name": "2", "slug": "tap-2", "embed": "https://embed.streamc.xyz/2"}
                            ]}]
                          }
                        }
                        """.trimIndent(),
                    )
                    url.contains("/film/no-id-film") -> NguonCApi.HttpResult(
                        200,
                        """
                        {
                          "status": "success",
                          "movie": {
                            "name": "Phim Không ID",
                            "slug": "no-id-film",
                            "total_episodes": 1,
                            "current_episode": "Full",
                            "casts": "${(1..14).joinToString(", ") { "DV $it" }}",
                            "episodes": [{"server_name": "Vietsub", "items": [{"name": "Full", "slug": "full", "embed": "https://embed.streamc.xyz/f"}]}]
                          }
                        }
                        """.trimIndent(),
                    )
                    url.contains("/tv/93405?") && url.contains("language=vi-VN") -> NguonCApi.HttpResult(
                        200,
                        """{"id":93405,"name":"Squid Game","vote_average":7.9,"vote_count":14000,"seasons":[{"season_number":1,"episode_count":8}],"credits":{"cast":[$viCastJson]}}""",
                    )
                    url.contains("/tv/93405/credits?") && url.contains("language=en-US") -> NguonCApi.HttpResult(
                        200,
                        """{"id":93405,"cast":[$enCastJson]}""",
                    )
                    url.contains("/tv/93405/season/1") -> NguonCApi.HttpResult(
                        200,
                        """{"id":1,"season_number":1,"episodes":[{"episode_number":1,"name":"Đèn Đỏ, Đèn Xanh"}]}""",
                    )
                    else -> NguonCApi.HttpResult(404, "")
                }
            }
        )
        val provider = NguonCProvider(api = api)

        // 1. TV Series with tmdbId + Hangul actor:
        //    - Uses append_to_response=credits,content_ratings (NO aggregate_credits)
        //    - Uses /tv/93405/credits?language=en-US for Latin script fallback
        //    - Caps cast to 10 and moves photo-bearing Lee Jung-jae ahead of photo-less order-0 actor
        val seriesResp = provider.load("https://phim.nguonc.com/phim/squid-game")!!
        assertTrue(requestedUrls.none { it.contains("aggregate_credits") })
        assertTrue(requestedUrls.any { it.contains("/tv/93405/credits?") && it.contains("language=en-US") })
        val actors = seriesResp.actors.orEmpty()
        assertEquals(10, actors.size)
        assertTrue(!actors.first().actor.image.isNullOrBlank())
        assertEquals("Lee Jung-jae", actors.first().actor.name)
        assertEquals("Diễn viên 0", actors.last().actor.name)
        assertNull(actors.last().actor.image)

        // 2. Film without tmdbId: ZERO /search requests, fallback CSV cast capped at 10
        requestedUrls.clear()
        val noIdResp = provider.load("https://phim.nguonc.com/phim/no-id-film")!!
        assertTrue("Must not call TMDB /search when tmdbId is missing: $requestedUrls", requestedUrls.none { it.contains("themoviedb.org") })
        assertEquals(10, noIdResp.actors.orEmpty().size)

        provider.close()
        api.close()
    }

    @Test
    fun loadLinksDecodesPrimarySourceFirstWithoutTouchingBackupUnlessPrimaryFails() = runBlocking {
        val hitUrls = Collections.synchronizedList(ArrayList<String>())
        val transportPrimaryOk = object : NguonCResolver.HttpTransport {
            override suspend fun get(url: String, headers: Map<String, String>, timeoutSec: Long): NguonCResolver.TransportResponse {
                hitUrls.add(url)
                return NguonCResolver.TransportResponse(
                    200,
                    "#EXTM3U\n#EXTINF:5.0,\nhttps://cdn.streamc.xyz/seg0.ts\n#EXT-X-ENDLIST",
                    url,
                )
            }

            override suspend fun postJson(url: String, jsonBody: String, headers: Map<String, String>, timeoutSec: Long): NguonCResolver.TransportResponse {
                hitUrls.add("POST:$url")
                return NguonCResolver.TransportResponse(
                    200,
                    """{"preissued":{"playlist":"https://cdn.streamc.xyz/master-primary.m3u8"}}""",
                    url,
                )
            }
        }

        val providerOk = NguonCProvider(resolver = NguonCResolver(customHttpTransport = transportPrimaryOk))
        val multiPayload = NguonCParser.serializeFilmLinkPayload(
            movieSlug = "phim-test",
            quality = "FHD",
            sources = listOf(
                FilmServerSource("Lồng Tiếng", "Full", "full", embed = "https://embed.streamc.xyz/embed.php?hash=primary111"),
                FilmServerSource("Vietsub", "Full", "full", embed = "https://embed.streamc.xyz/embed.php?hash=backup222"),
            ),
        )
        val emittedOk = ArrayList<com.lagradost.cloudstream3.utils.ExtractorLink>()
        assertTrue(providerOk.loadLinks(multiPayload, true, {}, { emittedOk.add(it) }))
        assertEquals(1, emittedOk.size)
        assertTrue("Backup server must NOT be decoded when primary succeeds: $hitUrls", hitUrls.none { it.contains("backup222") })
        providerOk.close()

        // Now simulate primary failing -> lazy fallback to backup222
        hitUrls.clear()
        val transportFallback = object : NguonCResolver.HttpTransport {
            override suspend fun get(url: String, headers: Map<String, String>, timeoutSec: Long): NguonCResolver.TransportResponse {
                hitUrls.add(url)
                return if (url.contains("primary")) {
                    NguonCResolver.TransportResponse(404, "", url)
                } else {
                    NguonCResolver.TransportResponse(
                        200,
                        "#EXTM3U\n#EXTINF:5.0,\nhttps://cdn.streamc.xyz/seg0.ts\n#EXT-X-ENDLIST",
                        url,
                    )
                }
            }

            override suspend fun postJson(url: String, jsonBody: String, headers: Map<String, String>, timeoutSec: Long): NguonCResolver.TransportResponse {
                hitUrls.add("POST:$url")
                return if (url.contains("primary111")) {
                    NguonCResolver.TransportResponse(500, "", url)
                } else {
                    NguonCResolver.TransportResponse(
                        200,
                        """{"preissued":{"playlist":"https://cdn.streamc.xyz/master-backup.m3u8"}}""",
                        url,
                    )
                }
            }
        }
        val providerFallback = NguonCProvider(resolver = NguonCResolver(customHttpTransport = transportFallback))
        val emittedFallback = ArrayList<com.lagradost.cloudstream3.utils.ExtractorLink>()
        assertTrue(providerFallback.loadLinks(multiPayload, true, {}, { emittedFallback.add(it) }))
        assertEquals(1, emittedFallback.size)
        assertTrue(hitUrls.any { it.contains("backup222") })
        providerFallback.close()
    }

    @Test
    fun cancellingLastWaiterCancelsInFlightRequestAndProxyRestartsCleanly() = runBlocking {
        val started = kotlinx.coroutines.CompletableDeferred<Unit>()
        val underlyingCancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        val neverFinish = kotlinx.coroutines.CompletableDeferred<NguonCApi.HttpResult>()

        val api = NguonCApi(
            httpFetcher = { _, _, _ ->
                started.complete(Unit)
                try {
                    neverFinish.await()
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    underlyingCancelled.set(true)
                    throw ce
                }
            }
        )

        val searchJob = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).async {
            api.searchFilms("cancelled-query", 1)
        }
        started.await()
        searchJob.cancel()
        runCatching { searchJob.await() }
        delay(50)
        assertTrue("Cancelling last waiter must cancel underlying in-flight coroutine", underlyingCancelled.get())
        api.close()

        // Verify LocalHlsProxy stop -> unbindApplicationContext -> start lifecycle
        val p1 = LocalHlsProxy.start()
        assertTrue(p1 > 0)
        LocalHlsProxy.stop()
        FastHttpClient.unbindApplicationContext()
        assertFalse(LocalHlsProxy.isRunning())
        val p2 = LocalHlsProxy.start()
        assertTrue(p2 > 0)
        LocalHlsProxy.stop()
    }

    @Test
    fun nguonCLoadLinksEmitsDirectHttpsWhenCastingAndReusesKeepAliveLoopbackWhenLocal() = runBlocking {
        LocalHlsProxy.stop()
        val postHits = Collections.synchronizedList(ArrayList<String>())
        val transport = object : NguonCResolver.HttpTransport {
            override suspend fun get(url: String, headers: Map<String, String>, timeoutSec: Long): NguonCResolver.TransportResponse {
                if (url.contains("fail")) return NguonCResolver.TransportResponse(404, "", url)
                return NguonCResolver.TransportResponse(
                    200,
                    "#EXTM3U\n#EXTINF:5.0,\nhttps://cdn.streamc.xyz/seg0.png\n#EXT-X-ENDLIST",
                    url,
                )
            }

            override suspend fun postJson(url: String, jsonBody: String, headers: Map<String, String>, timeoutSec: Long): NguonCResolver.TransportResponse {
                postHits.add(url)
                if (url.contains("fail")) return NguonCResolver.TransportResponse(404, "", url)
                return NguonCResolver.TransportResponse(
                    200,
                    """{"preissued":{"playlist":"https://cdn.streamc.xyz/master-cast.m3u8"}}""",
                    url,
                )
            }
        }

        val provider = NguonCProvider(resolver = NguonCResolver(customHttpTransport = transport))
        // Two sources sharing the exact same m3u8 field with different embed fields -> deduplicated by "m3u8:<url>"
        val dupM3u8Payload = NguonCParser.serializeFilmLinkPayload(
            movieSlug = "dup-m3u8",
            quality = "FHD",
            sources = listOf(
                FilmServerSource("Lồng Tiếng", "Full", "full", embed = "https://embed.streamc.xyz/embed.php?hash=fail_a", m3u8 = "https://embed.streamc.xyz/embed.php?hash=shared"),
                FilmServerSource("Vietsub", "Full", "full", embed = "https://embed.streamc.xyz/embed.php?hash=should_be_deduped_b", m3u8 = "https://embed.streamc.xyz/embed.php?hash=shared"),
            ),
        )
        assertFalse(provider.loadLinks(dupM3u8Payload, true, {}, {}))
        assertTrue("Second source sharing m3u8 key must be deduplicated: $postHits", postHits.none { it.contains("should_be_deduped_b") })

        val streamCPayload = NguonCParser.serializeFilmLinkPayload(
            movieSlug = "cast-streamc",
            quality = "FHD",
            sources = listOf(
                FilmServerSource("Vietsub", "Full", "full", embed = "https://embed.streamc.xyz/embed.php?hash=cast111"),
            ),
        )
        // 1. Casting mode: returns direct HTTPS URL without starting LocalHlsProxy
        val castLinks = ArrayList<com.lagradost.cloudstream3.utils.ExtractorLink>()
        assertTrue(provider.loadLinks(streamCPayload, true, {}, { castLinks.add(it) }))
        assertEquals("https://cdn.streamc.xyz/master-cast.m3u8", castLinks.single().url)
        assertFalse("LocalHlsProxy must stay stopped when casting", LocalHlsProxy.isRunning())

        // 2. Local ExoPlayer mode: uses 127.0.0.1 Keep-Alive proxy across back-to-back playlist fetches on 1 socket
        val localLinks = ArrayList<com.lagradost.cloudstream3.utils.ExtractorLink>()
        assertTrue(provider.loadLinks(streamCPayload, false, {}, { localLinks.add(it) }))
        val proxyUrl = localLinks.single().url
        assertTrue(proxyUrl.startsWith("http://127.0.0.1:"))
        assertTrue(localLinks.single().headers.isEmpty())

        val okClient = okhttp3.OkHttpClient()
        val firstRespHeader = okClient.newCall(okhttp3.Request.Builder().url(proxyUrl).build()).execute().use { resp ->
            assertEquals(200, resp.code)
            assertTrue(resp.body.string().contains("/seg/"))
            resp.header("Connection").orEmpty()
        }
        assertEquals("keep-alive", firstRespHeader.lowercase())
        val secondBody = okClient.newCall(okhttp3.Request.Builder().url(proxyUrl).build()).execute().use { it.body.string() }
        assertTrue(secondBody.startsWith("#EXTM3U"))

        // 3. Pipelining / framing safety: non-zero Content-Length on GET forces Connection: close so body bytes never bleed into a subsequent request
        val port = java.net.URI(proxyUrl).port
        java.net.Socket("127.0.0.1", port).use { rawSock ->
            rawSock.soTimeout = 3000
            val pathAndQuery = proxyUrl.substringAfter("127.0.0.1:$port")
            val rawReq = "GET $pathAndQuery HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nContent-Length: 5\r\nConnection: keep-alive\r\n\r\nHELLO"
            rawSock.getOutputStream().write(rawReq.toByteArray(java.nio.charset.StandardCharsets.US_ASCII))
            rawSock.getOutputStream().flush()
            val rawResp = String(rawSock.getInputStream().readBytes(), java.nio.charset.StandardCharsets.UTF_8)
            assertTrue("Must downgrade to Connection: close when request carries unexpected body", rawResp.contains("Connection: close", ignoreCase = true))
        }

        provider.close()
    }

    @Test
    fun waiterCountKeepsSharedFlightAliveUntilLastForegroundCallerCancelsAndProtectsPrefetch() = runBlocking {
        val started = kotlinx.coroutines.CompletableDeferred<Unit>()
        val release = kotlinx.coroutines.CompletableDeferred<NguonCApi.HttpResult>()
        val flightCancelled = java.util.concurrent.atomic.AtomicBoolean(false)

        val api = NguonCApi(
            httpFetcher = { _, _, _ ->
                started.complete(Unit)
                try {
                    release.await()
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    flightCancelled.set(true)
                    throw ce
                }
            }
        )

        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default)
        val caller1 = scope.async { api.searchFilms("shared-waiter", 1) }
        started.await()
        val caller2 = scope.async { api.searchFilms("shared-waiter", 1) }
        delay(25)

        // Cancel caller 1 while caller 2 is still waiting -> underlying HTTP request MUST stay alive!
        caller1.cancel()
        runCatching { caller1.await() }
        delay(35)
        assertFalse("Shared flight must NOT cancel while caller2 is still waiting", flightCancelled.get())

        release.complete(NguonCApi.HttpResult(200, """{"status":"success","items":[{"slug":"ok","name":"OK"}]}"""))
        val res2 = caller2.await()
        assertNotNull(res2)
        assertEquals("ok", res2?.items?.single()?.slug)
        api.close()
    }

    @Test
    fun topLeftFlushBadgesBottomCenterCamAndZeroExternalCallsOnListScore() = runBlocking {
        // 1. Flyweight Score pool returns identical pre-allocated instances with zero boxing
        val s1 = NguonCParser.scoreFrom10Fast(7.91)
        val s2 = NguonCParser.scoreFrom10Fast(7.89)
        assertNotNull(s1)
        assertTrue("Flyweight Score pool must reuse identical instance for 7.9", s1 === s2)
        assertEquals(7.9, s1!!.toDouble(10), 0.05)
        assertNull(NguonCParser.scoreFrom10Fast(0.0))
        assertNull(NguonCParser.scoreFrom10Fast(-1.0))

        // 2. Fast zero-Regex CAM detector + bitmask composition
        assertTrue(NguonCParser.hasCamQualityFast("HDCAM", "Full"))
        assertTrue(NguonCParser.hasCamQualityFast("HD-CAM", null))
        assertTrue(NguonCParser.hasCamQualityFast("CamRip", null))
        assertTrue(NguonCParser.hasCamQualityFast("HD", "Full CAM"))
        assertTrue(NguonCParser.hasCamQualityFast("HDTC", null))
        assertTrue(NguonCParser.hasCamQualityFast("HDTS", null))
        assertFalse(NguonCParser.hasCamQualityFast("FHD", "Full"))
        assertFalse(NguonCParser.hasCamQualityFast("4K", "Hoàn tất (12/12)"))
        assertFalse(NguonCParser.hasCamQualityFast("Camera", "Scam"))

        val camPhuDeMask = NguonCParser.computePosterBadgeMask("Vietsub", "Full", isCam = true)
        assertEquals(20, camPhuDeMask) // PHU_DE(4) | CAM(16)
        assertTrue(NguonCParser.hasCamBadge(camPhuDeMask))
        assertEquals(listOf("Phụ đề"), NguonCParser.badgesFromMask(camPhuDeMask).map { it.displayText })

        // 3. Layout geometry verification: top-left pill sits flush at 1dp (3px @ 3.0x), CAM centered at bottom
        val stubCtx = android.content.ContextWrapper(null)
        val stubView = android.widget.ImageView(stubCtx)
        val stubDrawable = object : android.graphics.drawable.Drawable() {
            override fun draw(canvas: android.graphics.Canvas) {}
            override fun setAlpha(alpha: Int) {}
            override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {}
            @Deprecated("Deprecated in Java")
            override fun getOpacity(): Int = android.graphics.PixelFormat.OPAQUE
        }
        val overlayDrawable = PosterBadgeOverlay.PosterBadgeDrawable(
            badgeMask = camPhuDeMask,
            imageView = stubView,
            expectedDrawable = stubDrawable,
        )
        assertEquals(PosterBadgeOverlay.PHU_DE_PILL_COLOR, overlayDrawable.pillColors.single())
        assertEquals(0xF615803D.toInt(), PosterBadgeOverlay.PHU_DE_PILL_COLOR)
        assertEquals(0xF8CA8A04.toInt(), PosterBadgeOverlay.CAM_PILL_COLOR)
        val layout = overlayDrawable.computeLayoutForBounds(w = 556, h = 938, density = 3.0f)
        assertEquals(1, layout.topLeftPills.size)
        val topPill = layout.topLeftPills.single()
        assertEquals("Top-left pill must sit flush at 1dp (3px @ 3.0x) from top edge", 3f, topPill.top, 0.01f)
        assertEquals("Top-left pill must sit flush at 1dp (3px @ 3.0x) from left edge", 3f, topPill.left, 0.01f)

        val camRect = layout.bottomCenterCamPill
        assertNotNull("Bottom-center CAM pill must be present when BADGE_BIT_CAM is set", camRect)
        assertEquals("CAM pill must be horizontally centered in poster frame", 556f * 0.5f, (camRect!!.left + camRect.right) * 0.5f, 0.6f)
        assertEquals("CAM pill must sit near bottom edge (1.5dp = 5px @ 3.0x)", 938f - 5f, camRect.bottom, 1.0f)

        // 4. NguonC list/search: omits Phim chiếu rạp 404 row, suppresses native card.quality on CAM, and fires 0 TMDB calls
        val hitUrls = Collections.synchronizedList(ArrayList<String>())
        val ncListJson = """
            {
              "status": "success",
              "paginate": {"current_page": 1, "total_page": 1},
              "items": [
                {
                  "name": "Avengers: Ngày Tận Thế",
                  "original_name": "Avengers: Doomsday",
                  "slug": "avengers-ngay-tan-the",
                  "thumb_url_webp": "https://img.nguonc.com/avengers.webp",
                  "quality": "HDCAM",
                  "total_episodes": 1,
                  "current_episode": "Full",
                  "language": "Vietsub",
                  "tmdb": {"type": "movie", "id": 1003596}
                }
              ]
            }
        """.trimIndent()
        val api = NguonCApi(
            httpFetcher = { url, _, _ ->
                hitUrls.add(url)
                NguonCApi.HttpResult(200, ncListJson)
            }
        )
        val provider = NguonCProvider(api = api)
        assertEquals("NguonC must keep 8 valid rows without a 404 phim-chieu-rap row", 8, provider.mainPage.size)

        val home = provider.getMainPage(1, MainPageRequest("Phim lẻ", "films/danh-sach/phim-le", false))
        val card = home.items.single().list.single()
        assertNull("Native top-left SearchResponse.quality must be null because CAM is drawn at bottom-center", card.quality)
        assertNull("Score must be null when NguonC API omits vote_average", card.score)
        assertEquals("https://img.nguonc.com/avengers.webp#lotus_badge=20", card.posterUrl)
        assertTrue("Must fire ZERO TMDB/IMDb requests on getMainPage: $hitUrls", hitUrls.none { it.contains("themoviedb") || it.contains("cinemeta") })

        provider.close()
        api.close()
    }

    @Test
    fun streamCR25AesGcmV2WithS02dProofTicketAndLazySecondaryAudioAndCastingHls() = runBlocking {
        LocalHlsProxy.stop()
        val videoHash = "a1b2c3d4e5f60718293a4b5c6d7e8f90"
        val plainVodM3u8 = "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:6\n#EXTINF:5.0,\nhttps://jps1.hihihoho4.top/seg_0001.png\n#EXT-X-ENDLIST"

        // Encrypt plainVodM3u8 using StreamC's exact HMAC-SHA256("stream-derive-v1", videoHash) AES-256-GCM key
        val mac = javax.crypto.Mac.getInstance("HmacSHA256")
        mac.init(javax.crypto.spec.SecretKeySpec("stream-derive-v1".toByteArray(Charsets.UTF_8), "HmacSHA256"))
        val aesKey = mac.doFinal(videoHash.toByteArray(Charsets.UTF_8))
        val iv = ByteArray(12) { (it + 1).toByte() }
        val ivHex = iv.joinToString("") { "%02x".format(it) }
        val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, javax.crypto.spec.SecretKeySpec(aesKey, "AES"), javax.crypto.spec.GCMParameterSpec(128, iv))
        val ctBytes = cipher.doFinal(plainVodM3u8.toByteArray(Charsets.UTF_8))
        val b64Body = java.util.Base64.getEncoder().encodeToString(ctBytes).chunked(40).joinToString("\n")
        val encAesGcmManifest = "#ENC-AESGCM;iv=$ivHex\n$b64Body"

        val requestedLog = Collections.synchronizedList(ArrayList<String>())
        val r25Transport = object : NguonCResolver.HttpTransport {
            override suspend fun postJson(
                url: String,
                jsonBody: String,
                headers: Map<String, String>,
                timeoutSec: Long,
            ): NguonCResolver.TransportResponse {
                requestedLog.add("POST:$url|$jsonBody")
                val ua = headers["User-Agent"].orEmpty()
                val isApple = ua.contains("iPhone") || ua.contains("CPU iPhone OS")
                return when {
                    jsonBody.contains("\"playlist_format\":\"aesgcm-v2\"") -> NguonCResolver.TransportResponse(
                        200,
                        """{"video":"$videoHash","playlistFormat":"aesgcm-v2","preissued":{"playlist":"https://embed14.streamc.xyz/pl_enc.txt","s02d":{"id":"sid1","proof":"prf_ok","ticket":"tkt_ok","seconds":180,"native":false}}}""",
                        url,
                    )
                    isApple && jsonBody.contains("\"playlist_format\":\"hls\"") -> NguonCResolver.TransportResponse(
                        200,
                        """{"video":"$videoHash","playlistFormat":"hls","preissued":{"playlist":"https://embed14.streamc.xyz/pl_native.m3u8","s02d":{"id":"sid2","proof":"prf_cast","ticket":"tkt_cast","seconds":180,"native":true}}}""",
                        url,
                    )
                    else -> NguonCResolver.TransportResponse(403, """{"error":"native_unsupported"}""", url)
                }
            }

            override suspend fun get(
                url: String,
                headers: Map<String, String>,
                timeoutSec: Long,
            ): NguonCResolver.TransportResponse {
                requestedLog.add("GET:$url")
                val proof = headers["X-Stream-Proof"]
                val ticket = headers["X-Stream-Ticket"]
                if (url.endsWith("/pl_enc.txt")) {
                    if (proof != "prf_ok" || ticket != "tkt_ok") {
                        return NguonCResolver.TransportResponse(403, """{"error":"session_denied"}""", url)
                    }
                    return NguonCResolver.TransportResponse(200, encAesGcmManifest, url)
                }
                if (url.endsWith("/pl_native.m3u8")) {
                    if (proof != "prf_cast" || ticket != "tkt_cast") {
                        return NguonCResolver.TransportResponse(403, """{"error":"session_denied"}""", url)
                    }
                    return NguonCResolver.TransportResponse(200, plainVodM3u8, url)
                }
                return NguonCResolver.TransportResponse(404, "", url)
            }
        }

        val provider = NguonCProvider(resolver = NguonCResolver(customHttpTransport = r25Transport))
        val multiAudioPayload = NguonCParser.serializeFilmLinkPayload(
            movieSlug = "tran-chien-gianh-lay-trai-tim",
            quality = "FHD",
            sources = listOf(
                FilmServerSource("Lồng Tiếng", "Full", "full", embed = "https://embed14.streamc.xyz/embed.php?hash=$videoHash&sv=lt"),
                FilmServerSource("Lồng Tiếng #2", "Full", "full", embed = "https://embed14.streamc.xyz/embed.php?hash=$videoHash&sv=lt_dup"),
                FilmServerSource("Vietsub", "Full", "full", embed = "https://embed14.streamc.xyz/embed.php?hash=$videoHash&sv=vs"),
            ),
        )

        // 1. Local ExoPlayer mode (!isCasting): resolves primary immediately, emits lazy zero-HTTP link for distinct Vietsub, skips duplicate Lồng Tiếng #2
        val localLinks = ArrayList<com.lagradost.cloudstream3.utils.ExtractorLink>()
        assertTrue(provider.loadLinks(multiAudioPayload, false, {}, { localLinks.add(it) }))
        assertEquals(2, localLinks.size)
        assertTrue("Secondary Vietsub must NOT trigger HTTP during loadLinks: $requestedLog", requestedLog.none { it.contains("sv=vs") })
        assertTrue("Duplicate Lồng Tiếng backup must NOT trigger HTTP: $requestedLog", requestedLog.none { it.contains("sv=lt_dup") })

        val okClient = okhttp3.OkHttpClient()
        val primaryM3u8 = okClient.newCall(okhttp3.Request.Builder().url(localLinks[0].url).build()).execute().use { it.body.string() }
        assertTrue(primaryM3u8.startsWith("#EXTM3U"))
        assertTrue(primaryM3u8.contains("/seg/"))

        // Opening lazy secondary link materializes StreamC R25 Vietsub on demand AND rebinds /seg/<id>/0.ts so segments stream HTTP 200!
        val fakeTsPayload = ByteArray(188) { idx -> if (idx == 0) 0x47.toByte() else (idx and 0xFF).toByte() }
        LocalHlsProxy.customClientOverride = okhttp3.OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val reqUrl = req.url.toString()
                requestedLog.add("PROXY_GET:$reqUrl")
                if (reqUrl.endsWith("/seg_0001.png")) {
                    okhttp3.Response.Builder()
                        .request(req)
                        .protocol(okhttp3.Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .header("Content-Type", "image/png")
                        .body(fakeTsPayload.toResponseBody(null))
                        .build()
                } else {
                    okhttp3.Response.Builder()
                        .request(req)
                        .protocol(okhttp3.Protocol.HTTP_1_1)
                        .code(404)
                        .message("Not Found")
                        .body(ByteArray(0).toResponseBody(null))
                        .build()
                }
            }
            .build()

        val lazyVietsubId = java.net.URI(localLinks[1].url).query.substringAfter("id=")
        val lazyVietsubM3u8 = okClient.newCall(okhttp3.Request.Builder().url(localLinks[1].url).build()).execute().use { resp ->
            assertEquals(200, resp.code)
            resp.body.string()
        }
        assertTrue(lazyVietsubM3u8.startsWith("#EXTM3U"))
        assertTrue(requestedLog.any { it.contains("sv=vs") })
        val segUrl = lazyVietsubM3u8.lineSequence().firstOrNull { it.contains("/seg/") }
        assertNotNull("Rewritten lazy Vietsub M3U8 must contain a /seg/ URL: $lazyVietsubM3u8", segUrl)
        assertTrue("Lazy segment URL must be rebound to lazy playlist ID ($lazyVietsubId), got: $segUrl", segUrl!!.contains("/seg/$lazyVietsubId/"))
        okClient.newCall(okhttp3.Request.Builder().url(segUrl).build()).execute().use { segResp ->
            assertEquals("Lazy secondary audio segment must return HTTP 200 (not 404)", 200, segResp.code)
            assertEquals("video/mp2t", segResp.header("Content-Type"))
            assertTrue(fakeTsPayload.contentEquals(segResp.body.bytes()))
        }

        // 2. Casting mode (isCasting = true): uses iOS Safari + "hls", emits strictly 1 direct HTTPS link with s02d headers
        val castLinks = ArrayList<com.lagradost.cloudstream3.utils.ExtractorLink>()
        assertTrue(provider.loadLinks(multiAudioPayload, true, {}, { castLinks.add(it) }))
        assertEquals(1, castLinks.size)
        assertEquals("https://embed14.streamc.xyz/pl_native.m3u8", castLinks.single().url)
        assertEquals("prf_cast", castLinks.single().headers["X-Stream-Proof"])
        assertEquals("tkt_cast", castLinks.single().headers["X-Stream-Ticket"])

        provider.close()
    }

    @Suppress("DEPRECATION")
    @Test
    fun trimMemoryClassificationTruncatedJsonEofSlugDedupAndForwardVersionMarkerSafety() = runBlocking {
        // 1. UI_HIDDEN (20) must NEVER be misclassified as CLEAR_ALL despite 20 >= RUNNING_CRITICAL (15)
        assertEquals(
            FastHttpClient.TrimAction.TRIM_PARTIAL,
            FastHttpClient.classifyTrimMemory(android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN),
        )
        assertEquals(
            FastHttpClient.TrimAction.TRIM_PARTIAL,
            FastHttpClient.classifyTrimMemory(android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW),
        )
        assertEquals(
            FastHttpClient.TrimAction.CLEAR_ALL,
            FastHttpClient.classifyTrimMemory(android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL),
        )
        assertEquals(
            FastHttpClient.TrimAction.CLEAR_ALL,
            FastHttpClient.classifyTrimMemory(android.content.ComponentCallbacks2.TRIM_MEMORY_BACKGROUND),
        )
        assertEquals(
            FastHttpClient.TrimAction.PURGE_EXPIRED,
            FastHttpClient.classifyTrimMemory(android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE),
        )

        // Verify PreparedCatalogPageCache keeps entries on TRIM_MEMORY_UI_HIDDEN instead of wiping 100%
        val pageCache = PreparedCatalogPageCache(maxPages = 12, maxTotalItems = 100)
        val prov = NguonCProvider()
        for (p in 1..3) {
            pageCache.getOrLoad("cat|test|$p", 60_000L) {
                PreparedCatalogPageCache.PreparedPage(
                    items = listOf(prov.newMovieSearchResponse("M$p", "https://phim.nguonc.com/phim/m$p", TvType.Movie)),
                    hasNext = true,
                )
            }
        }
        pageCache.onTrimMemory(android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
        var loaderRuns = 0
        pageCache.getOrLoad("cat|test|3", 60_000L) {
            loaderRuns++
            null
        }
        assertEquals("Most-recent page must survive TRIM_MEMORY_UI_HIDDEN", 0, loaderRuns)
        pageCache.close()

        // 2. Truncated/EOF JSON & null-returning JsonParser (where nextToken() returns null) terminate immediately
        val truncatedList = """{"status":"success","paginate":{"current_page":1,"total_pa"""
        val truncatedItem = """{"status":"success","items":[{"name":"Test","slug":"test","tmdb":{"id":123"""
        assertNull(NguonCParser.parseListResponse(truncatedList))
        assertNull(NguonCParser.parseListResponse(truncatedItem))
        NguonCParser.mapper.factory.createParser("""{"a":1}""").use { baseParser ->
            val eofNullParser = object : com.fasterxml.jackson.core.util.JsonParserDelegate(baseParser) {
                override fun nextToken(): com.fasterxml.jackson.core.JsonToken? = null
            }
            var visits = 0
            FastHttpClient.forEachObjectField(eofNullParser) { _, _ -> visits++ }
            assertEquals(0, visits)
        }

        // 3. Streaming NguonCCategoryMapDeserializer supports both Object and Array category formats without JsonNode
        val detailArrayCat = """
            {
              "status": "success",
              "movie": {
                "name": "Phim Mảng Category",
                "slug": "phim-mang-cat",
                "category": [
                  {"group": {"name": "Định dạng"}, "list": [{"name": "Phim lẻ"}]},
                  {"group": {"name": "Thể loại"}, "list": [{"name": "Hành Động"}, {"name": "Khoa Học"}]}
                ]
              }
            }
        """.trimIndent()
        val bundle = NguonCParser.parseDetailBundle(detailArrayCat)
        assertNotNull(bundle)
        val parsedMovie = bundle!!.detailResponse.movie!!
        assertEquals(listOf("Phim lẻ"), parsedMovie.formats)
        assertEquals(listOf("Hành Động", "Khoa Học"), parsedMovie.genres)

        // 4. Duplicate slugs in list/search are deduplicated
        val dupMapped = with(NguonCParser) {
            prov.mapDistinctSearchResponses(
                items = listOf(
                    FilmItem(slug = "dup-slug", name = "Bản 1", thumbUrl = "https://phim.nguonc.com/1.webp"),
                    FilmItem(slug = "DUP-SLUG", name = "Bản 2", thumbUrl = "https://phim.nguonc.com/2.webp"),
                ),
                fromSearch = false,
            )
        }
        assertEquals(1, dupMapped.size)

        // 5. PosterBadgeOverlay version-forward marker check strips < v3 but preserves v3 and future v4+
        assertTrue(PosterBadgeOverlay.isOlderLegacyLotusMarker("lotus_poster_badge_v2_interceptor:nguonc"))
        assertTrue(PosterBadgeOverlay.isOlderLegacyLotusMarker("lotus_poster_badge_interceptor:nguonc"))
        assertFalse(PosterBadgeOverlay.isOlderLegacyLotusMarker("lotus_poster_badge_v3_interceptor:nguonc"))
        assertFalse(PosterBadgeOverlay.isOlderLegacyLotusMarker("lotus_poster_badge_v4_interceptor:khophim"))

        prov.close()
    }

    @Test
    fun multiAudioSingleMovieSwitchesAcrossAllAudioTracksWithZeroPreloadEncryptedSubPlaylistAndBackupFailover() = runBlocking {
        LocalHlsProxy.stop()
        val hashLt = "11112222333344445555666677778888"
        val hashTm2 = "9999aaaabbbbccccddddeeeeffff0000"
        val hashVs = "fedcba9876543210fedcba9876543210"

        fun encryptStreamCM3u8(plainM3u8: String, vHash: String): String {
            val mac = javax.crypto.Mac.getInstance("HmacSHA256")
            mac.init(javax.crypto.spec.SecretKeySpec("stream-derive-v1".toByteArray(Charsets.UTF_8), "HmacSHA256"))
            val aesKey = mac.doFinal(vHash.toByteArray(Charsets.UTF_8))
            val iv = ByteArray(12) { (it + 3).toByte() }
            val ivHex = iv.joinToString("") { "%02x".format(it) }
            val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, javax.crypto.spec.SecretKeySpec(aesKey, "AES"), javax.crypto.spec.GCMParameterSpec(128, iv))
            val ctBytes = cipher.doFinal(plainM3u8.toByteArray(Charsets.UTF_8))
            return "#ENC-AESGCM;iv=$ivHex\n" + java.util.Base64.getEncoder().encodeToString(ctBytes)
        }

        val ltMediaM3u8 = "#EXTM3U\n#EXTINF:5.0,\nhttps://cdn.streamc.xyz/lt_seg0.png\n#EXT-X-ENDLIST"
        val tm2MediaM3u8 = "#EXTM3U\n#EXTINF:5.0,\nhttps://cdn.streamc.xyz/tm2_seg0.png\n#EXT-X-ENDLIST"
        val vsMasterM3u8 = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=3500000,RESOLUTION=1920x1080\nhttps://embed15.streamc.xyz/vs_1080p_enc.m3u8"
        val vsVariantPlainM3u8 = "#EXTM3U\n#EXTINF:5.0,\nhttps://cdn.streamc.xyz/vs_seg0.png\n#EXT-X-ENDLIST"
        val vsVariantEncM3u8 = encryptStreamCM3u8(vsVariantPlainM3u8, hashVs)

        val ltEnc = encryptStreamCM3u8(ltMediaM3u8, hashLt)
        val tm2Enc = encryptStreamCM3u8(tm2MediaM3u8, hashTm2)
        val vsMasterEnc = encryptStreamCM3u8(vsMasterM3u8, hashVs)

        val resolverHits = Collections.synchronizedList(ArrayList<String>())
        val transport = object : NguonCResolver.HttpTransport {
            override suspend fun postJson(
                url: String,
                jsonBody: String,
                headers: Map<String, String>,
                timeoutSec: Long,
            ): NguonCResolver.TransportResponse {
                resolverHits.add("POST:$url")
                return when {
                    url.contains("sv=lt") -> NguonCResolver.TransportResponse(
                        200,
                        """{"video":"$hashLt","playlistFormat":"aesgcm-v2","preissued":{"playlist":"https://embed15.streamc.xyz/lt_enc.txt","s02d":{"id":"s_lt","proof":"p_lt","ticket":"t_lt"}}}""",
                        url,
                    )
                    url.contains("sv=tm_dead") -> NguonCResolver.TransportResponse(404, "", url)
                    url.contains("sv=tm_ok") -> NguonCResolver.TransportResponse(
                        200,
                        """{"video":"$hashTm2","playlistFormat":"aesgcm-v2","preissued":{"playlist":"https://embed15.streamc.xyz/tm2_enc.txt","s02d":{"id":"s_tm2","proof":"p_tm2","ticket":"t_tm2"}}}""",
                        url,
                    )
                    url.contains("sv=vs") -> NguonCResolver.TransportResponse(
                        200,
                        """{"video":"$hashVs","playlistFormat":"aesgcm-v2","preissued":{"playlist":"https://embed15.streamc.xyz/vs_master_enc.txt","s02d":{"id":"s_vs","proof":"p_vs","ticket":"t_vs"}}}""",
                        url,
                    )
                    else -> NguonCResolver.TransportResponse(404, "", url)
                }
            }

            override suspend fun get(
                url: String,
                headers: Map<String, String>,
                timeoutSec: Long,
            ): NguonCResolver.TransportResponse {
                resolverHits.add("GET:$url")
                return when {
                    url.endsWith("/lt_enc.txt") && headers["X-Stream-Proof"] == "p_lt" ->
                        NguonCResolver.TransportResponse(200, ltEnc, url)
                    url.endsWith("/tm2_enc.txt") && headers["X-Stream-Proof"] == "p_tm2" ->
                        NguonCResolver.TransportResponse(200, tm2Enc, url)
                    url.endsWith("/vs_master_enc.txt") && headers["X-Stream-Proof"] == "p_vs" ->
                        NguonCResolver.TransportResponse(200, vsMasterEnc, url)
                    else -> NguonCResolver.TransportResponse(404, "", url)
                }
            }
        }

        val tsLt = "G_LT_SEGMENT_DATA".toByteArray(Charsets.UTF_8)
        val tsTm2 = "G_TM2_SEGMENT_DATA".toByteArray(Charsets.UTF_8)
        val tsVs = "G_VS_SEGMENT_DATA".toByteArray(Charsets.UTF_8)

        LocalHlsProxy.customClientOverride = okhttp3.OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val u = req.url.toString()
                val (code, ctype, bytes) = when {
                    u.endsWith("/lt_seg0.png") -> Triple(200, "image/png", tsLt)
                    u.endsWith("/tm2_seg0.png") -> Triple(200, "image/png", tsTm2)
                    u.endsWith("/vs_1080p_enc.m3u8") -> {
                        // Sub-playlist on same origin MUST still receive X-Stream-Proof + X-Stream-Ticket and decrypt via parent.videoHash!
                        if (req.header("X-Stream-Proof") == "p_vs" && req.header("X-Stream-Ticket") == "t_vs") {
                            Triple(200, "text/plain", vsVariantEncM3u8.toByteArray(Charsets.UTF_8))
                        } else {
                            Triple(403, "application/json", """{"error":"missing_s02d"}""".toByteArray(Charsets.UTF_8))
                        }
                    }
                    u.endsWith("/vs_seg0.png") -> Triple(200, "image/png", tsVs)
                    else -> Triple(404, "text/plain", ByteArray(0))
                }
                okhttp3.Response.Builder()
                    .request(req)
                    .protocol(okhttp3.Protocol.HTTP_1_1)
                    .code(code)
                    .message(if (code == 200) "OK" else "Error")
                    .header("Content-Type", ctype)
                    .body(bytes.toResponseBody(null))
                    .build()
            }
            .build()

        val provider = NguonCProvider(resolver = NguonCResolver(customHttpTransport = transport))
        val payload = NguonCParser.serializeFilmLinkPayload(
            movieSlug = "phim-le-da-am-thanh",
            quality = "FHD",
            sources = listOf(
                FilmServerSource("Vietsub #1", "FULL", "full", embed = "https://embed15.streamc.xyz/embed.php?hash=$hashVs&sv=vs"),
                FilmServerSource("Thuyết minh #1", "FULL", "full", embed = "https://embed15.streamc.xyz/embed.php?hash=dead0000&sv=tm_dead"),
                FilmServerSource("Thuyết minh #2", "FULL", "full", embed = "https://embed15.streamc.xyz/embed.php?hash=$hashTm2&sv=tm_ok"),
                FilmServerSource("Lồng tiếng #1", "FULL", "full", embed = "https://embed15.streamc.xyz/embed.php?hash=$hashLt&sv=lt"),
            ),
        )

        val links = ArrayList<com.lagradost.cloudstream3.utils.ExtractorLink>()
        assertTrue(provider.loadLinks(payload, false, {}, { links.add(it) }))
        assertEquals(listOf("Nguồn C - Lồng Tiếng", "Nguồn C - Thuyết Minh", "Nguồn C - Phụ Đề"), links.map { it.name })

        // Strictly zero upfront HTTP calls for Thuyết Minh or Phụ Đề before user selects them in player!
        assertTrue("Thuyết Minh must NOT be preloaded: $resolverHits", resolverHits.none { it.contains("sv=tm") })
        assertTrue("Phụ Đề must NOT be preloaded: $resolverHits", resolverHits.none { it.contains("sv=vs") })

        val playerHttp = okhttp3.OkHttpClient()

        // 1. Primary audio (Lồng Tiếng) plays immediately
        val ltManifest = playerHttp.newCall(okhttp3.Request.Builder().url(links[0].url).build()).execute().use {
            assertEquals(200, it.code)
            it.body.string()
        }
        val ltSegUrl = ltManifest.lineSequence().first { it.contains("/seg/") }
        playerHttp.newCall(okhttp3.Request.Builder().url(ltSegUrl).build()).execute().use {
            assertEquals(200, it.code)
            assertTrue(tsLt.contentEquals(it.body.bytes()))
        }

        // 2. User switches to Thuyết Minh in player: tm_dead fails (404) -> automatically fails over to tm_ok and plays segment!
        // Also simulate TRIM_MEMORY_BACKGROUND right before switching to ensure unmaterialized lazy audio tracks survive!
        LocalHlsProxy.onTrimMemory(android.content.ComponentCallbacks2.TRIM_MEMORY_BACKGROUND)
        val tmManifest = playerHttp.newCall(okhttp3.Request.Builder().url(links[1].url).build()).execute().use {
            assertEquals(200, it.code)
            it.body.string()
        }
        assertTrue(resolverHits.any { it.contains("sv=tm_dead") })
        assertTrue(resolverHits.any { it.contains("sv=tm_ok") })
        assertTrue("Phụ Đề still must NOT be preloaded when switching to Thuyết Minh", resolverHits.none { it.contains("sv=vs") })
        val tmSegUrl = tmManifest.lineSequence().first { it.contains("/seg/") }
        playerHttp.newCall(okhttp3.Request.Builder().url(tmSegUrl).build()).execute().use {
            assertEquals(200, it.code)
            assertTrue(tsTm2.contentEquals(it.body.bytes()))
        }

        // 3. User switches to Phụ Đề (Master M3U8 -> encrypted /sub.m3u8 needing parent videoHash & s02d headers -> /seg/*.ts)
        val vsMasterManifest = playerHttp.newCall(okhttp3.Request.Builder().url(links[2].url).build()).execute().use {
            assertEquals(200, it.code)
            it.body.string()
        }
        val vsSubUrl = vsMasterManifest.lineSequence().first { it.contains("/sub.m3u8?") }
        val vsVariantManifest = playerHttp.newCall(okhttp3.Request.Builder().url(vsSubUrl).build()).execute().use {
            assertEquals("Encrypted variant sub-playlist on lazy secondary audio must return 200", 200, it.code)
            it.body.string()
        }
        val vsSegUrl = vsVariantManifest.lineSequence().first { it.contains("/seg/") }
        playerHttp.newCall(okhttp3.Request.Builder().url(vsSegUrl).build()).execute().use {
            assertEquals(200, it.code)
            assertTrue(tsVs.contentEquals(it.body.bytes()))
        }

        // 4. User switches back to primary Lồng Tiếng -> still plays cleanly!
        playerHttp.newCall(okhttp3.Request.Builder().url(ltSegUrl).build()).execute().use {
            assertEquals(200, it.code)
            assertTrue(tsLt.contentEquals(it.body.bytes()))
        }

        // 5. Starting a new loadLinks() session after materialization issues a fresh lazy playlist ID (no stale token reuse across sessions)
        val secondSessionLinks = ArrayList<com.lagradost.cloudstream3.utils.ExtractorLink>()
        assertTrue(provider.loadLinks(payload, false, {}, { secondSessionLinks.add(it) }))
        assertTrue(
            "New session must register a fresh lazy playlist after previous one was materialized",
            secondSessionLinks[2].url != links[2].url,
        )

        provider.close()
    }
}
