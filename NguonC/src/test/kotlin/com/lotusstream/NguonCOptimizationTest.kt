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
}
