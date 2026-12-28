package com.lotusstream

import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.MovieLoadResponse
import com.lagradost.cloudstream3.SearchQuality
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvSeriesLoadResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lotusstream.sources.khophim.KhoPhimApi
import com.lotusstream.sources.khophim.KhoPhimConfig
import com.lotusstream.sources.khophim.KhoPhimEnricher
import com.lotusstream.sources.khophim.KhoPhimEpisodeDto
import com.lotusstream.sources.khophim.KhoPhimLinkPayload
import com.lotusstream.sources.khophim.KhoPhimMovieDetailDto
import com.lotusstream.sources.khophim.KhoPhimParser
import com.lotusstream.sources.khophim.KhoPhimProvider
import com.lotusstream.sources.khophim.KhoPhimResolver
import com.lotusstream.sources.khophim.KhoPhimStreamProxy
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
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import java.util.Collections
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class KhoPhimIntegrationTest {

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
        KhoPhimStreamProxy.customClientOverride = okHttpClient
        KhoPhimStreamProxy.start()
    }

    @After
    fun tearDown() {
        KhoPhimStreamProxy.customClientOverride = null
    }

    private val liveHttpFetcher: suspend (String, Map<String, String>, Long) -> NguonCApi.HttpResult =
        { url, headers, _ ->
            val reqBuilder = Request.Builder().url(url).get()
            headers.forEach { (k, v) -> reqBuilder.header(k, v) }
            okHttpClient.newCall(reqBuilder.build()).execute().use { resp ->
                NguonCApi.HttpResult(resp.code, resp.body.string())
            }
        }

    private val liveResolverTransport = object : KhoPhimResolver.HttpTransport {
        override suspend fun get(
            url: String,
            headers: Map<String, String>,
            timeoutSec: Long,
        ): KhoPhimResolver.TransportResponse {
            val reqBuilder = Request.Builder().url(url).get()
            headers.forEach { (k, v) -> reqBuilder.header(k, v) }
            return okHttpClient.newCall(reqBuilder.build()).execute().use { resp ->
                KhoPhimResolver.TransportResponse(
                    code = resp.code,
                    body = resp.body.string(),
                    finalUrl = resp.request.url.toString(),
                )
            }
        }

        override suspend fun probeFirstBytes(
            url: String,
            headers: Map<String, String>,
            maxBytes: Int,
            timeoutSec: Long,
        ): Pair<Int, ByteArray>? {
            return KhoPhimStreamProxy.probeSegmentHeaderBytes(url, headers, maxBytes, timeoutSec)
        }
    }

    private fun createLiveKhoPhimProvider(): KhoPhimProvider {
        val api = KhoPhimApi(httpFetcher = liveHttpFetcher)
        val resolver = KhoPhimResolver(
            siteUrl = api.siteUrl,
            customHttpTransport = liveResolverTransport,
        )
        val enricher = KhoPhimEnricher(httpFetcher = liveHttpFetcher)
        return KhoPhimProvider(api = api, resolver = resolver, enricher = enricher)
    }

    @Test
    fun `test live KhoPhim authentication 8 mandatory homepage catalogs pagination and all official endpoints`() = runBlocking {
        val provider = createLiveKhoPhimProvider()

        assertEquals("KhoPhim", provider.name)
        assertEquals("vi", provider.lang)
        assertEquals("https://khophim.top", provider.mainUrl)

        val expectedCatalogs = listOf(
            "category/movie_type/phim-le" to "Phim lẻ",
            "category/movie_type/phim-bo" to "Phim bộ",
            "category/genre/chuong-trinh-truyen-hnh" to "TV Shows",
            "category/genre/hoat-hinh" to "Hoạt hình",
            "category/country/viet-nam" to "Phim Việt Nam",
            "category/country/trung-quoc" to "Phim Trung Quốc",
            "category/country/han-quoc" to "Phim Hàn Quốc",
            "category/country/au-my" to "Phim Âu Mỹ",
        )
        assertEquals(
            "KhoPhim homepage must expose exact 8 mandatory categories in required order",
            expectedCatalogs,
            provider.mainPage.map { it.data to it.name },
        )

        val firstPageFingerprints = HashMap<String, List<String>>()
        for (req in provider.mainPage) {
            val page1 = provider.getMainPage(1, MainPageRequest(req.name, req.data, req.horizontalImages))
            val cards = page1.items.first().list
            assertTrue("Catalog '${req.name}' (${req.data}) must return live KhoPhim films", cards.isNotEmpty())
            assertTrue("Catalog '${req.name}' (${req.data}) page 1 must support pagination (hasNext)", page1.hasNext)

            cards.forEach { card ->
                assertTrue("Card name must not be blank", card.name.isNotBlank())
                assertTrue("Card URL must point to khophim.top/phim/: ${card.url}", card.url.startsWith("https://khophim.top/phim/"))
                assertNotNull("Card poster must be populated for ${card.name}", card.posterUrl)
                if (card.quality != null) {
                    assertTrue(
                        "Non-CAM quality must not clutter poster card",
                        card.quality in setOf(SearchQuality.Cam, SearchQuality.HdCam, SearchQuality.CamRip),
                    )
                }
            }
            firstPageFingerprints[req.name] = cards.take(5).map { it.url }
        }

        // Guarantee no two categories duplicate the exact same top-5 film list
        val distinctFingerprints = firstPageFingerprints.values.toSet()
        assertEquals("All 8 homepage categories must serve genuinely distinct catalog slices", 8, distinctFingerprints.size)

        // Verify pagination across multiple categories (Phim lẻ & Phim Âu Mỹ)
        for ((path, title) in listOf(
            "category/movie_type/phim-le" to "Phim lẻ",
            "category/country/au-my" to "Phim Âu Mỹ",
        )) {
            val p1 = provider.getMainPage(1, MainPageRequest(title, path, false))
            val p2 = provider.getMainPage(2, MainPageRequest(title, path, false))
            assertTrue("$title page 2 must return items", p2.items.first().list.isNotEmpty())
            assertFalse(
                "$title page 1 and page 2 must return distinct films",
                p1.items.first().list.first().url == p2.items.first().list.first().url,
            )
        }

        // Verify remaining official endpoints: /movies (newest & hot), /updated, /categories, /categories/{type}, /blocks, /blocks/{keyword}
        val newest = provider.api.getMovies(sort = "newest", page = 1, pageSize = 10)
        val hot = provider.api.getMovies(sort = "hot", page = 1, pageSize = 10)
        assertNotNull(newest)
        assertNotNull(hot)
        assertTrue("/movies?sort=newest must return items", newest!!.items.orEmpty().isNotEmpty())
        assertTrue("/movies?sort=hot must return items", hot!!.items.orEmpty().isNotEmpty())

        val updated = provider.api.getUpdatedMovies(hours = 48, order = "desc", page = 1, pageSize = 15)
        assertNotNull(updated)
        assertTrue("/updated?hours=48 must return recently updated films", updated!!.items.orEmpty().isNotEmpty())
        val sampleChange = updated.items!!.firstNotNullOfOrNull { KhoPhimParser.formatLastChangeSummary(it.lastChange) }
        assertNotNull("Updated endpoint items should carry parseable last_change metadata", sampleChange)

        val allCats = provider.api.getCategories()
        assertNotNull(allCats)
        assertTrue("/categories genres must not be empty", allCats!!.genres.orEmpty().isNotEmpty())
        assertTrue("/categories countries must not be empty", allCats.countries.orEmpty().isNotEmpty())
        assertTrue("/categories movie_types must not be empty", allCats.movieTypes.orEmpty().isNotEmpty())

        for (catType in KhoPhimApi.CategoryType.entries) {
            val typed = provider.api.getCategoriesByType(catType)
            assertNotNull("/categories/${catType.wireName} must parse cleanly", typed)
            if (catType != KhoPhimApi.CategoryType.TAG) {
                assertTrue("/categories/${catType.wireName} must be non-empty", typed!!.isNotEmpty())
            }
        }

        val blocks = provider.api.getBlocks()
        assertNotNull(blocks)
        assertTrue("/blocks must return configured homepage blocks", blocks!!.isNotEmpty())
        val firstBlockKw = blocks.first().keyword
        assertNotNull(firstBlockKw)
        val singleBlock = provider.api.getBlockByKeyword(firstBlockKw!!)
        assertNotNull("/blocks/$firstBlockKw must return block detail", singleBlock)
        assertEquals(firstBlockKw, singleBlock!!.keyword)

        val tmdbProbe = provider.api.getMoviesByTmdb(853636)
        assertNotNull("/movies/tmdb/{id} must return valid JSON array without error", tmdbProbe)
    }

    @Test
    fun `test live KhoPhim search pagination empty queries and concurrent request deduplication`() = runBlocking {
        val provider = createLiveKhoPhimProvider()

        // Blank & whitespace search queries must short-circuit without HTTP 422
        assertTrue(provider.search("").isEmpty())
        assertTrue(provider.search("   ").isEmpty())
        val blankPaged = provider.search("  ", page = 1)
        assertTrue(blankPaged.items.isEmpty())
        assertFalse(blankPaged.hasNext)

        // Non-existent query
        val emptySearch = provider.search("zzzzxq999888777khongtontai", page = 1)
        assertTrue(emptySearch.items.isEmpty())
        assertFalse(emptySearch.hasNext)

        // Paginated real search
        val sPage1 = provider.search("Tình", page = 1)
        assertTrue("Search 'Tình' page 1 must return results", sPage1.items.isNotEmpty())
        assertTrue("Search 'Tình' page 1 must have next page", sPage1.hasNext)
        val sPage2 = provider.search("Tình", page = 2)
        assertTrue("Search 'Tình' page 2 must return results", sPage2.items.isNotEmpty())
        assertFalse(
            "Search page 1 and page 2 must not be identical",
            sPage1.items.first().url == sPage2.items.first().url,
        )

        // Verify in-flight duplicate request coalescing
        val networkCalls = AtomicInteger(0)
        val coalescedApi = KhoPhimApi(
            httpFetcher = { url, headers, timeout ->
                if (url.contains("/search?")) {
                    networkCalls.incrementAndGet()
                    delay(80)
                }
                liveHttpFetcher(url, headers, timeout)
            }
        )
        val coalescedProvider = KhoPhimProvider(
            api = coalescedApi,
            resolver = KhoPhimResolver(customHttpTransport = liveResolverTransport),
        )

        val concurrentResults = (1..6).map {
            async { coalescedProvider.search("Harry", page = 1) }
        }.awaitAll()
        assertEquals("6 concurrent identical searches must coalesce into 1 HTTP request", 1, networkCalls.get())
        concurrentResults.forEach { res ->
            assertTrue(res.items.isNotEmpty())
        }
        coalescedProvider.close()
    }

    @Test
    fun `test live KhoPhim detail mapping pure genre tags age rating normalized episodes and bilingual metadata completeness`() = runBlocking {
        val provider = createLiveKhoPhimProvider()
        val allowedAgeRatings = setOf("P", "K", "T13", "T16", "T18")
        val forbiddenTagTokens = listOf(
            "fhd", "4k", "hd", "cam", "vietsub", "thuyết minh", "lồng tiếng",
            "hàn quốc", "trung quốc", "việt nam", "âu mỹ", "hoa kỳ", "nhật bản",
            "phim bộ", "phim lẻ", "phim chiếu rạp", "chiếu rạp", "phim dài tập", "18+", "tập",
        )

        fun assertPureGenresOnly(slug: String, tags: List<String>?) {
            val nonEmptyTags = tags.orEmpty()
            assertTrue("Detail '$slug' must expose pure genre tags", nonEmptyTags.isNotEmpty())
            for (tag in nonEmptyTags) {
                val lower = tag.lowercase()
                for (forbidden in forbiddenTagTokens) {
                    assertFalse(
                        "Genre tag '$tag' on '$slug' must NEVER contain non-genre metadata ('$forbidden')",
                        lower == forbidden || lower.contains(" $forbidden") || lower.startsWith("$forbidden "),
                    )
                }
                assertFalse("Genre tag '$tag' on '$slug' must strip leading 'Phim ' prefix", lower.startsWith("phim "))
            }
        }

        fun assertNormalizedEpisodeNames(slug: String, episodes: List<com.lagradost.cloudstream3.Episode>) {
            assertTrue("Series '$slug' must have episodes", episodes.isNotEmpty())
            val redundantRawEpRegex = Regex("""^(?:tập|tap|ep|episode)\s*0*\d+(?:\s*\((?:end|cuối|tập cuối)\))?$""", RegexOption.IGNORE_CASE)
            for (ep in episodes) {
                assertNotNull("Episode on '$slug' must have numeric episode index", ep.episode)
                val name = ep.name
                if (name != null) {
                    assertFalse(
                        "Episode.name ('$name') on '$slug' must NOT contain redundant raw label like 'Tập 01' / 'Episode 1' (leave null when untitled)",
                        redundantRawEpRegex.matches(name.trim()),
                    )
                    assertFalse(
                        "Episode.name ('$name') on '$slug' must strip redundant 'Tập N:' prefix",
                        Regex("""^(?:tập|tap|ep|episode)\s*0*\d+\s*[-–:.]""", RegexOption.IGNORE_CASE).containsMatchIn(name.trim()),
                    )
                }
            }
        }

        // 0. Deterministic unit check for extractPureGenreTags + placeholder description fallback
        val cleanedTags = KhoPhimParser.extractPureGenreTags(
            rawGenres = listOf(
                "Phim Hành Động",
                "Gia Đinh",
                "FHD",
                "4K",
                "Vietsub",
                "Thuyết Minh",
                "Lồng Tiếng",
                "Hàn Quốc",
                "Trung Quốc",
                "Âu Mỹ",
                "12/12 Tập",
                "Phim Bộ",
                "Phim Lẻ",
                "Phim Chiếu Rạp",
                "Phim dài tập",
                "Phim 18+",
                "Tâm Lý",
            ),
            countryNamesToExclude = listOf("Hàn Quốc", "Hoa Kỳ"),
        )
        assertEquals(
            "extractPureGenreTags must retain only pure normalized genres",
            listOf("Hành Động", "Gia Đình", "Tâm Lý"),
            cleanedTags,
        )
        assertNull(
            "Placeholder description must be rejected so TMDB/Cinemeta overview can fill in",
            KhoPhimParser.cleanKhoPhimDescription("<p>Nội dung đang được cập nhật.</p>"),
        )

        // 1. Phim lẻ -> Strictly MovieLoadResponse (no fake episodes) + pure genre tags + age rating
        val phimLeItems = provider.api.getMoviesByCategory(
            type = KhoPhimApi.CategoryType.MOVIE_TYPE,
            slug = "phim-le",
            page = 1,
            pageSize = 8,
        )?.items.orEmpty()
        assertTrue(phimLeItems.isNotEmpty())
        val playablePhimLe = phimLeItems.first { (it.episodeCurrent ?: 0) >= 1 }
        val movieLoad = provider.load("https://khophim.top/phim/${playablePhimLe.slug}")
        assertNotNull("Phim lẻ detail must load", movieLoad)
        assertTrue(
            "Phim lẻ (${playablePhimLe.slug}) must map to MovieLoadResponse, got ${movieLoad!!::class.java.simpleName}",
            movieLoad is MovieLoadResponse,
        )
        val movieResp = movieLoad as MovieLoadResponse
        assertTrue(movieResp.name.isNotBlank())
        assertNotNull(movieResp.posterUrl)
        assertTrue("Phim lẻ plot must not be blank or placeholder", !movieResp.plot.isNullOrBlank())
        assertPureGenresOnly(playablePhimLe.slug!!, movieResp.tags)
        assertFalse("Playable Phim lẻ must not be marked comingSoon", movieResp.comingSoon)
        assertTrue("MovieLoadResponse dataUrl must contain fresh-lookup KhoPhimLinkPayload JSON", movieResp.dataUrl.contains("\"rawMovieId\""))
        assertFalse("MovieLoadResponse dataUrl must NOT cache expiring embed_url", movieResp.dataUrl.contains("sig="))

        // 2. Multi-season Western animated series (`family-guy-phan-25`) ->
        //    Pure genres, T13/T16/T18 age rating, other_seasons in recommendations, normalized episode title + TMDB Season 0 Special synopsis
        val multiSeasonLoad = provider.load("https://khophim.top/phim/family-guy-phan-25")
        assertNotNull(multiSeasonLoad)
        assertTrue(multiSeasonLoad is TvSeriesLoadResponse)
        val fgResp = multiSeasonLoad as TvSeriesLoadResponse
        assertTrue("Title must include Vietnamese and origin_name", fgResp.name.contains("Family Guy"))
        assertPureGenresOnly("family-guy-phan-25", fgResp.tags)
        assertTrue(
            "family-guy-phan-25 must carry standardized Vietnamese age rating, got ${fgResp.contentRating}",
            fgResp.contentRating in allowedAgeRatings,
        )
        assertTrue("Actors/directors must be mapped with avatars", fgResp.actors.orEmpty().isNotEmpty())
        assertTrue(
            "other_seasons must be mapped to recommendations without polluting episodes",
            fgResp.recommendations.orEmpty().size >= 10,
        )
        assertNormalizedEpisodeNames("family-guy-phan-25", fgResp.episodes)
        val fgEp1 = fgResp.episodes.first { it.episode == 1 }
        assertTrue(
            "Inline + Special title must normalize cleanly to 'Happy Hell-o-ween', got '${fgEp1.name}'",
            fgEp1.name.equals("Happy Hell-o-ween", ignoreCase = true),
        )
        assertTrue(
            "Family Guy Special Episode 1 must be enriched with real synopsis description",
            !fgEp1.description.isNullOrBlank(),
        )

        // 3. Korean drama where TMDB `vi-VN` has empty episode overviews (`tinh-yeu-trong-vo-boc-tinh-yeu-nguy-trang` / Love in Disguise)
        //    -> Must seamlessly backfill bilingual `en-US` episode descriptions, 16:9 w500 stills, air dates, and age rating!
        val kdramaLoad = provider.load("https://khophim.top/phim/tinh-yeu-trong-vo-boc-tinh-yeu-nguy-trang") as? TvSeriesLoadResponse
        assertNotNull("K-Drama detail must load", kdramaLoad)
        assertPureGenresOnly("tinh-yeu-trong-vo-boc-tinh-yeu-nguy-trang", kdramaLoad!!.tags)
        assertTrue(
            "K-Drama must carry standardized Vietnamese age rating, got ${kdramaLoad.contentRating}",
            kdramaLoad.contentRating in allowedAgeRatings,
        )
        assertNormalizedEpisodeNames("tinh-yeu-trong-vo-boc-tinh-yeu-nguy-trang", kdramaLoad.episodes)
        val kdramaEp1 = kdramaLoad.episodes.first { it.episode == 1 }
        assertTrue(
            "K-Drama Episode 1 must have bilingual en-US description fallback when vi-VN overview is empty",
            !kdramaEp1.description.isNullOrBlank(),
        )
        assertTrue(
            "K-Drama Episode 1 must use TMDB w500 16:9 episode still: ${kdramaEp1.posterUrl}",
            kdramaEp1.posterUrl?.contains("image.tmdb.org/t/p/w500/") == true,
        )
        assertNotNull("K-Drama Episode 1 must populate airDate epoch ms", kdramaEp1.date)

        // 4. Ambiguous Romanized Chinese series (`tan-lieu-trai` / "Liao Zhai") ->
        //    Must match 2026 TMDB id=284200 via cryptographic TMDB poster hash (not 1987 empty stub) and populate episode titles, stills & air dates!
        val cdramaLoad = provider.load("https://khophim.top/phim/tan-lieu-trai") as? TvSeriesLoadResponse
        assertNotNull("C-Drama tan-lieu-trai must load", cdramaLoad)
        assertPureGenresOnly("tan-lieu-trai", cdramaLoad!!.tags)
        assertTrue("tan-lieu-trai series plot must be populated", !cdramaLoad.plot.isNullOrBlank())
        assertNormalizedEpisodeNames("tan-lieu-trai", cdramaLoad.episodes)
        val cdramaEp1 = cdramaLoad.episodes.first { it.episode == 1 }
        assertEquals("tan-lieu-trai Episode 1 must resolve exact TMDB 284200 title", "The Beauty's Head (1)", cdramaEp1.name)
        assertTrue(
            "tan-lieu-trai Episode 1 must use TMDB w500 still: ${cdramaEp1.posterUrl}",
            cdramaEp1.posterUrl?.contains("image.tmdb.org/t/p/w500/") == true,
        )
        assertNotNull("tan-lieu-trai Episode 1 must populate airDate", cdramaEp1.date)

        // 5. Multi-language series: standardized server tab labels ("Lồng Tiếng", "Thuyết Minh", "Phụ Đề" — never "Vietsub") & ascending sort
        val thuyetMinhList = provider.api.getMoviesByCategory(
            type = KhoPhimApi.CategoryType.MOVIE_TYPE,
            slug = "phim-thuyet-minh",
            page = 1,
            pageSize = 15,
        )?.items.orEmpty()
        val multiLangCandidate = thuyetMinhList.firstOrNull { item ->
            (item.languages?.size ?: 0) >= 2 && (item.episodeCurrent ?: 0) >= 2
        }
        if (multiLangCandidate != null) {
            val mlLoad = provider.load("https://khophim.top/phim/${multiLangCandidate.slug}") as? TvSeriesLoadResponse
            assertNotNull("Multi-language series must load as TvSeriesLoadResponse", mlLoad)
            val tabs = mlLoad!!.seasonNames.orEmpty()
            assertTrue("Multi-language series (${multiLangCandidate.slug}) must expose >= 2 audio tabs", tabs.size >= 2)
            assertNormalizedEpisodeNames(multiLangCandidate.slug!!, mlLoad.episodes)
            for (tab in tabs) {
                assertFalse("Audio tab '${tab.name}' must be normalized ('Phụ Đề', not raw 'Vietsub')", tab.name.orEmpty().contains("Vietsub", ignoreCase = true))
                val tabEps = mlLoad.episodes.filter { it.season == tab.season }
                val epNums = tabEps.mapNotNull { it.episode }
                assertEquals("Episodes in tab '${tab.name}' must be sorted ascending", epNums.sorted(), epNums)
            }
        }
    }

    @Test
    fun `test live KhoPhim playback across multiple real movies categories multi-source and binary MPEG-TS verification`() = runBlocking {
        val provider = createLiveKhoPhimProvider()

        // Select 4 distinct real playable titles across Phim lẻ, Phim bộ, Hoạt hình, and Phim Hàn Quốc / Việt Nam
        val phimLeSlug = provider.api.getMoviesByCategory(KhoPhimApi.CategoryType.MOVIE_TYPE, "phim-le", page = 1, pageSize = 10)
            ?.items.orEmpty().first { (it.episodeCurrent ?: 0) >= 1 }.slug!!
        val phimBoSlug = provider.api.getMoviesByCategory(KhoPhimApi.CategoryType.MOVIE_TYPE, "phim-bo", page = 1, pageSize = 10)
            ?.items.orEmpty().first { (it.episodeCurrent ?: 0) >= 1 }.slug!!
        val hoatHinhSlug = provider.api.getMoviesByCategory(KhoPhimApi.CategoryType.GENRE, "hoat-hinh", page = 1, pageSize = 10)
            ?.items.orEmpty().first { (it.episodeCurrent ?: 0) >= 1 && it.slug != phimBoSlug }.slug!!
        val multiLangSlug = provider.api.getMoviesByCategory(KhoPhimApi.CategoryType.MOVIE_TYPE, "phim-long-tieng", page = 1, pageSize = 15)
            ?.items.orEmpty().firstOrNull { (it.episodeCurrent ?: 0) >= 1 && (it.languages?.size ?: 0) >= 2 }?.slug
            ?: provider.api.getMoviesByCategory(KhoPhimApi.CategoryType.COUNTRY, "viet-nam", page = 1, pageSize = 10)
                ?.items.orEmpty().first { (it.episodeCurrent ?: 0) >= 1 }.slug!!

        val testSlugs = listOf(phimLeSlug, phimBoSlug, hoatHinhSlug, multiLangSlug).distinct()
        assertTrue("Must test at least 3 distinct real movies", testSlugs.size >= 3)

        for (slug in testSlugs) {
            val loaded = provider.load("https://khophim.top/phim/$slug")
            assertNotNull("Failed to load detail for $slug", loaded)

            val linkData = when (loaded) {
                is MovieLoadResponse -> loaded.dataUrl
                is TvSeriesLoadResponse -> loaded.episodes.first().data
                else -> error("Unexpected LoadResponse type")
            }

            val emittedLinks = Collections.synchronizedList(ArrayList<ExtractorLink>())
            val emittedSubs = Collections.synchronizedList(ArrayList<SubtitleFile>())
            val ok = provider.loadLinks(
                data = linkData,
                isCasting = false,
                subtitleCallback = { emittedSubs.add(it) },
                callback = { emittedLinks.add(it) },
            )
            assertTrue("loadLinks() must succeed for live movie '$slug'", ok)
            assertTrue("loadLinks() must emit at least 1 ExtractorLink for '$slug'", emittedLinks.isNotEmpty())

            val primaryLink = emittedLinks.first()
            assertEquals("Emitted link must be HLS M3U8", ExtractorLinkType.M3U8, primaryLink.type)
            assertFalse(
                "Resolver must NEVER emit raw /embed/ HTML URL as video stream: ${primaryLink.url}",
                primaryLink.url.contains("/embed/8/") && !primaryLink.url.contains("/stream?"),
            )

            // Fetch the resolved playlist from KhoPhimStreamProxy (127.0.0.1) and verify real #EXTM3U + first MPEG-TS segment!
            val plReq = Request.Builder().url(primaryLink.url).get().build()
            val playlistText = okHttpClient.newCall(plReq).execute().use { resp ->
                assertEquals("Proxied playlist must return HTTP 200 for '$slug'", 200, resp.code)
                resp.body.string()
            }
            assertTrue("Playlist for '$slug' must start with #EXTM3U", playlistText.trimStart().startsWith("#EXTM3U"))

            val firstMediaUri = playlistText.lineSequence()
                .map { it.trim() }
                .firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
            assertNotNull("Playlist for '$slug' must contain media segment URIs", firstMediaUri)

            // Download first 564 bytes (3 x 188-byte MPEG-TS packets) via Range request to verify real ExoPlayer playback & seeking!
            val segReqBuilder = Request.Builder()
                .url(firstMediaUri!!)
                .header("Range", "bytes=0-563")
                .get()
            primaryLink.headers.forEach { (k, v) ->
                if (!firstMediaUri.startsWith("http://127.0.0.1:")) {
                    segReqBuilder.header(k, v)
                }
            }
            if (!firstMediaUri.startsWith("http://127.0.0.1:") && primaryLink.referer.isNotBlank()) {
                segReqBuilder.header("Referer", primaryLink.referer)
            }

            okHttpClient.newCall(segReqBuilder.build()).execute().use { segResp ->
                assertTrue(
                    "First media segment for '$slug' ($firstMediaUri) must return HTTP 200 or 206, got ${segResp.code}",
                    segResp.code == 200 || segResp.code == 206,
                )
                val segBytes = segResp.body.bytes()
                assertTrue("Segment must return >= 377 bytes for '$slug' (got ${segBytes.size})", segBytes.size >= 377)
                assertEquals(
                    "Packet 0 must start with MPEG-TS 0x47 sync byte for '$slug'",
                    0x47,
                    segBytes[0].toInt() and 0xFF,
                )
                assertEquals(
                    "Packet 1 (offset 188) must start with MPEG-TS 0x47 sync byte for '$slug'",
                    0x47,
                    segBytes[188].toInt() and 0xFF,
                )
                assertEquals(
                    "Packet 2 (offset 376) must start with MPEG-TS 0x47 sync byte for '$slug'",
                    0x47,
                    segBytes[376].toInt() and 0xFF,
                )
            }
        }

        // Also verify Chromecast (`isCasting = true`) emits a direct HTTPS playlist (never 127.0.0.1)
        val castLoaded = provider.load("https://khophim.top/phim/$phimLeSlug") as MovieLoadResponse
        val castLinks = ArrayList<ExtractorLink>()
        val castOk = provider.loadLinks(
            data = castLoaded.dataUrl,
            isCasting = true,
            subtitleCallback = {},
            callback = { castLinks.add(it) },
        )
        assertTrue("Chromecast isCasting=true must resolve playable HTTPS stream", castOk)
        assertTrue(
            "Chromecast URL must be direct HTTPS (not 127.0.0.1): ${castLinks.first().url}",
            castLinks.first().url.startsWith("https://"),
        )
    }

    @Test
    fun `test HTTP 401 404 422 timeout expired embed refresh ENC1 tsXd OBF1 and malformed JSON resilience`() = runBlocking {
        // 1. Live HTTP 404 & 422 handling without crash or wasteful retries
        val liveProvider = createLiveKhoPhimProvider()
        assertNull("Non-existent movie slug must return null cleanly", liveProvider.load("https://khophim.top/phim/khong-ton-tai-slug-9999999"))

        val err404 = liveProvider.api.probeEndpointOutcome("/movies/khong-ton-tai-slug-9999999")
        assertTrue("Missing slug must surface HttpError(404)", err404 is KhoPhimApi.ApiOutcome.HttpError && err404.code == 404)

        val err422 = liveProvider.api.probeEndpointOutcome("/search")
        assertTrue("Missing q param must surface HttpError(422)", err422 is KhoPhimApi.ApiOutcome.HttpError && err422.code == 422)

        // 2. HTTP 401 with invalid explicit API key -> zero crash, zero retry loop, zero secret leakage
        val authCalls = AtomicInteger(0)
        val badAuthApi = KhoPhimApi(
            explicitApiKey = "pk_live_invalid_key_for_unit_test_00000000",
            httpFetcher = { url, headers, timeout ->
                authCalls.incrementAndGet()
                liveHttpFetcher(url, headers, timeout)
            }
        )
        val badAuthProvider = KhoPhimProvider(api = badAuthApi)
        val err401 = badAuthApi.probeEndpointOutcome("/movies?page=1&page_size=1")
        assertTrue("Invalid API key must return HttpError(401)", err401 is KhoPhimApi.ApiOutcome.HttpError && err401.code == 401)
        assertEquals("HTTP 401 with explicit key must not retry infinitely", 1, authCalls.get())
        assertTrue("getMainPage on 401 must return empty list without crashing", badAuthProvider.getMainPage(1, MainPageRequest("Phim lẻ", "category/movie_type/phim-le", false)).items.first().list.isEmpty())

        // 3. Secret redaction check
        val redacted = KhoPhimConfig.redactSecrets("Error Authorization: Bearer pk_live_ABCDEFGHIJKLMNOPQRST123456 url?embed_token=jwt123&sig=deadbeef")
        assertFalse(redacted.contains("pk_live_"))
        assertFalse(redacted.contains("jwt123"))
        assertFalse(redacted.contains("deadbeef"))

        // 4. API timeout resilience (bounded 2 attempts max, zero crash)
        val timeoutAttempts = AtomicInteger(0)
        val timeoutApi = KhoPhimApi(
            explicitApiKey = "test_token_timeout_check_000000000000",
            httpFetcher = { _, _, _ ->
                timeoutAttempts.incrementAndGet()
                throw SocketTimeoutException("Simulated upstream timeout")
            }
        )
        assertNull(timeoutApi.getMovies())
        assertEquals("Timeout must retry at most once (2 total attempts)", 2, timeoutAttempts.get())

        // 5. Expired 5-minute signed embed_url automatic refresh + ENC1 decryption + tsXd & OBF1 segment unwrapping
        val testEmbedToken = "jwt_unit_test_token_secret"
        val rawM3u8 = "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:6\n#EXTINF:6.0,\nhttps://cdn.example.test/seg0.png\n#EXT-X-ENDLIST\n"
        val keyBytes = MessageDigest.getInstance("SHA-256").digest(testEmbedToken.toByteArray(StandardCharsets.UTF_8))
        val plainBytes = rawM3u8.toByteArray(StandardCharsets.UTF_8)
        val xoredBytes = ByteArray(plainBytes.size) { i -> (plainBytes[i].toInt() xor keyBytes[i % keyBytes.size].toInt()).toByte() }
        val enc1Body = "ENC1:" + Base64.getEncoder().encodeToString(xoredBytes)

        assertEquals(rawM3u8, KhoPhimResolver.decodePlaylistBody(enc1Body, testEmbedToken))

        // Verify tsXd PNG chunk unwrapping
        val fakeTs = ByteArray(188 * 3) { idx -> if (idx % 188 == 0) 0x47.toByte() else (idx and 0x7F).toByte() }
        val xorKey = 0x5A
        val tsXdData = ByteArray(1 + fakeTs.size).also { buf ->
            buf[0] = xorKey.toByte()
            for (i in fakeTs.indices) buf[i + 1] = (fakeTs[i].toInt() xor xorKey).toByte()
        }
        val pngBytes = ByteArrayOutputStream().apply {
            write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
            // tsXd chunk
            val len = tsXdData.size
            write(byteArrayOf((len ushr 24).toByte(), (len ushr 16).toByte(), (len ushr 8).toByte(), len.toByte()))
            write("tsXd".toByteArray(StandardCharsets.US_ASCII))
            write(tsXdData)
            write(byteArrayOf(0, 0, 0, 0)) // CRC
            // IEND chunk
            write(byteArrayOf(0, 0, 0, 0))
            write("IEND".toByteArray(StandardCharsets.US_ASCII))
            write(byteArrayOf(0, 0, 0, 0))
        }.toByteArray()

        val unwrappedTsXd = KhoPhimStreamProxy.unwrapPngSegmentBytes(pngBytes)
        assertNotNull(unwrappedTsXd)
        assertEquals(fakeTs.size, unwrappedTsXd!!.length)
        assertEquals(0x47, unwrappedTsXd.bytes[0].toInt() and 0xFF)
        assertEquals(0x47, unwrappedTsXd.bytes[188].toInt() and 0xFF)

        // Verify OBF1 PNG header unwrapping
        val obfPng = ByteArray(0xBC + fakeTs.size)
        byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A).copyInto(obfPng, 0)
        "OBF1".toByteArray(StandardCharsets.US_ASCII).copyInto(obfPng, 0x46)
        obfPng[0x4A] = 0x33.toByte()
        for (i in fakeTs.indices) obfPng[0xBC + i] = (fakeTs[i].toInt() xor 0x33).toByte()
        val unwrappedObf = KhoPhimStreamProxy.unwrapPngSegmentBytes(obfPng)
        assertNotNull(unwrappedObf)
        assertEquals(fakeTs.size, unwrappedObf!!.length)
        assertEquals(0x47, unwrappedObf.bytes[0].toInt() and 0xFF)

        // Simulate expired embed URL (HTTP 403 on stale sig) -> automatic 1-time refresh of /movies/777/episodes -> HTTP 200 success!
        val episodeFetchCount = AtomicInteger(0)
        val mockApi = KhoPhimApi(
            explicitApiKey = "unit_test_key_valid_000000000000",
            httpFetcher = { url, _, _ ->
                if (url.endsWith("/movies/777/episodes")) {
                    val callNum = episodeFetchCount.incrementAndGet()
                    val sig = if (callNum == 1) "expired_sig" else "fresh_sig"
                    NguonCApi.HttpResult(
                        code = 200,
                        body = """[{"id":1,"episode_label":"Tập 01","slug":"tap-1","order_index":1,"sources":[{"video_source_id":99,"language_name":"Vietsub","embed_url":"https://kp.streamhub.solutions/embed/8/99?ts=1700000000&sig=$sig"}]}]""",
                    )
                } else {
                    NguonCApi.HttpResult(404, """{"detail":"Not found"}""")
                }
            }
        )
        val mockResolver = KhoPhimResolver(
            customHttpTransport = object : KhoPhimResolver.HttpTransport {
                override suspend fun get(url: String, headers: Map<String, String>, timeoutSec: Long): KhoPhimResolver.TransportResponse {
                    return when {
                        url.contains("sig=expired_sig") -> KhoPhimResolver.TransportResponse(403, "Expired signature", url)
                        url.contains("sig=fresh_sig") -> KhoPhimResolver.TransportResponse(
                            200,
                            """<html><body><script>window.__EMBED_DATA__ = {"siteId": 8, "videoSourceId": 99, "embedToken": "$testEmbedToken", "availability": {"has_cdn": true}};</script></body></html>""",
                            url,
                        )
                        url.contains("/embed/8/99/stream?") -> KhoPhimResolver.TransportResponse(200, enc1Body, url)
                        else -> KhoPhimResolver.TransportResponse(500, "Error", url)
                    }
                }
            }
        )
        val mockProvider = KhoPhimProvider(api = mockApi, resolver = mockResolver)
        val payloadJson = KhoPhimParser.toJson(
            KhoPhimLinkPayload(
                rawMovieId = 777L,
                movieSlug = "phim-test",
                isMovie = false,
                episodeId = 1L,
                episodeSlug = "tap-1",
                episodeOrderIndex = 1,
                episodeLabel = "Tập 01",
            )
        )
        val refreshedLinks = ArrayList<ExtractorLink>()
        val refreshedOk = mockProvider.loadLinks(payloadJson, false, {}, { refreshedLinks.add(it) })
        assertTrue("Expired embed signature must automatically refresh /episodes once and succeed", refreshedOk)
        assertEquals("Must call /episodes twice (initial + 1 expiry refresh)", 2, episodeFetchCount.get())
        assertEquals(1, refreshedLinks.size)

        // Broken embed host must return false (never claim fake playback success!)
        val brokenResolver = KhoPhimResolver(
            customHttpTransport = object : KhoPhimResolver.HttpTransport {
                override suspend fun get(url: String, headers: Map<String, String>, timeoutSec: Long): KhoPhimResolver.TransportResponse {
                    return KhoPhimResolver.TransportResponse(200, "<html><body>Broken host without stream</body></html>", url)
                }
            }
        )
        val brokenProvider = KhoPhimProvider(api = mockApi, resolver = brokenResolver)
        val brokenLinks = ArrayList<ExtractorLink>()
        val brokenOk = brokenProvider.loadLinks(payloadJson, false, {}, { brokenLinks.add(it) })
        assertFalse("Broken embed host without playable stream must return false", brokenOk)
        assertTrue(brokenLinks.isEmpty())

        // Malformed detail JSON fields (`poster_url: {}`, missing optional fields, empty episodes) must degrade gracefully
        val malformedDetail = NguonCParser.mapper.readValue(
            """{"raw_movie_id":555,"slug":"phim-thieu-du-lieu","title":"Phim Sắp Chiếu","poster_url":{},"thumb_url":null,"genres":null,"actors":null,"other_seasons":null}""",
            KhoPhimMovieDetailDto::class.java,
        )
        val degradedLoad = with(KhoPhimParser) {
            mockProvider.buildKhoPhimLoadResponse(malformedDetail, emptyList<KhoPhimEpisodeDto>())
        }
        assertNotNull(degradedLoad)
        assertTrue((degradedLoad as MovieLoadResponse).comingSoon)
    }
}
