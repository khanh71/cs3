package com.lotusstream.sources.khophim

import com.lagradost.cloudstream3.AnimeSearchResponse
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.MovieLoadResponse
import com.lagradost.cloudstream3.MovieSearchResponse
import com.lagradost.cloudstream3.TvSeriesLoadResponse
import com.lagradost.cloudstream3.TvSeriesSearchResponse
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

class KhoPhimOptimizationTest {

    @After
    fun tearDown() {
        LocalHlsProxy.stop()
        KhoPhimStreamProxy.stop()
    }

    @Test
    fun chunkedDocsKeyDiscoveryStopsEarlyAndHandlesChunkBoundarySplits() {
        val targetKey = "pk_live_AbCdEfGhIjKlMnOpQrStUvWxYz0123456789_TestKey"
        // Place the key so it straddles the exact 64-byte chunk boundary (starts at offset 46)
        val prefix = "<html><head><title>KhoPhim Docs</title><meta a=\"" // 48 bytes
        val tailPadding = "X".repeat(102 * 1024)
        val fullBytes = "$prefix$targetKey\">$tailPadding</html>".toByteArray(StandardCharsets.ISO_8859_1)

        var bytesConsumed = 0
        val countingStream = object : InputStream() {
            override fun read(): Int {
                if (bytesConsumed >= fullBytes.size) return -1
                return fullBytes[bytesConsumed++].toInt() and 0xFF
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (bytesConsumed >= fullBytes.size) return -1
                val n = minOf(len, fullBytes.size - bytesConsumed)
                System.arraycopy(fullBytes, bytesConsumed, b, off, n)
                bytesConsumed += n
                return n
            }
        }

        val extracted = KhoPhimConfig.extractPublicPublishableKeyFromStream(countingStream, chunkSize = 64)
        assertEquals(targetKey, extracted)
        assertTrue(
            "Must stop reading right after finding pk_live_* instead of reading 102 KB (read=$bytesConsumed)",
            bytesConsumed <= 256,
        )
    }

    @Test
    fun clearSingleMovieSkipsEpisodesEndpointInLoadAndDefersUntilLoadLinks() = runBlocking {
        LocalHlsProxy.stop()
        val apiRequests = Collections.synchronizedList(ArrayList<String>())
        val movieDetailJson = """
            {
              "raw_movie_id": 7788,
              "slug": "phim-le-sieu-toc",
              "title": "Phim Lẻ Siêu Tốc",
              "origin_name": "Speed Movie",
              "description": "Một bộ phim hành động hoàn chỉnh.",
              "poster_url": "https://image.tmdb.org/t/p/original/poster123.jpg",
              "backdrop_url": "https://image.tmdb.org/t/p/original/backdrop123.jpg",
              "year": 2025,
              "quality": "4K",
              "vote_average": 8.2,
              "status": "completed",
              "has_seasons": false,
              "episode_total": 1,
              "duration": "125 phút",
              "movie_types": [{"id": 1, "name": "Phim lẻ", "slug": "phim-le"}],
              "genres": [{"id": 2, "name": "Phim Hành Động", "slug": "hanh-dong"}],
              "actors": [{"id": 10, "name": "Keanu Reeves", "character": "John"}]
            }
        """.trimIndent()
        val upcomingMovieJson = movieDetailJson
            .replace("\"phim-le-sieu-toc\"", "\"phim-sap-chieu\"")
            .replace("\"status\": \"completed\"", "\"status\": \"trailer\"")

        val tmdbCalls = AtomicInteger(0)
        val enricher = KhoPhimEnricher(
            httpFetcher = { _, _, _ ->
                tmdbCalls.incrementAndGet()
                NguonCApi.HttpResult(200, """{"results":[]}""")
            }
        )
        val api = KhoPhimApi(
            explicitApiKey = "pk_live_unit_test_token_12345678901234567890",
            httpFetcher = { url, _, _ ->
                apiRequests.add(url)
                when {
                    url.endsWith("/movies/phim-le-sieu-toc") -> NguonCApi.HttpResult(200, movieDetailJson)
                    url.endsWith("/movies/phim-sap-chieu") -> NguonCApi.HttpResult(200, upcomingMovieJson)
                    url.endsWith("/movies/7788/episodes") -> NguonCApi.HttpResult(
                        200,
                        """[{"id":901,"episode_label":"Full","slug":"full","order_index":1,"sources":[{"video_source_id":5001,"language_name":"Vietsub","play_url":"https://cdn.example.com/movie.mp4"}]}]""",
                    )
                    else -> NguonCApi.HttpResult(404, "{}")
                }
            }
        )
        val provider = KhoPhimProvider(api = api, enricher = enricher)

        // 1. Completed Phim lẻ: load() MUST NOT call /episodes and MUST NOT call TMDB!
        val loaded = provider.load("https://khophim.top/phim/phim-le-sieu-toc") as MovieLoadResponse
        assertFalse(loaded.comingSoon)
        assertTrue(loaded.dataUrl.contains("\"rawMovieId\":7788"))
        assertEquals(0, tmdbCalls.get())
        assertTrue("load() must omit /episodes for clear Phim lẻ: $apiRequests", apiRequests.none { it.contains("/episodes") })

        // 2. Trailer/Upcoming Phim lẻ: comingSoon derived directly from detail.status without /episodes!
        val upcoming = provider.load("https://khophim.top/phim/phim-sap-chieu") as MovieLoadResponse
        assertTrue(upcoming.comingSoon)
        assertEquals("", upcoming.dataUrl)
        assertTrue(apiRequests.none { it.contains("/episodes") })

        // 3. Pressing Play (loadLinks) now fetches /movies/7788/episodes on demand
        val emitted = ArrayList<ExtractorLink>()
        assertTrue(provider.loadLinks(loaded.dataUrl, false, {}, { emitted.add(it) }))
        assertEquals(1, emitted.size)
        assertTrue(apiRequests.any { it.endsWith("/movies/7788/episodes") })

        provider.close()
    }

    @Test
    fun seriesListIdHintRunsDetailAndEpisodesInParallelAndSearchesOriginNameFirst() = runBlocking {
        val listJson = """
            {
              "status": "success",
              "page": 1,
              "page_size": 24,
              "total": 1,
              "items": [
                {
                  "item_type": "movie",
                  "id": 9901,
                  "slug": "arcane-phan-2",
                  "title": "Arcane (Phần 2)",
                  "origin_name": "Arcane (Season 2)",
                  "languages": ["Vietsub", "Lồng Tiếng"],
                  "poster_url": "https://image.tmdb.org/t/p/original/arcane-poster.jpg",
                  "backdrop_url": "https://image.tmdb.org/t/p/original/ignored-backdrop.jpg",
                  "year": 2024,
                  "quality": "FHD",
                  "has_seasons": true,
                  "episode_total": 9,
                  "episode_current": 9,
                  "latest_episode": "Tập 9"
                }
              ]
            }
        """.trimIndent()

        val episodesStartedBeforeDetailFinished = AtomicInteger(0)
        val detailBarrier = CompletableDeferred<Unit>()
        val apiCalls = Collections.synchronizedList(ArrayList<String>())

        val api = KhoPhimApi(
            explicitApiKey = "pk_live_unit_test_token_12345678901234567890",
            httpFetcher = { url, _, _ ->
                apiCalls.add(url)
                when {
                    url.contains("/category/movie_type/phim-bo") -> NguonCApi.HttpResult(200, listJson)
                    url.endsWith("/movies/9901/episodes") -> {
                        episodesStartedBeforeDetailFinished.incrementAndGet()
                        detailBarrier.complete(Unit)
                        NguonCApi.HttpResult(
                            200,
                            """[{"id":1,"episode_label":"Tập 01","slug":"tap-1","order_index":1,"sources":[{"video_source_id":11,"language_name":"Vietsub","embed_url":"https://kp.streamhub.solutions/embed/1/11?ts=1999999999&sig=abc"}]}]""",
                        )
                    }
                    url.endsWith("/movies/arcane-phan-2") -> {
                        // Wait briefly for /episodes to start concurrently using the list id hint (9901)!
                        detailBarrier.await()
                        NguonCApi.HttpResult(
                            200,
                            """
                            {
                              "raw_movie_id": 9901,
                              "slug": "arcane-phan-2",
                              "title": "Arcane: Liên Minh Huyền Thoại (Phần 2)",
                              "origin_name": "Arcane (Season 2)",
                              "poster_url": "https://image.tmdb.org/t/p/original/arcane-poster.jpg",
                              "year": 2024,
                              "status": "completed",
                              "has_seasons": true,
                              "episode_total": 9,
                              "movie_types": [{"name": "Phim bộ"}],
                              "schedule": {
                                "episodes": [{"season": 2, "episode": 1, "name": "Heavy Is the Crown", "air_date": "2024-11-09", "runtime": 41}]
                              }
                            }
                            """.trimIndent(),
                        )
                    }
                    else -> NguonCApi.HttpResult(404, "{}")
                }
            }
        )

        val tmdbUrls = Collections.synchronizedList(ArrayList<String>())
        val enricher = KhoPhimEnricher(
            httpFetcher = { url, _, _ ->
                tmdbUrls.add(url)
                when {
                    url.contains("/search/tv") -> NguonCApi.HttpResult(
                        200,
                        """{"results":[{"id":94605,"name":"Arcane","original_name":"Arcane","poster_path":"/arcane-poster.jpg","first_air_date":"2021-11-06","vote_count":4500}]}""",
                    )
                    url.contains("/tv/94605?") -> NguonCApi.HttpResult(
                        200,
                        """{"id":94605,"name":"Arcane","overview":"Mô tả Arcane","vote_average":8.8,"vote_count":4500,"seasons":[{"season_number":2,"episode_count":9}]}""",
                    )
                    else -> NguonCApi.HttpResult(200, "{}")
                }
            }
        )

        val provider = KhoPhimProvider(api = api, enricher = enricher)
        val home = provider.getMainPage(1, MainPageRequest("Phim bộ", "category/movie_type/phim-bo", false))
        assertFalse(LocalHlsProxy.isRunning())
        val card = home.items.first().list.single()
        assertEquals("Arcane (Phần 2)", card.name)
        val cardYear = (card as? AnimeSearchResponse)?.year
            ?: (card as? MovieSearchResponse)?.year
            ?: (card as? TvSeriesSearchResponse)?.year
        assertNull(cardYear)
        assertEquals("https://image.tmdb.org/t/p/w500/arcane-poster.jpg#lotus_badge=5", card.posterUrl)
        assertEquals(mapOf("Referer" to "https://khophim.top/"), card.posterHeaders)

        val detailResp = provider.load(card.url) as TvSeriesLoadResponse
        assertEquals(1, episodesStartedBeforeDetailFinished.get())
        // Verified: only 1 TMDB /search/tv query ("Arcane") fired instead of 3 parallel queries,
        // AND /tv/94605/season/2 was skipped because schedule.episodes already had "Heavy Is the Crown"!
        val searchCalls = tmdbUrls.filter { it.contains("/search/tv") }
        assertEquals("Must search originName first in 1 request on confident match: $searchCalls", 1, searchCalls.size)
        assertTrue("Must skip TMDB season fetch when schedule.episodes has real titles: $tmdbUrls", tmdbUrls.none { it.contains("/season/") })
        assertEquals("Heavy Is the Crown", detailResp.episodes.single().name)

        provider.close()
    }

    @Test
    fun resolverSkipsFirstSegmentProbeOnCleanAndB2TiersWhileProbingCdnTier() = runBlocking {
        val embedToken = "jwt_test_embed_token_abc"
        val plainM3u8 = "#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXTINF:5.0,\nhttps://cdn.example.com/seg0.png\n#EXT-X-ENDLIST"
        val keyBytes = MessageDigest.getInstance("SHA-256").digest(embedToken.toByteArray(StandardCharsets.UTF_8))
        val rawBytes = plainM3u8.toByteArray(StandardCharsets.UTF_8)
        val xored = ByteArray(rawBytes.size) { i -> (rawBytes[i].toInt() xor keyBytes[i % keyBytes.size].toInt()).toByte() }
        val enc1Body = "ENC1:" + com.lagradost.cloudstream3.base64Encode(xored)

        val probeCalls = Collections.synchronizedList(ArrayList<String>())

        // Case 1: tier=clean available -> ZERO probeFirstBytes calls!
        val cleanTransport = object : KhoPhimResolver.HttpTransport {
            override suspend fun get(url: String, headers: Map<String, String>, timeoutSec: Long): KhoPhimResolver.TransportResponse {
                return if (url.contains("/stream?")) {
                    KhoPhimResolver.TransportResponse(200, enc1Body, url)
                } else {
                    KhoPhimResolver.TransportResponse(
                        200,
                        """<script>window.__EMBED_DATA__ = {"siteId":1,"videoSourceId":99,"embedToken":"$embedToken","availability":{"has_clean":true,"has_b2":true,"has_cdn":true}};</script>""",
                        url,
                    )
                }
            }

            override suspend fun probeFirstBytes(
                url: String,
                headers: Map<String, String>,
                maxBytes: Int,
                timeoutSec: Long,
            ): Pair<Int, ByteArray>? {
                probeCalls.add(url)
                return 200 to byteArrayOf(0x47, 0x40, 0x00, 0x10)
            }
        }

        val cleanResolver = KhoPhimResolver(customHttpTransport = cleanTransport)
        val cleanLinks = ArrayList<ExtractorLink>()
        assertTrue(
            cleanResolver.resolveSingleEmbedOrDirectUrl(
                providerName = "KhoPhim",
                serverLabel = "Vietsub",
                embedUrl = "https://kp.streamhub.solutions/embed/1/99?ts=1999999999&sig=ok",
                playUrl = null,
                qualityHint = "FHD",
                isCasting = false,
                subtitleCallback = {},
                callback = { cleanLinks.add(it) },
            )
        )
        assertEquals("tier=clean must NOT trigger 16-byte first-segment probe", 0, probeCalls.size)
        cleanResolver.close()

        // Case 2: only tier=cdn + tier=m3u8 available, and tier=cdn returns corrupted JPEG (FF D8 FF) -> probed & rejected, falls back to tier=m3u8!
        val cdnTransport = object : KhoPhimResolver.HttpTransport {
            override suspend fun get(url: String, headers: Map<String, String>, timeoutSec: Long): KhoPhimResolver.TransportResponse {
                return when {
                    url.contains("tier=cdn") -> KhoPhimResolver.TransportResponse(200, enc1Body, url)
                    url.contains("tier=m3u8") -> KhoPhimResolver.TransportResponse(
                        200,
                        "#EXTM3U\n#EXTINF:5.0,\nhttps://backup.example.com/seg0.ts\n#EXT-X-ENDLIST",
                        url,
                    )
                    else -> KhoPhimResolver.TransportResponse(
                        200,
                        """<script>window.__EMBED_DATA__ = {"siteId":1,"videoSourceId":100,"embedToken":"$embedToken","availability":{"has_clean":false,"has_b2":false,"has_cdn":true,"has_m3u8":true}};</script>""",
                        url,
                    )
                }
            }

            override suspend fun probeFirstBytes(
                url: String,
                headers: Map<String, String>,
                maxBytes: Int,
                timeoutSec: Long,
            ): Pair<Int, ByteArray>? {
                probeCalls.add(url)
                // Simulate ibyteimg.com recompressing PNG -> JPEG (FF D8 FF E0)
                return 200 to byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())
            }
        }

        val cdnResolver = KhoPhimResolver(customHttpTransport = cdnTransport)
        val fallbackLinks = ArrayList<ExtractorLink>()
        assertTrue(
            cdnResolver.resolveSingleEmbedOrDirectUrl(
                providerName = "KhoPhim",
                serverLabel = "Vietsub",
                embedUrl = "https://kp.streamhub.solutions/embed/1/100?ts=1999999999&sig=ok",
                playUrl = null,
                qualityHint = "FHD",
                isCasting = false,
                subtitleCallback = {},
                callback = { fallbackLinks.add(it) },
            )
        )
        assertEquals("tier=cdn MUST run 16-byte segment probe", 1, probeCalls.size)
        assertEquals(1, fallbackLinks.size)
        cdnResolver.close()
    }

    @Test
    fun khoPhimLimitsActorsTo10AndPromotesPhotoBearingActorsInBothParserAndEnricher() = runBlocking {
        // 1. Source API detail with 14 actors (first actor missing photo, later actors have photos) -> capped at 10, photo first
        val sourceActorsJson = (0 until 14).joinToString(",") { idx ->
            val img = if (idx == 0) "null" else "\"https://image.tmdb.org/t/p/original/kp_$idx.jpg\""
            """{"id":${idx + 1},"name":"KP Actor $idx","character":"KP Role $idx","image_url":$img}"""
        }
        val detailWithActorsJson = """
            {
              "raw_movie_id": 8801,
              "slug": "kp-ten-actors",
              "title": "Phim 10 Diễn Viên",
              "origin_name": "Ten Actors Movie",
              "description": "Mô tả đầy đủ.",
              "poster_url": "https://image.tmdb.org/t/p/original/p8801.jpg",
              "backdrop_url": "https://image.tmdb.org/t/p/original/b8801.jpg",
              "year": 2025,
              "vote_average": 8.0,
              "status": "completed",
              "has_seasons": false,
              "episode_total": 1,
              "duration": "110 phút",
              "movie_types": [{"id": 1, "name": "Phim lẻ", "slug": "phim-le"}],
              "actors": [$sourceActorsJson]
            }
        """.trimIndent()

        // 2. Detail without source actors -> falls back to TMDB credits (14 cast members, order=0 lacks profile_path)
        val detailWithoutActorsJson = """
            {
              "raw_movie_id": 8802,
              "slug": "kp-tmdb-fallback-actors",
              "title": "Phim Thiếu Cast",
              "origin_name": "Fallback Cast Movie",
              "description": "Mô tả đầy đủ.",
              "poster_url": "https://image.tmdb.org/t/p/original/hash8802.jpg",
              "backdrop_url": "https://image.tmdb.org/t/p/original/bg8802.jpg",
              "year": 2025,
              "vote_average": 8.1,
              "status": "completed",
              "has_seasons": false,
              "episode_total": 1,
              "duration": "115 phút",
              "movie_types": [{"id": 1, "name": "Phim lẻ", "slug": "phim-le"}],
              "actors": []
            }
        """.trimIndent()

        val tmdbCastJson = (0 until 14).joinToString(",") { idx ->
            val profile = if (idx == 0) "null" else "\"/tmdb_kp_$idx.jpg\""
            """{"id":${700 + idx},"name":"TMDB Actor $idx","character":"TMDB Role $idx","profile_path":$profile,"order":$idx}"""
        }

        val api = KhoPhimApi(
            explicitApiKey = "pk_live_unit_test_token_12345678901234567890",
            httpFetcher = { url, _, _ ->
                when {
                    url.endsWith("/movies/kp-ten-actors") -> NguonCApi.HttpResult(200, detailWithActorsJson)
                    url.endsWith("/movies/kp-tmdb-fallback-actors") -> NguonCApi.HttpResult(200, detailWithoutActorsJson)
                    else -> NguonCApi.HttpResult(404, "{}")
                }
            }
        )
        val enricher = KhoPhimEnricher(
            httpFetcher = { url, _, _ ->
                when {
                    url.contains("/search/movie") -> NguonCApi.HttpResult(
                        200,
                        """{"results":[{"id":77001,"title":"Fallback Cast Movie","poster_path":"/hash8802.jpg","release_date":"2025-01-01","vote_count":500}]}""",
                    )
                    url.contains("/movie/77001?") -> NguonCApi.HttpResult(
                        200,
                        """{"id":77001,"title":"Fallback Cast Movie","overview":"Overview","credits":{"cast":[$tmdbCastJson]}}""",
                    )
                    url.contains("/movie/77001/credits") -> NguonCApi.HttpResult(
                        200,
                        """{"id":77001,"cast":[$tmdbCastJson]}""",
                    )
                    else -> NguonCApi.HttpResult(200, "{}")
                }
            }
        )
        val provider = KhoPhimProvider(api = api, enricher = enricher)

        val directResp = provider.load("https://khophim.top/phim/kp-ten-actors")!!
        val directActors = directResp.actors.orEmpty()
        assertEquals(10, directActors.size)
        assertTrue(!directActors.first().actor.image.isNullOrBlank())
        assertEquals("KP Actor 1", directActors.first().actor.name)

        val fallbackResp = provider.load("https://khophim.top/phim/kp-tmdb-fallback-actors")!!
        val fallbackActors = fallbackResp.actors.orEmpty()
        assertEquals(10, fallbackActors.size)
        assertTrue("Photo-bearing actor must be promoted to [0] in buildFallbackTmdbActors", !fallbackActors.first().actor.image.isNullOrBlank())
        assertEquals("TMDB Actor 1", fallbackActors.first().actor.name)
        assertEquals("TMDB Actor 0", fallbackActors.last().actor.name)
        assertNull(fallbackActors.last().actor.image)

        provider.close()
    }

    @Test
    fun anti401StampedeRefreshesPublicKeyStrictlyOnceAndLazyTabDecodeAndSingleMovieSearchHint() = runBlocking {
        // 1. [H6] 8 concurrent requests hit HTTP 401 with rotated public key -> docs fetched STRICTLY ONCE
        val oldKey = "pk_live_OldExpiredToken123456789012345"
        val newKey = "pk_live_FreshRotatedToken9876543210987"
        val docsHits = AtomicInteger(0)

        // Seed initial oldKey via first discovery
        KhoPhimConfig.invalidateDiscoveredPublicKey()
        var activeDocsKey = oldKey
        val seedFetcher: suspend (String, Map<String, String>, Long) -> NguonCApi.HttpResult = { url, headers, _ ->
            if (url.contains("tai-lieu-api")) {
                docsHits.incrementAndGet()
                delay(30)
                NguonCApi.HttpResult(200, "<html>key=$activeDocsKey</html>")
            } else {
                val auth = headers["Authorization"].orEmpty()
                if (auth == "Bearer $newKey") {
                    NguonCApi.HttpResult(200, """{"status":"success","page":1,"page_size":24,"total":0,"items":[]}""")
                } else {
                    NguonCApi.HttpResult(401, """{"detail":"Invalid token"}""")
                }
            }
        }
        val seeded = KhoPhimConfig.resolveCredentials(docsUrl = "https://khophim.top/tai-lieu-api", httpFetcher = seedFetcher)
        assertEquals(oldKey, seeded?.token)
        docsHits.set(0)
        activeDocsKey = newKey

        val apiStampede = KhoPhimApi(
            docsUrl = "https://khophim.top/tai-lieu-api",
            httpFetcher = seedFetcher,
        )
        val outcomes = coroutineScope {
            (1..8).map { idx ->
                async {
                    apiStampede.getMovies(page = idx)
                }
            }.map { it.await() }
        }
        assertTrue("All 8 concurrent requests must succeed after key rotation", outcomes.all { it != null })
        assertEquals("8 concurrent 401s must refresh docs key strictly ONCE", 1, docsHits.get())
        apiStampede.close()
        KhoPhimConfig.invalidateDiscoveredPublicKey()

        // 2. [H4] Search single movie without `has_seasons` field (`null`) skips speculative /episodes in load()
        val searchHits = Collections.synchronizedList(ArrayList<String>())
        val apiSearchMovie = KhoPhimApi(
            explicitApiKey = "pk_live_unit_test_token_12345678901234567890",
            httpFetcher = { url, _, _ ->
                searchHits.add(url)
                when {
                    url.contains("/search?") -> NguonCApi.HttpResult(
                        200,
                        """{"status":"success","page":1,"page_size":24,"total":1,"items":[{"id":6601,"slug":"phim-le-search","title":"Phim Lẻ Search","episode_total":1,"latest_episode":"Full"}]}""",
                    )
                    url.endsWith("/movies/phim-le-search") -> NguonCApi.HttpResult(
                        200,
                        """{"raw_movie_id":6601,"slug":"phim-le-search","title":"Phim Lẻ Search","description":"Mô tả đủ.","poster_url":"https://image.tmdb.org/t/p/original/a.jpg","backdrop_url":"https://image.tmdb.org/t/p/original/b.jpg","vote_average":8.0,"duration":"100 phút","status":"completed","episode_total":1,"movie_types":[{"name":"Phim lẻ"}],"actors":[{"name":"Actor A"}]}""",
                    )
                    else -> NguonCApi.HttpResult(404, "{}")
                }
            }
        )
        val provSearch = KhoPhimProvider(api = apiSearchMovie)
        val cards = provSearch.search("phim", 1).items
        assertEquals(1, cards.size)
        searchHits.clear()
        val loadedMovie = provSearch.load(cards[0].url) as MovieLoadResponse
        assertFalse(loadedMovie.comingSoon)
        assertTrue("Search single movie with null has_seasons must NOT fire speculative /episodes: $searchHits", searchHits.none { it.contains("/episodes") })
        provSearch.close()

        // 3. [H3] KhoPhimResolver decodes ONLY selected preferredVideoSourceId first, lazy fallback on failure
        val embedToken = "jwt_lazy_tab_token"
        val plainM3u8 = "#EXTM3U\n#EXTINF:5.0,\nhttps://cdn.example.com/s0.ts\n#EXT-X-ENDLIST"
        val resolvedEmbeds = Collections.synchronizedList(ArrayList<String>())
        val lazyTransport = object : KhoPhimResolver.HttpTransport {
            override suspend fun get(url: String, headers: Map<String, String>, timeoutSec: Long): KhoPhimResolver.TransportResponse {
                resolvedEmbeds.add(url)
                return when {
                    url.contains("/stream?") -> KhoPhimResolver.TransportResponse(200, plainM3u8, url)
                    else -> KhoPhimResolver.TransportResponse(
                        200,
                        """<script>window.__EMBED_DATA__ = {"siteId":1,"videoSourceId":33,"embedToken":"$embedToken","availability":{"has_clean":true}};</script>""",
                        url,
                    )
                }
            }
        }
        val apiEpisodes = KhoPhimApi(
            explicitApiKey = "pk_live_unit_test_token_12345678901234567890",
            httpFetcher = { _, _, _ ->
                NguonCApi.HttpResult(
                    200,
                    """[{"id":10,"episode_label":"Tập 1","slug":"tap-1","order_index":1,"sources":[
                        {"video_source_id":11,"language_name":"Vietsub","embed_url":"https://kp.streamhub.solutions/embed/1/11?ts=1999999999&sig=a"},
                        {"video_source_id":22,"language_name":"Lồng Tiếng","embed_url":"https://kp.streamhub.solutions/embed/1/22?ts=1999999999&sig=b"},
                        {"video_source_id":33,"language_name":"Thuyết Minh","embed_url":"https://kp.streamhub.solutions/embed/1/33?ts=1999999999&sig=c"}
                    ]}]""",
                )
            }
        )
        val lazyResolver = KhoPhimResolver(customHttpTransport = lazyTransport)
        val emittedLazy = ArrayList<ExtractorLink>()
        val okLazy = lazyResolver.resolvePayloadAndEmit(
            providerName = "KhoPhim",
            api = apiEpisodes,
            payload = KhoPhimLinkPayload(
                rawMovieId = 500L,
                movieSlug = "lazy-ep",
                isMovie = false,
                episodeId = 10L,
                preferredLanguage = "Thuyết Minh",
                preferredVideoSourceId = 33L,
            ),
            isCasting = true,
            subtitleCallback = {},
            callback = { emittedLazy.add(it) },
        )
        assertTrue(okLazy)
        assertEquals(1, emittedLazy.size)
        assertTrue("Must NOT decode unselected tabs 11 or 22: $resolvedEmbeds", resolvedEmbeds.none { it.contains("/embed/1/11") || it.contains("/embed/1/22") })
        lazyResolver.close()
        apiEpisodes.close()
    }

    @Test
    fun streamProxyStreamsIendAppendedTsAndBinaryAssetWithoutFullHeapLoad() {
        // Build a PNG with IHDR + IEND followed by 10 MPEG-TS 188-byte packets (0x47 sync)
        val pngIend = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x00, 0x49, 0x45, 0x4E, 0x44, 0xAE.toByte(), 0x42, 0x60, 0x82.toByte(),
        )
        val tsPayload = ByteArray(188 * 10) { idx -> if (idx % 188 == 0) 0x47 else (idx and 0x7F).toByte() }
        val combined = pngIend + tsPayload
        val binKey = ByteArray(16) { (it + 1).toByte() }

        val upstream = java.net.ServerSocket(0, 16, java.net.InetAddress.getByName("127.0.0.1"))
        val t = Thread {
            try {
                while (!upstream.isClosed) {
                    val s = upstream.accept()
                    s.use { sock ->
                        val line = sock.getInputStream().bufferedReader().readLine().orEmpty()
                        val out = sock.getOutputStream()
                        if (line.contains("/key.bin")) {
                            out.write("HTTP/1.1 200 OK\r\nContent-Length: ${binKey.size}\r\nConnection: close\r\n\r\n".toByteArray())
                            out.write(binKey)
                        } else {
                            out.write("HTTP/1.1 200 OK\r\nContent-Type: image/png\r\nContent-Length: ${combined.size}\r\nConnection: close\r\n\r\n".toByteArray())
                            out.write(combined)
                        }
                        out.flush()
                    }
                }
            } catch (_: Throwable) {
            }
        }.apply { isDaemon = true; start() }

        try {
            val rawM3u8 = """
                #EXTM3U
                #EXT-X-KEY:METHOD=AES-128,URI="http://127.0.0.1:${upstream.localPort}/key.bin"
                #EXTINF:5.0,
                http://127.0.0.1:${upstream.localPort}/seg0.png
                #EXT-X-ENDLIST
            """.trimIndent()
            val plUrl = KhoPhimStreamProxy.registerPlaylist(
                rawM3u8 = rawM3u8,
                basePlaylistUrl = "http://127.0.0.1:${upstream.localPort}/index.m3u8",
                referer = "https://kp.streamhub.solutions/",
                proxyDisguisedSegmentsOnly = false,
            )
            val client = okhttp3.OkHttpClient()
            val rewritten = client.newCall(okhttp3.Request.Builder().url(plUrl).build()).execute().use { it.body.string() }
            val segUrl = rewritten.lines().first { it.endsWith(".ts") }
            val keyUrl = Regex("""URI="([^"]+)"""").find(rewritten)!!.groupValues[1]

            val unwrappedSeg = client.newCall(okhttp3.Request.Builder().url(segUrl).build()).execute().use { it.body.bytes() }
            assertEquals(tsPayload.size, unwrappedSeg.size)
            assertEquals(0x47, unwrappedSeg[0].toInt() and 0xFF)
            assertTrue(tsPayload.contentEquals(unwrappedSeg))

            val streamedKey = client.newCall(okhttp3.Request.Builder().url(keyUrl).build()).execute().use { it.body.bytes() }
            assertTrue(binKey.contentEquals(streamedKey))

            // Verify stop() -> start() clean executor recreation
            KhoPhimStreamProxy.stop()
            val restartedPort = KhoPhimStreamProxy.start()
            assertTrue(restartedPort > 0)
        } finally {
            runCatching { upstream.close() }
            t.join(500)
        }
    }

    @Test
    fun phase2EmbedStreamingJsonSemicolonBraceSafetyDisguisedUrlAndCleanSegmentRangeAndNegativeSlugCache() = runBlocking {
        // 1. Streaming Jackson parser handles "};" inside string values where old regex truncated
        val trickyHtml = """
            <html><body>
            <track kind="subtitles" label="Tiếng Việt" src="/subs/vi.vtt" />
            <script>
            window.__EMBED_DATA__ = {
              "siteId": 7,
              "videoSourceId": 88,
              "embedToken": "tok_with_};_inside_string",
              "availability": {"has_clean": true},
              "subtitles": [{"label": "Note }; test", "url": "https://kp.streamhub.solutions/subs/en.vtt"}]
            };
            </script>
            </body></html>
        """.trimIndent()
        val parsedEmbed = KhoPhimResolver.extractEmbedDataFromHtml(trickyHtml)
        assertNotNull(parsedEmbed)
        assertEquals("tok_with_};_inside_string", parsedEmbed!!.embedToken)
        assertEquals("Note }; test", parsedEmbed.subtitles?.single()?.label)

        // 2. isLikelyDisguisedSegmentUrl slices ?/# before lowercase and ignores extensionless clean CDN URLs
        assertTrue(KhoPhimStreamProxy.isLikelyDisguisedSegmentUrl("https://p16.ibyteimg.com/obj/seg_01.PNG?sig=AbC#frag"))
        assertFalse(KhoPhimStreamProxy.isLikelyDisguisedSegmentUrl("https://cdn.example.com/hls/seg_01.ts?token=xyz.png"))
        assertFalse(KhoPhimStreamProxy.isLikelyDisguisedSegmentUrl("https://cdn.example.com/hls/clean_chunk_001?sig=abc"))

        // 3. Clean non-PNG segment Range (206 Partial Content) over Keep-Alive /seg/
        val cleanTs = ByteArray(188 * 4) { idx -> if (idx % 188 == 0) 0x47 else (idx and 0xFF).toByte() }
        val upstream = java.net.ServerSocket(0, 16, java.net.InetAddress.getByName("127.0.0.1"))
        val t = Thread {
            try {
                while (!upstream.isClosed) {
                    val s = upstream.accept()
                    s.use { sock ->
                        val reader = sock.getInputStream().bufferedReader()
                        var rangeHdr: String? = null
                        while (true) {
                            val ln = reader.readLine() ?: break
                            if (ln.isEmpty()) break
                            if (ln.startsWith("Range:", ignoreCase = true)) rangeHdr = ln.substringAfter(':').trim()
                        }
                        val out = sock.getOutputStream()
                        if (rangeHdr == "bytes=188-375") {
                            out.write("HTTP/1.1 206 Partial Content\r\nContent-Type: video/mp2t\r\nContent-Range: bytes 188-375/${cleanTs.size}\r\nContent-Length: 188\r\nConnection: close\r\n\r\n".toByteArray())
                            out.write(cleanTs, 188, 188)
                        } else {
                            out.write("HTTP/1.1 200 OK\r\nContent-Type: video/mp2t\r\nContent-Length: ${cleanTs.size}\r\nConnection: close\r\n\r\n".toByteArray())
                            out.write(cleanTs)
                        }
                        out.flush()
                    }
                }
            } catch (_: Throwable) {
            }
        }.apply { isDaemon = true; start() }

        try {
            val plUrl = KhoPhimStreamProxy.registerPlaylist(
                rawM3u8 = "#EXTM3U\n#EXTINF:5.0,\nhttp://127.0.0.1:${upstream.localPort}/clean_no_ext\n#EXT-X-ENDLIST",
                basePlaylistUrl = "http://127.0.0.1:${upstream.localPort}/index.m3u8",
                referer = "https://kp.streamhub.solutions/",
                proxyDisguisedSegmentsOnly = false,
            )
            val client = okhttp3.OkHttpClient()
            val segProxyUrl = client.newCall(okhttp3.Request.Builder().url(plUrl).build()).execute().use { it.body.string() }
                .lines().first { it.endsWith(".ts") }
            client.newCall(
                okhttp3.Request.Builder().url(segProxyUrl).header("Range", "bytes=188-375").build()
            ).execute().use { resp ->
                assertEquals(206, resp.code)
                val slice = resp.body.bytes()
                assertEquals(188, slice.size)
                assertEquals(0x47, slice[0].toInt() and 0xFF)
                assertTrue(cleanTs.copyOfRange(188, 376).contentEquals(slice))
            }
        } finally {
            runCatching { upstream.close() }
            t.join(500)
        }

        // 4. Negative category slug cache + clearCache() reset + MANDATORY_HOME_CATALOGS fixed spelling & Phim chiếu rạp row
        assertEquals(9, KhoPhimParser.MANDATORY_HOME_CATALOGS.size)
        assertTrue(KhoPhimParser.MANDATORY_HOME_CATALOGS.any { it.first == "category/genre/chuong-trinh-truyen-hinh" })
        assertEquals("category/movie_type/phim-chieu-rap" to "Phim chiếu rạp", KhoPhimParser.MANDATORY_HOME_CATALOGS.last())
        val catApiHits = Collections.synchronizedList(ArrayList<String>())
        val apiCat = KhoPhimApi(
            explicitApiKey = "pk_live_unit_test_token_12345678901234567890",
            httpFetcher = { url, _, _ ->
                catApiHits.add(url)
                when {
                    url.contains("/categories/genre") -> NguonCApi.HttpResult(
                        200,
                        """[{"id":1,"name":"Hành Động","slug":"hanh-dong"}]""",
                    )
                    else -> NguonCApi.HttpResult(200, """{"status":"success","page":1,"page_size":24,"total":0,"items":[]}""")
                }
            }
        )
        apiCat.getMoviesByCategory(KhoPhimApi.CategoryType.GENRE, "khong-ton-tai", page = 1)
        val afterFirst = catApiHits.count { it.contains("/categories/genre") }
        assertEquals(1, afterFirst)
        apiCat.getMoviesByCategory(KhoPhimApi.CategoryType.GENRE, "khong-ton-tai", page = 1)
        assertEquals("Negative category slug cache must prevent repeat /categories/genre lookup", 1, catApiHits.count { it.contains("/categories/genre") })
        apiCat.clearCache()
        apiCat.getMoviesByCategory(KhoPhimApi.CategoryType.GENRE, "khong-ton-tai", page = 1)
        assertEquals("clearCache() must clear resolvedCategorySlugs", 2, catApiHits.count { it.contains("/categories/genre") })
        apiCat.close()
    }

    @Test
    fun khoPhimMapsVoteAverageScoreBottomCamAndMultiplexesAll9HomeRowsWithoutExternalCalls() = runBlocking {
        val hitUrls = Collections.synchronizedList(ArrayList<String>())
        val activeFlightCount = AtomicInteger(0)
        val peakFlightCount = AtomicInteger(0)

        val pagedJson = """
            {
              "status": "success",
              "page": 1,
              "page_size": 24,
              "total": 2,
              "items": [
                {
                  "item_type": "movie",
                  "id": 1662,
                  "slug": "minions-quai-vat",
                  "title": "Minions and Monsters",
                  "origin_name": "Minions and Monsters",
                  "languages": ["Vietsub"],
                  "poster_url": "https://image.tmdb.org/t/p/original/minions.jpg",
                  "quality": "CAM",
                  "vote_average": 6.883,
                  "has_seasons": false,
                  "episode_total": 1,
                  "episode_current": 1,
                  "latest_episode": "Full"
                },
                {
                  "item_type": "movie",
                  "id": 1663,
                  "slug": "unrated-movie",
                  "title": "Phim Chưa Có Điểm",
                  "languages": ["Thuyết Minh"],
                  "poster_url": "https://image.tmdb.org/t/p/original/unrated.jpg",
                  "quality": "FHD",
                  "vote_average": 0.0,
                  "has_seasons": false,
                  "episode_total": 1,
                  "episode_current": 1,
                  "latest_episode": "Full"
                }
              ]
            }
        """.trimIndent()

        val enricher = KhoPhimEnricher(
            httpFetcher = { url, _, _ ->
                hitUrls.add(url)
                NguonCApi.HttpResult(500, "")
            }
        )
        val api = KhoPhimApi(
            explicitApiKey = "pk_live_unit_test_token_12345678901234567890",
            httpFetcher = { url, _, _ ->
                hitUrls.add(url)
                val cur = activeFlightCount.incrementAndGet()
                peakFlightCount.updateAndGet { prev -> maxOf(prev, cur) }
                delay(35)
                activeFlightCount.decrementAndGet()
                NguonCApi.HttpResult(200, pagedJson)
            }
        )
        val provider = KhoPhimProvider(api = api, enricher = enricher)
        assertEquals(9, provider.mainPage.size)
        assertEquals("Phim chiếu rạp", provider.mainPage.last().name)

        // Launch all 9 homepage rows concurrently -> requestGate(9) allows all 9 in 1 single wave!
        val allNineResponses = coroutineScope {
            provider.mainPage.map { row ->
                async { provider.getMainPage(1, MainPageRequest(row.name, row.data, row.horizontalImages)) }
            }.map { it.await() }
        }
        assertEquals(9, allNineResponses.size)
        assertEquals("All 9 homepage rows must multiplex concurrently in 1 wave", 9, peakFlightCount.get())

        val cards = allNineResponses.last().items.single().list
        assertEquals(2, cards.size)
        assertEquals(6.9, cards[0].score!!.toDouble(10), 0.05)
        assertNull(cards[0].quality)
        assertEquals("https://image.tmdb.org/t/p/w500/minions.jpg#lotus_badge=20", cards[0].posterUrl)
        assertNull(cards[1].score)

        val searchCards = provider.search("minions", 1).items
        assertEquals(6.9, searchCards[0].score!!.toDouble(10), 0.05)
        assertTrue(
            "Must fire ZERO external TMDB/Cinemeta calls during KhoPhim getMainPage & search: $hitUrls",
            hitUrls.none { it.contains("themoviedb") || it.contains("cinemeta") },
        )

        provider.close()
    }

    @Test
    fun extensionlessVariantRewriteAes128ProbeMultiAudioMovieAndTruncatedJsonSafety() = runBlocking {
        // 1. KhoPhimStreamProxy rewrites extensionless #EXT-X-STREAM-INF variant URLs and #EXT-X-MEDIA audio URIs to /sub/{id}.m3u8
        val masterWithExtensionlessVariants = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="Vietnamese",DEFAULT=YES,URI="https://kp.streamhub.solutions/audio_track?token=1"
            #EXT-X-STREAM-INF:BANDWIDTH=4500000,RESOLUTION=1920x1080,AUDIO="aud"
            https://kp.streamhub.solutions/variant_1080p?token=2
        """.trimIndent()
        val masterProxyUrl = KhoPhimStreamProxy.registerPlaylist(
            rawM3u8 = masterWithExtensionlessVariants,
            basePlaylistUrl = "https://kp.streamhub.solutions/master?token=0",
            referer = "https://kp.streamhub.solutions/embed/1/77",
            proxyDisguisedSegmentsOnly = false,
        )
        val okClient = okhttp3.OkHttpClient()
        val rewrittenMaster = okClient.newCall(okhttp3.Request.Builder().url(masterProxyUrl).build()).execute().use { it.body.string() }
        assertTrue("Extensionless #EXT-X-MEDIA URI must route to /sub/*.m3u8: $rewrittenMaster", rewrittenMaster.contains("URI=\"http://127.0.0.1:") && rewrittenMaster.contains("/sub/"))
        val variantLine = rewrittenMaster.lines().last { it.isNotBlank() }
        assertTrue("Extensionless #EXT-X-STREAM-INF line must route to /sub/*.m3u8 instead of /seg/*.ts: $variantLine", variantLine.contains("/sub/") && variantLine.endsWith(".m3u8"))

        // 2. KhoPhimResolver tier=cdn accepts AES-128 encrypted segments (non-0x47 ciphertext) and ENC1:-encoded nested sub-playlists
        val embedToken = "jwt_aes_and_nested_enc1"
        val aesManifest = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-TARGETDURATION:6
            #EXT-X-KEY:METHOD=AES-128,URI="https://cdn.example.com/aes.key"
            #EXTINF:5.0,
            https://cdn.example.com/enc_seg0.bin
            #EXT-X-ENDLIST
        """.trimIndent()
        val aesTransport = object : KhoPhimResolver.HttpTransport {
            override suspend fun get(url: String, headers: Map<String, String>, timeoutSec: Long): KhoPhimResolver.TransportResponse {
                return if (url.contains("/stream?")) {
                    KhoPhimResolver.TransportResponse(200, aesManifest, url)
                } else {
                    KhoPhimResolver.TransportResponse(
                        200,
                        """<script>window.__EMBED_DATA__ = {"siteId":1,"videoSourceId":55,"embedToken":"$embedToken","availability":{"has_cdn":true}};</script>""",
                        url,
                    )
                }
            }

            override suspend fun probeFirstBytes(
                url: String,
                headers: Map<String, String>,
                maxBytes: Int,
                timeoutSec: Long,
            ): Pair<Int, ByteArray>? {
                // Pseudo-random AES-128 CBC ciphertext block (first byte 0xA9 != 0x47, not PNG/JPEG/HTML)
                return 206 to byteArrayOf(0xA9.toByte(), 0x3C, 0x71, 0x1E, 0x90.toByte(), 0x55, 0x02, 0xFE.toByte())
            }
        }
        val aesResolver = KhoPhimResolver(customHttpTransport = aesTransport)
        val aesLinks = ArrayList<ExtractorLink>()
        assertTrue(
            aesResolver.resolveSingleEmbedOrDirectUrl(
                providerName = "KhoPhim",
                serverLabel = "Vietsub",
                embedUrl = "https://kp.streamhub.solutions/embed/1/55?ts=1999999999&sig=aes",
                playUrl = null,
                qualityHint = "FHD",
                isCasting = false,
                subtitleCallback = {},
                callback = { aesLinks.add(it) },
            )
        )
        assertEquals(1, aesLinks.size)
        aesResolver.close()

        // 3. Multi-audio Phim lẻ (isMovie = true) emits 1 link per distinct AudioServerKind while skipping duplicate same-language backup
        val hitMovieSources = Collections.synchronizedList(ArrayList<String>())
        val movieApi = KhoPhimApi(
            explicitApiKey = "pk_live_unit_test_token_12345678901234567890",
            httpFetcher = { _, _, _ ->
                NguonCApi.HttpResult(
                    200,
                    """[{"id":1,"episode_label":"Full","slug":"full","order_index":1,"sources":[
                        {"video_source_id":101,"language_name":"Lồng Tiếng","play_url":"https://cdn.example.com/lt1.mp4"},
                        {"video_source_id":102,"language_name":"Lồng Tiếng #2","play_url":"https://cdn.example.com/lt2_dup.mp4"},
                        {"video_source_id":103,"language_name":"Vietsub","play_url":"https://cdn.example.com/vs1.mp4"}
                    ]}]""",
                )
            }
        )
        val movieResolver = KhoPhimResolver()
        val movieLinks = ArrayList<ExtractorLink>()
        assertTrue(
            movieResolver.resolvePayloadAndEmit(
                providerName = "KhoPhim",
                api = movieApi,
                payload = KhoPhimLinkPayload(rawMovieId = 909L, movieSlug = "multi-audio-movie", isMovie = true),
                isCasting = true,
                subtitleCallback = {},
                callback = {
                    hitMovieSources.add(it.url)
                    movieLinks.add(it)
                },
            )
        )
        assertEquals("Multi-audio single movie must emit Lồng Tiếng + Vietsub while skipping duplicate Lồng Tiếng #2", 2, movieLinks.size)
        assertTrue(hitMovieSources.contains("https://cdn.example.com/lt1.mp4"))
        assertTrue(hitMovieSources.contains("https://cdn.example.com/vs1.mp4"))
        assertFalse(hitMovieSources.contains("https://cdn.example.com/lt2_dup.mp4"))
        movieResolver.close()
        movieApi.close()

        // 4. Truncated JSON EOF safety & whitespace-collapsed search cache key
        val truncatedPaged = KhoPhimParser.parsePagedMoviesJson("""{"status":"success","page":1,"items":[{"id":1,"slug":"cut","languages":["Vie""")
        assertNull(truncatedPaged)
        val searchCount = AtomicInteger(0)
        val wsApi = KhoPhimApi(
            explicitApiKey = "pk_live_unit_test_token_12345678901234567890",
            httpFetcher = { _, _, _ ->
                searchCount.incrementAndGet()
                NguonCApi.HttpResult(200, """{"status":"success","page":1,"page_size":24,"total":1,"items":[{"id":1,"slug":"s1","title":"Squid Game"}]}""")
            }
        )
        val wsProv = KhoPhimProvider(api = wsApi)
        assertEquals(1, wsProv.search("  squid    game ", 1).items.size)
        assertEquals(1, wsProv.search("squid game", 1).items.size)
        assertEquals("Collapsed whitespace search queries must share 1 cached search result", 1, searchCount.get())
        wsProv.close()
    }
}
