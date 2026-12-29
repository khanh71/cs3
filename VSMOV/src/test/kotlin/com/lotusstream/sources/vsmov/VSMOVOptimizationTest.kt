package com.lotusstream.sources.vsmov

import com.lagradost.cloudstream3.AnimeSearchResponse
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
              "pathImage": "https://vsmov.com/storage/images",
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
        assertEquals("https://vsmov.com/phim/tro-choi-vuong-quyen", seriesCard.url)
        assertEquals("https://vsmov.com/storage/images/got-vertical.jpg", seriesCard.posterUrl)
        assertEquals(mapOf("Referer" to "https://vsmov.com/"), seriesCard.posterHeaders)
        val seriesYear = (seriesCard as? AnimeSearchResponse)?.year
            ?: (seriesCard as? MovieSearchResponse)?.year
            ?: (seriesCard as? TvSeriesSearchResponse)?.year
        assertNull(seriesYear)

        val movieCard = results[1]
        assertEquals(TvType.Movie, movieCard.type)
        assertEquals("Kẻ Đánh Cắp Giấc Mơ (Inception)", movieCard.name)
        assertEquals("https://vsmov.com/storage/images/inception-fallback.jpg", movieCard.posterUrl)

        // Prewarm with seriesOnly=true: Movie must be skipped, Series must prewarm TMDB 1399
        enrichmentApi.prewarmExternalMetaBySlug(
            movieCard.url,
            sourceSiteUrl = adapter.siteUrl,
            sourceApiBaseUrl = adapter.apiBaseUrl,
            seriesOnly = true,
        )
        delay(40)
        assertTrue(tmdbRequests.isEmpty())

        enrichmentApi.prewarmExternalMetaBySlug(
            seriesCard.url,
            sourceSiteUrl = adapter.siteUrl,
            sourceApiBaseUrl = adapter.apiBaseUrl,
            seriesOnly = true,
        )
        delay(80)
        assertTrue(tmdbRequests.any { it.contains("api.themoviedb.org/3/tv/1399") })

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
}
