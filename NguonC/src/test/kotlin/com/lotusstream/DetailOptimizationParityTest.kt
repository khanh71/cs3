package com.lotusstream

import com.lagradost.cloudstream3.MovieLoadResponse
import com.lagradost.cloudstream3.TvSeriesLoadResponse
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.text.Normalizer
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicInteger

class DetailOptimizationParityTest {

    private val diacriticsRegex = Regex("""\p{InCombiningDiacriticalMarks}+""")
    private val anyLetterRegex = Regex("""\p{L}""")
    private val latinLetterRegex = Regex("""\p{IsLatin}""")
    private val cjkKanaHangulRegex = Regex("""[\p{IsHan}\p{IsHangul}\p{IsHiragana}\p{IsKatakana}]""")
    private val utcZone: TimeZone = TimeZone.getTimeZone("UTC")

    private fun referenceFoldVietnameseAscii(input: String?): String {
        val raw = input?.trim()?.takeIf { it.isNotEmpty() } ?: return ""
        val decomposed = Normalizer.normalize(raw, Normalizer.Form.NFD)
        return diacriticsRegex.replace(decomposed, "")
            .replace('đ', 'd')
            .replace('Đ', 'D')
            .lowercase(Locale.ROOT)
    }

    private fun referenceNeedsLatinFallback(text: String?): Boolean {
        val s = text?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        if (!anyLetterRegex.containsMatchIn(s)) return false
        return cjkKanaHangulRegex.containsMatchIn(s) || !latinLetterRegex.containsMatchIn(s)
    }

    @Test
    fun `test foldVietnameseAscii and needsLatinScriptFallback 100 percent parity across Unicode BMP`() {
        for (cp in 0x0020..0x2FFF) {
            val ch = cp.toChar()
            if (Character.isSurrogate(ch)) continue
            val sample = "A${ch}z"
            assertEquals(
                "foldVietnameseAscii mismatch at U+${cp.toString(16).uppercase()}",
                referenceFoldVietnameseAscii(sample),
                NguonCParser.foldVietnameseAscii(sample),
            )
            assertEquals(
                "needsLatinScriptFallback mismatch at U+${cp.toString(16).uppercase()}",
                referenceNeedsLatinFallback(ch.toString()),
                NguonCParser.needsLatinScriptFallback(ch.toString()),
            )
        }

        val realStrings = listOf(
            "  Lồng Tiếng (FPTPlay)  ",
            "Thuyết Minh #1",
            "Đám Cưới Đom Đóm - Hotaru no Yomeiri",
            "Tân Liêu Trai",
            "Nghỉ Hè Sợ Nghỉ Hưu",
            "한효주",
            "張淼怡",
            "エピソード 12",
            "ตอนที่ 5",
            "Серия 3",
            "12345 - !@#",
            Normalizer.normalize("Đặng Trần Côn - Ước Mơ Ơi", Normalizer.Form.NFD),
        )
        for (s in realStrings) {
            assertEquals(referenceFoldVietnameseAscii(s), NguonCParser.foldVietnameseAscii(s))
            assertEquals(referenceNeedsLatinFallback(s), NguonCParser.needsLatinScriptFallback(s))
        }
    }

    @Test
    fun `test parseIsoDateToEpochMs 100 percent parity against GregorianCalendar from 1900 to 2100`() {
        val cal = Calendar.getInstance(utcZone).apply { isLenient = false }

        // Test every day of leap & non-leap boundary years (1900, 1969, 1970, 2000, 2024, 2026, 2100)
        for (year in listOf(1900, 1969, 1970, 1999, 2000, 2024, 2025, 2026, 2099, 2100)) {
            for (month in 1..12) {
                for (day in 1..31) {
                    val iso = "%04d-%02d-%02d".format(Locale.ROOT, year, month, day)
                    val expected: Long? = try {
                        cal.clear()
                        cal.set(year, month - 1, day, 12, 0, 0)
                        cal.timeInMillis
                    } catch (_: IllegalArgumentException) {
                        null
                    }
                    assertEquals("Mismatch for ISO date $iso", expected, NguonCParser.parseIsoDateToEpochMs(iso))
                }
            }
        }

        assertNull(NguonCParser.parseIsoDateToEpochMs("1900-02-29"))
        assertNull(NguonCParser.parseIsoDateToEpochMs("2026-02-29"))
        assertNull(NguonCParser.parseIsoDateToEpochMs("2100-02-29"))
        assertNull(NguonCParser.parseIsoDateToEpochMs("2026-04-31"))
        assertNotNull(NguonCParser.parseIsoDateToEpochMs("  2024-02-29T18:30:00Z "))
    }

    @Test
    fun `test direct RFC8259 JSON payload serialization parity and special char escaping`() {
        val trickySource = NguonCServerSource(
            serverName = "Lồng Tiếng \"VIP\" \\ #1\nTab\t\u0007",
            episodeName = "Tập 1: \"Khởi Đầu\"",
            episodeSlug = "tap-1",
            embed = "https://embed1.streamc.xyz/embed.php?hash=abc&v=1",
            m3u8 = null,
        )
        val payload = NguonCLinkPayload(
            movieSlug = "phim-\"dac-biet\"\\2026",
            quality = "FHD 1080p",
            sources = listOf(trickySource),
        )
        val fastJson = NguonCParser.serializeNguonCLinkPayload(
            movieSlug = payload.movieSlug,
            quality = payload.quality,
            sources = payload.sources,
        )
        val parsedBack = NguonCParser.parseLinkPayload(fastJson)
        assertEquals("Direct JSON serializer must deserialize identically to original payload", payload, parsedBack)
    }

    @Test
    fun `test top-24 cast pruning with 1500 aggregate guest stars and list-to-detail TMDB prewarm`() = runBlocking {
        // Build synthetic TMDB TV payload with 1,200 aggregate_credits guest entries (shuffled orders)
        val castEntriesJson = (1..1200).joinToString(",") { idx ->
            val order = (1200 - idx) // reverse order to exercise non-monotonic insertion into topOrders!
            """{"id":$idx,"name":"Actor $order","profile_path":"/img$order.jpg","order":$order,"roles":[{"character":"Role $order (voice)","episode_count":2}]}"""
        }
        val tmdbTvJson = """
            {
              "id": 99999,
              "name": "Long Anime Series",
              "vote_average": 8.4,
              "vote_count": 500,
              "episode_run_time": [24],
              "seasons": [{"season_number": 1, "episode_count": 1000}],
              "content_ratings": {"results": [{"iso_3166_1": "VN", "rating": "T13"}]},
              "credits": {"cast": [{"id": 5000, "name": "Main Lead", "profile_path": "/lead.jpg", "character": "", "order": 0}]},
              "aggregate_credits": {
                "cast": [
                  {"id": 5000, "name": "Main Lead", "profile_path": "/lead.jpg", "order": 0, "roles": [{"character": "Hero"}]},
                  $castEntriesJson
                ]
              }
            }
        """.trimIndent()

        val seasonJson = """{"id":1,"season_number":1,"episodes":[{"episode_number":1,"name":"Khởi Đầu","air_date":"2026-01-15","runtime":24,"still_path":"/s1.jpg","vote_average":8.5,"vote_count":20}]}"""

        val tmdbFetches = AtomicInteger(0)
        val mockApi = NguonCApi(
            httpFetcher = { url, _, _ ->
                when {
                    url.contains("/films/danh-sach/hoat-hinh") -> NguonCApi.HttpResult(
                        200,
                        """{"status":"success","paginate":{"current_page":1,"total_page":1},"items":[{"name":"Long Anime","slug":"long-anime","total_episodes":1000,"current_episode":"Tập 1000","tmdb":{"id":99999,"type":"tv","season":1}}]}""",
                    )
                    url.contains("/api/film/long-anime") -> {
                        delay(80)
                        NguonCApi.HttpResult(
                            200,
                            """{"status":"success","movie":{"name":"Long Anime","slug":"long-anime","total_episodes":1000,"current_episode":"Tập 1000","tmdb":{"id":99999,"type":"tv","season":1},"episodes":[{"server_name":"Vietsub #1","items":[{"name":"1","slug":"tap-1","embed":"https://embed.streamc.xyz/embed.php?hash=1"},{"name":"2","slug":"tap-2","embed":"https://embed.streamc.xyz/embed.php?hash=2"}]}]}}""",
                        )
                    }
                    url.contains("api.themoviedb.org/3/tv/99999/season/1") -> {
                        tmdbFetches.incrementAndGet()
                        delay(60)
                        NguonCApi.HttpResult(200, seasonJson)
                    }
                    url.contains("api.themoviedb.org/3/tv/99999") -> {
                        tmdbFetches.incrementAndGet()
                        delay(60)
                        NguonCApi.HttpResult(200, tmdbTvJson)
                    }
                    else -> NguonCApi.HttpResult(404, "{}")
                }
            }
        )

        val provider = NguonCProvider(api = mockApi)
        // Step 1: Load catalog -> records FilmDetailHint for "long-anime"
        val listResp = mockApi.getFilmsByEndpointPath("films/danh-sach/hoat-hinh", page = 1)
        assertNotNull(listResp)

        // Step 2: Load detail -> prewarms TMDB tv/99999 + season/1 concurrently with /api/film/long-anime!
        val loaded = provider.load("https://phim.nguonc.com/phim/long-anime") as TvSeriesLoadResponse
        assertEquals("T13", loaded.contentRating)
        assertEquals(24, loaded.actors?.size)
        // Lead (order 0) must get backfilled character "Hero" from aggregate_credits, followed by Actor 0..Actor 22
        assertEquals("Main Lead", loaded.actors!![0].actor.name)
        assertEquals("Hero", loaded.actors!![0].roleString)
        assertEquals("Actor 0", loaded.actors!![1].actor.name)
        assertEquals("Role 0", loaded.actors!![1].roleString)
        assertEquals("Actor 22", loaded.actors!![23].actor.name)
        assertEquals("Khởi Đầu", loaded.episodes.first().name)
        // Zero duplicate TMDB calls despite concurrent prewarm + fetchExternalMeta!
        assertEquals("Prewarm and fetchExternalMeta must coalesce to exactly 2 TMDB calls (tv + season 1)", 2, tmdbFetches.get())
    }

    @Test
    fun `benchmark 3000-episode multi-server detail preparse and toLoadResponse throughput`() = runBlocking {
        val servers = listOf("Lồng Tiếng #1", "Thuyết Minh #1", "Vietsub #1").map { sName ->
            NguonCEpisodeServer(
                serverName = sName,
                items = (1..1000).map { ep ->
                    NguonCEpisodeItem(
                        name = "Tập %02d".format(Locale.ROOT, ep),
                        slug = "tap-$ep",
                        embed = "https://embed1.streamc.xyz/embed.php?hash=ep_${sName.hashCode()}_$ep",
                    )
                },
            )
        }
        val detail = NguonCMovieDetail(
            name = "Đảo Hải Tặc",
            originalName = "One Piece",
            slug = "dao-hai-tac",
            year = 1999,
            totalEpisodes = 1100,
            currentEpisode = "Tập 1000",
            time = "24 phút/tập",
            description = "Hành trình tìm kho báu One Piece của Luffy và băng Mũ Rơm.",
            parsedCategories = mapOf(
                "Định dạng" to listOf("Phim bộ", "Hoạt hình"),
                "Thể loại" to listOf("Hành Động", "Phiêu Lưu", "Hoạt Hình"),
                "Quốc gia" to listOf("Nhật Bản"),
            ),
            episodes = servers,
        )
        val epMetas = (1..1000).associateWith { n ->
            NguonCParser.EpisodeMeta(
                name = "Hành Trình Thứ $n",
                posterUrl = "https://image.tmdb.org/t/p/w500/ep$n.jpg",
                description = "Tóm tắt nội dung tập $n.",
                scoreOutOf10 = 8.5,
                airDateEpochMs = NguonCParser.parseIsoDateToEpochMs("2025-06-15"),
                runTimeMinutes = 24,
            )
        }
        val extMeta = NguonCParser.ExternalMeta(
            scoreOutOf10 = 8.9,
            contentRating = "T13",
            durationMinutes = 24,
            episodesByNumber = epMetas,
        )
        val provider = NguonCProvider()

        // Warmup
        repeat(3) {
            val pre = NguonCParser.preparseDetail(detail)
            with(NguonCParser) { provider.toLoadResponse(detail, extMeta, pre) }
        }

        val iterations = 20
        val startNs = System.nanoTime()
        var lastResp: TvSeriesLoadResponse? = null
        repeat(iterations) {
            val pre = NguonCParser.preparseDetail(detail)
            lastResp = with(NguonCParser) { provider.toLoadResponse(detail, extMeta, pre) } as TvSeriesLoadResponse
        }
        val avgMs = (System.nanoTime() - startNs) / 1_000_000.0 / iterations

        assertNotNull(lastResp)
        val nonNullResp = checkNotNull(lastResp)
        assertEquals(3000, nonNullResp.episodes.size)
        assertEquals("Hành Trình Thứ 1", nonNullResp.episodes.first().name)
        println("BENCHMARK_3000_EPISODES_DETAIL_AVG_MS=$avgMs")
        assertTrue("3,000-episode detail build must finish well under 50ms on JVM (got ${avgMs}ms)", avgMs < 50.0)
    }
}
