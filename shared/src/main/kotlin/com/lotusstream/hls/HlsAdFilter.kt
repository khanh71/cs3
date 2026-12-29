package com.lotusstream.hls

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.URI
import java.util.Locale

/**
 * Stateless, RFC 8216-compliant HLS Media Playlist ad-segment filter.
 *
 * Verified against live KKPhim / PhimAPI HLS VOD streams across `a.kvp1226.com`,
 * `v7.kkphimplayer261206.com`, `s6.kkphimplayer6.com`, and `s1..s5.phim1280.tv`:
 *
 * 1. Distinguishes true spliced ad blocks from legitimate `#EXT-X-DISCONTINUITY` blocks:
 *    - KKPhim re-encodes ~6–9 in-place watermarked movie chunks inside `convertv7/`, `convertv9/`,
 *      `convertv10/` subdirectories of the movie's HLS folder. MPEG-TS PTS inspection confirms these
 *      chunks occupy continuous movie timeline (`lastPTS_before + sum(convertvN) == firstPTS_after`)
 *      with per-chunk PTS resets to `~1.48s`. Removing them would delete ~25s of actual movie scenes,
 *      and removing their `#EXT-X-DISCONTINUITY` tags would break decoder timestamp continuity.
 *      They MUST be preserved intact along with their `#EXT-X-DISCONTINUITY` tags.
 *    - Conversely, KKPhim's spliced commercial ad blocks escape the movie's HLS directory into shared
 *      root ad pools (`/v9/<32-hex>/segment_0001.ts..0009.ts`, `/v10/<32-hex>/segment_0001.ts`,
 *      `/adjump/<date>/<32-hex>/000000.ts..000010.ts`), often inject `#EXT-X-KEY:METHOD=NONE`, and
 *      are spliced between two consecutive continuous movie segments (`902.08s -> 902.16s`).
 *
 * 2. Preserves full HLS validity:
 *    - Preserves `#EXTM3U`, `#EXT-X-VERSION`, `#EXT-X-TARGETDURATION`, `#EXT-X-PLAYLIST-TYPE`,
 *      `#EXT-X-MEDIA-SEQUENCE`, `#EXT-X-INDEPENDENT-SEGMENTS`, `#EXT-X-ENDLIST`, etc.
 *    - Tracks stateful `#EXT-X-KEY` and `#EXT-X-MAP` across discontinuity boundaries so removing an
 *      ad block that overrides `#EXT-X-KEY:METHOD=NONE` never strips encryption or initialization
 *      segments from subsequent movie segments, nor leaks ad-scoped `#EXT-X-KEY` tags.
 *    - Safeguards AES-128 / SAMPLE-AES streams without explicit `IV=` attributes: when decryption relies
 *      on implicit segment media-sequence numbers, mid-stream segment removal is skipped so playback
 *      decryption never corrupts.
 *    - Removes stitcher-added `#EXT-X-DISCONTINUITY` pairs when an ad block is excised from between
 *      two segments of the exact same continuous movie stream (same directory, key, map, and naming
 *      scheme), while preserving a single `#EXT-X-DISCONTINUITY` if the surrounding segments cross
 *      a genuine stream/directory/key/map boundary.
 */
object HlsAdFilter {

    data class FilterResult(
        val playlist: String,
        val removedSegmentCount: Int,
        val removedBlockCount: Int,
        val keptSegmentCount: Int,
        val removedDurationSeconds: Double,
    ) {
        val modified: Boolean get() = removedSegmentCount > 0
    }

    private data class ResolvedUriInfo(
        val rawUri: String,
        val host: String,
        val encodedPath: String,
        val directoryPath: String,
        val fileName: String,
        val namingKind: FileNamingKind,
    )

    private enum class FileNamingKind {
        INDEXED_SEGMENT, // segment_0001.ts, seg_01.ts
        ZERO_PADDED_NUM, // 000000.ts, 00012.ts
        RANDOM_HASH_TOKEN, // IGM0KNTJ.ts, s3BiM8zk.ts
        OTHER,
    }

    private data class HlsSegment(
        val rawUri: String,
        val uriInfo: ResolvedUriInfo,
        val durationSec: Double,
        val itemTags: List<String>, // #EXTINF, #EXT-X-BYTERANGE, #EXT-X-PROGRAM-DATE-TIME, #EXT-X-BITRATE
        val effectiveKey: String?,  // Full #EXT-X-KEY:... line active for this segment (null if unencrypted)
        val effectiveMap: String?,  // Full #EXT-X-MAP:... line active for this segment
        val explicitKeyDeclaredInGroup: Boolean,
        val inCueOut: Boolean,
    )

    private data class SegmentGroup(
        val index: Int,
        val hasLeadingDiscontinuity: Boolean,
        val segments: List<HlsSegment>,
        val totalDurationSec: Double,
    )

        private val SINGLE_DEFAULT_EXTINF = listOf("#EXTINF:0,")
    private const val MAX_AD_BLOCK_DURATION_SEC = 120.0
    private const val MAX_AD_BLOCK_SEGMENTS = 36
    private const val MAX_SINGLE_AD_DURATION_RATIO = 0.28
    private const val MIN_REMAINING_CONTENT_DURATION_RATIO = 0.50

    // Explicit ad pool paths observed on KKPhim & standard HLS VOD stitchers
    private val EXPLICIT_AD_PATH_REGEX = Regex(
        """(?:^|/)(?:adjump|ads|adv|advert|advertising|ad_segment|adsegment|ad-?break|preroll|midroll|postroll)(?:/|$)""",
        RegexOption.IGNORE_CASE,
    )

    // KKPhim shared root ad pool: /v7/<hex>/segment_0001.ts, /v9/<32-hex>/segment_0001.ts, /v10/<32-hex>/000001.ts
    private val VERSIONED_HASH_AD_POOL_REGEX = Regex(
        """^/v\d+/[0-9a-fA-F]{16,64}/(?:segment[_-]?\d+|seg[_-]?\d+|0*\d+)\.[a-zA-Z0-9]+$""",
        RegexOption.IGNORE_CASE,
    )

    // KKPhim legitimate in-place watermarked movie chunks (e.g. convertv7/, convertv9/, convertv10/)
    private val CONVERT_MOVIE_SUBDIR_REGEX = Regex(
        """^convertv\d+/[^/]+$""",
        RegexOption.IGNORE_CASE,
    )

    private val EXTINF_DURATION_REGEX = Regex("""^#EXTINF:\s*([0-9]+(?:\.[0-9]+)?)""", RegexOption.IGNORE_CASE)

    fun filterAds(
        rawM3u8: String,
        basePlaylistUrl: String,
    ): String = analyzeAndFilter(rawM3u8, basePlaylistUrl).playlist

    fun analyzeAndFilter(
        rawM3u8: String,
        basePlaylistUrl: String,
    ): FilterResult {
        val trimmedInput = rawM3u8.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        if (!trimmedInput.startsWith("#EXTM3U", ignoreCase = true)) {
            return FilterResult(rawM3u8, 0, 0, 0, 0.0)
        }

        // Fast-path check: skip parsing Master Playlists or Media Playlists with zero discontinuity/cue/ad tokens
        val hasStreamInf = trimmedInput.contains("#EXT-X-STREAM-INF", ignoreCase = true)
        val hasExtInf = trimmedInput.contains("#EXTINF", ignoreCase = true)
        if (hasStreamInf && !hasExtInf) {
            return FilterResult(rawM3u8, 0, 0, 0, 0.0)
        }
        val hasDiscontinuity = trimmedInput.contains("#EXT-X-DISCONTINUITY", ignoreCase = true)
        val hasCueOut = trimmedInput.contains("#EXT-X-CUE-OUT", ignoreCase = true)
        val hasExplicitAdToken = trimmedInput.contains("/adjump/", ignoreCase = true) ||
            trimmedInput.contains("/ads/", ignoreCase = true)
        if (!hasDiscontinuity && !hasCueOut && !hasExplicitAdToken) {
            return FilterResult(rawM3u8, 0, 0, 0, 0.0)
        }

        val baseHttpUrl = basePlaylistUrl.toHttpUrlOrNull()
        val baseUri = if (baseHttpUrl == null) runCatching { URI(basePlaylistUrl) }.getOrNull() else null
        val baseHost = baseHttpUrl?.host?.lowercase(Locale.ROOT)
            ?: baseUri?.host?.lowercase(Locale.ROOT).orEmpty()
        val basePlaylistPath = baseHttpUrl?.encodedPath
            ?: baseUri?.rawPath.orEmpty()
        val baseDirPath = extractDirectoryPath(basePlaylistPath)
        val movieRootDirPath = extractMovieRootDir(baseDirPath)

        val headerLines = ArrayList<String>(12)
        val footerLines = ArrayList<String>(4)
        val groups = ArrayList<SegmentGroup>(16)

        var seenSegmentScope = false
        var pendingDiscontinuity = false
        var activeKey: String? = null
        var activeMap: String? = null
        var explicitKeyInCurrentGroup = false
        var inCueOut = false
        var mediaSequenceStart = 0L
        var mediaSequenceLineIndex = -1

        val currentGroupSegments = ArrayList<HlsSegment>(64)
        val pendingItemTags = ArrayList<String>(4)
        var pendingDuration = 0.0

        fun flushCurrentGroup() {
            if (currentGroupSegments.isNotEmpty()) {
                var sum = 0.0
                for (s in currentGroupSegments) sum += s.durationSec
                groups.add(
                    SegmentGroup(
                        index = groups.size,
                        hasLeadingDiscontinuity = pendingDiscontinuity,
                        segments = ArrayList(currentGroupSegments),
                        totalDurationSec = sum,
                    )
                )
                currentGroupSegments.clear()
                pendingDiscontinuity = false
                explicitKeyInCurrentGroup = false
            }
        }

        for (rawLine in rawM3u8.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue

            if (line.startsWith("#")) {
                when {
                    line.equals("#EXT-X-DISCONTINUITY", ignoreCase = true) -> {
                        seenSegmentScope = true
                        pendingItemTags.clear()
                        pendingDuration = 0.0
                        flushCurrentGroup()
                        pendingDiscontinuity = true
                        explicitKeyInCurrentGroup = false
                    }

                    line.startsWith("#EXT-X-KEY:", ignoreCase = true) -> {
                        seenSegmentScope = true
                        val isNone = isKeyMethodNone(line)
                        activeKey = if (isNone) null else rawLine.trim()
                        explicitKeyInCurrentGroup = true
                    }

                    line.startsWith("#EXT-X-MAP:", ignoreCase = true) -> {
                        seenSegmentScope = true
                        activeMap = rawLine.trim()
                    }

                    line.startsWith("#EXT-X-CUE-OUT", ignoreCase = true) -> {
                        seenSegmentScope = true
                        inCueOut = true
                    }

                    line.startsWith("#EXT-X-CUE-IN", ignoreCase = true) -> {
                        seenSegmentScope = true
                        inCueOut = false
                    }

                    line.startsWith("#EXT-X-DATERANGE:", ignoreCase = true) -> {
                        if (line.contains("SCTE35-OUT", ignoreCase = true)) {
                            seenSegmentScope = true
                            inCueOut = true
                        } else if (line.contains("SCTE35-IN", ignoreCase = true)) {
                            seenSegmentScope = true
                            inCueOut = false
                        } else if (!seenSegmentScope) {
                            headerLines.add(rawLine.trim())
                        } else {
                            pendingItemTags.add(rawLine.trim())
                        }
                    }

                    line.startsWith("#EXTINF:", ignoreCase = true) -> {
                        seenSegmentScope = true
                        pendingDuration = parseExtInfDurationFast(line)
                        pendingItemTags.add(line)
                    }

                    line.startsWith("#EXT-X-BYTERANGE:", ignoreCase = true) ||
                        line.startsWith("#EXT-X-PROGRAM-DATE-TIME:", ignoreCase = true) ||
                        line.startsWith("#EXT-X-BITRATE:", ignoreCase = true) ||
                        line.startsWith("#EXT-X-GAP", ignoreCase = true) -> {
                        seenSegmentScope = true
                        pendingItemTags.add(rawLine.trim())
                    }

                    line.equals("#EXT-X-ENDLIST", ignoreCase = true) -> {
                        flushCurrentGroup()
                        footerLines.add("#EXT-X-ENDLIST")
                    }

                    !seenSegmentScope -> {
                        val cleanHeader = rawLine.trim()
                        if (cleanHeader.startsWith("#EXT-X-MEDIA-SEQUENCE:", ignoreCase = true)) {
                            mediaSequenceStart = cleanHeader.substringAfter(':').trim().toLongOrNull() ?: 0L
                            mediaSequenceLineIndex = headerLines.size
                        }
                        headerLines.add(cleanHeader)
                    }

                    else -> {
                        // Preserve any custom/vendor non-ad HLS tag attached before the next segment
                        pendingItemTags.add(rawLine.trim())
                    }
                }
            } else {
                seenSegmentScope = true
                val uriInfo = resolveUriInfo(baseHttpUrl, baseUri, baseHost, baseDirPath, line)
                val segTags = when (pendingItemTags.size) {
                    0 -> SINGLE_DEFAULT_EXTINF
                    1 -> listOf(pendingItemTags[0])
                    else -> ArrayList(pendingItemTags)
                }
                currentGroupSegments.add(
                    HlsSegment(
                        rawUri = line,
                        uriInfo = uriInfo,
                        durationSec = pendingDuration,
                        itemTags = segTags,
                        effectiveKey = activeKey,
                        effectiveMap = activeMap,
                        explicitKeyDeclaredInGroup = explicitKeyInCurrentGroup,
                        inCueOut = inCueOut,
                    )
                )
                pendingItemTags.clear()
                pendingDuration = 0.0
            }
        }
        flushCurrentGroup()

        val totalSegments = groups.sumOf { it.segments.size }
        if (totalSegments == 0) {
            return FilterResult(rawM3u8, 0, 0, 0, 0.0)
        }

        // Safety check: if any encrypted segment lacks an explicit IV= attribute, its AES-128 CBC IV
        // derives implicitly from #EXT-X-MEDIA-SEQUENCE + segmentOffset (RFC 8216 Section 5.2).
        // Never remove mid-stream segments in that case so decryption IVs never shift.
        val hasImplicitIvEncryption = groups.any { g ->
            g.segments.any { seg ->
                val key = seg.effectiveKey
                key != null && !key.contains("IV=", ignoreCase = true)
            }
        }

        var totalPlaylistDuration = 0.0
        val durationByHost = HashMap<String, Double>()
        val countByHost = HashMap<String, Int>()
        val countByDir = HashMap<String, Int>()
        val countByNaming = HashMap<FileNamingKind, Int>()

        for (g in groups) {
            totalPlaylistDuration += g.totalDurationSec
            for (seg in g.segments) {
                val h = seg.uriInfo.host
                if (h.isNotEmpty()) {
                    durationByHost[h] = (durationByHost[h] ?: 0.0) + seg.durationSec
                    countByHost[h] = (countByHost[h] ?: 0) + 1
                }
                countByDir[seg.uriInfo.directoryPath] = (countByDir[seg.uriInfo.directoryPath] ?: 0) + 1
                countByNaming[seg.uriInfo.namingKind] = (countByNaming[seg.uriInfo.namingKind] ?: 0) + 1
            }
        }

        val dominantHost = countByHost.maxByOrNull { it.value }?.key ?: baseHost
        val dominantHostRatio = if (totalSegments > 0 && dominantHost.isNotEmpty()) {
            (countByHost[dominantHost] ?: 0).toDouble() / totalSegments.toDouble()
        } else {
            1.0
        }
        val dominantDir = countByDir.maxByOrNull { it.value }?.key ?: baseDirPath
        val effectiveBaseDir = if (baseDirPath.isNotEmpty() && baseDirPath != "/") baseDirPath else dominantDir
        val effectiveMovieRootDir = if (movieRootDirPath.isNotEmpty() && movieRootDirPath != "/") {
            movieRootDirPath
        } else {
            extractMovieRootDir(effectiveBaseDir)
        }
        val dominantNaming = countByNaming.maxByOrNull { it.value }?.key ?: FileNamingKind.OTHER
        val mainContentHasEncryption = groups.any { g ->
            g.segments.any { s ->
                isInsideMainContentHierarchy(s, effectiveBaseDir, effectiveMovieRootDir, dominantHost) &&
                    s.effectiveKey != null
            }
        }

        val adGroupIndices = HashSet<Int>()
        for ((idx, group) in groups.withIndex()) {
            val nextHasDiscontinuity = idx + 1 < groups.size && groups[idx + 1].hasLeadingDiscontinuity
            val isDiscontinuityBounded = group.hasLeadingDiscontinuity || (idx == 0 && nextHasDiscontinuity)

            if (isAdSegmentGroup(
                    group = group,
                    isDiscontinuityBounded = isDiscontinuityBounded,
                    totalPlaylistDuration = totalPlaylistDuration,
                    totalGroups = groups.size,
                    effectiveBaseDir = effectiveBaseDir,
                    effectiveMovieRootDir = effectiveMovieRootDir,
                    dominantHost = dominantHost,
                    dominantHostRatio = dominantHostRatio,
                    dominantNaming = dominantNaming,
                    mainContentHasEncryption = mainContentHasEncryption,
                )
            ) {
                // For implicit-IV AES-128 playlists, only pre-roll at index 0 could be adjusted via
                // #EXT-X-MEDIA-SEQUENCE; mid-roll removal is forbidden to protect AES-CBC IVs.
                if (!hasImplicitIvEncryption || idx == 0) {
                    adGroupIndices.add(idx)
                }
            }
        }

        if (adGroupIndices.isEmpty()) {
            return FilterResult(rawM3u8, 0, 0, totalSegments, 0.0)
        }

        // Global sanity guard: never strip >= 100% of groups or violate minimum content ratio
        val keptGroups = groups.filterIndexed { idx, _ -> idx !in adGroupIndices }
        if (keptGroups.isEmpty()) {
            return FilterResult(rawM3u8, 0, 0, totalSegments, 0.0)
        }
        val keptDuration = keptGroups.sumOf { it.totalDurationSec }
        val allRemovedAreExplicitAds = adGroupIndices.all { idx ->
            groups[idx].segments.all { s ->
                s.inCueOut ||
                    EXPLICIT_AD_PATH_REGEX.containsMatchIn(s.uriInfo.encodedPath) ||
                    VERSIONED_HASH_AD_POOL_REGEX.matches(s.uriInfo.encodedPath)
            }
        }
        if (totalPlaylistDuration > 0.0 &&
            keptDuration / totalPlaylistDuration < MIN_REMAINING_CONTENT_DURATION_RATIO &&
            !allRemovedAreExplicitAds
        ) {
            return FilterResult(rawM3u8, 0, 0, totalSegments, 0.0)
        }

        // Compute leading removed segments in case pre-roll at group 0 was removed
        var leadingRemovedSegments = 0L
        for (g in groups) {
            if (g.index in adGroupIndices) {
                leadingRemovedSegments += g.segments.size
            } else {
                break
            }
        }

        val outLines = ArrayList<String>(totalSegments * 2 + headerLines.size + footerLines.size + 16)
        for ((hIdx, hLine) in headerLines.withIndex()) {
            if (hIdx == mediaSequenceLineIndex && leadingRemovedSegments > 0L) {
                outLines.add("#EXT-X-MEDIA-SEQUENCE:${mediaSequenceStart + leadingRemovedSegments}")
            } else {
                outLines.add(hLine)
            }
        }

        var lastEmittedKey: String? = null
        var lastEmittedMap: String? = null
        var prevKeptGroup: SegmentGroup? = null
        var prevOrigGroupIndex = -1

        for (group in keptGroups) {
            val hadRemovedAdBetween = prevKeptGroup != null && (group.index - prevOrigGroupIndex > 1)
            val shouldEmitDiscontinuity = when {
                prevKeptGroup == null -> false // Never emit leading #EXT-X-DISCONTINUITY before first media segment
                !group.hasLeadingDiscontinuity -> false
                !hadRemovedAdBetween -> true // Unmodified boundary (e.g. convertv9/ movie chunks) -> keep discontinuity!
                else -> {
                    // An ad block was removed between prevKeptGroup and group.
                    // Keep #EXT-X-DISCONTINUITY only if the two kept movie groups actually differ in stream context
                    // (host, directory, encryption key, or initialization map). When both sides belong to the exact
                    // same continuous movie encode (like KKPhim's 902.08s -> 902.16s splice), omit the stitcher's
                    // ad-wrapper discontinuity pair for seamless zero-reset playback.
                    requiresStreamBoundaryDiscontinuity(prevKeptGroup.segments.last(), group.segments.first())
                }
            }

            if (shouldEmitDiscontinuity) {
                outLines.add("#EXT-X-DISCONTINUITY")
            }

            for (seg in group.segments) {
                if (seg.effectiveKey != lastEmittedKey) {
                    if (seg.effectiveKey != null) {
                        outLines.add(seg.effectiveKey)
                    } else if (lastEmittedKey != null) {
                        outLines.add("#EXT-X-KEY:METHOD=NONE")
                    }
                    lastEmittedKey = seg.effectiveKey
                }
                if (seg.effectiveMap != lastEmittedMap) {
                    if (seg.effectiveMap != null) {
                        outLines.add(seg.effectiveMap)
                    }
                    lastEmittedMap = seg.effectiveMap
                }
                outLines.addAll(seg.itemTags)
                outLines.add(seg.rawUri)
            }

            prevKeptGroup = group
            prevOrigGroupIndex = group.index
        }

        outLines.addAll(footerLines)

        val removedSegments = adGroupIndices.sumOf { groups[it].segments.size }
        val removedDuration = adGroupIndices.sumOf { groups[it].totalDurationSec }
        val keptSegments = totalSegments - removedSegments

        return FilterResult(
            playlist = outLines.joinToString("\n"),
            removedSegmentCount = removedSegments,
            removedBlockCount = adGroupIndices.size,
            keptSegmentCount = keptSegments,
            removedDurationSeconds = removedDuration,
        )
    }

    private fun isAdSegmentGroup(
        group: SegmentGroup,
        isDiscontinuityBounded: Boolean,
        totalPlaylistDuration: Double,
        totalGroups: Int,
        effectiveBaseDir: String,
        effectiveMovieRootDir: String,
        dominantHost: String,
        dominantHostRatio: Double,
        dominantNaming: FileNamingKind,
        mainContentHasEncryption: Boolean,
    ): Boolean {
        if (group.segments.isEmpty() || totalGroups <= 1) return false

        // 1. Explicit SCTE-35 #EXT-X-CUE-OUT..#EXT-X-CUE-IN
        if (group.segments.all { it.inCueOut }) {
            return true
        }

        // 2. Explicit ad path (/adjump/, /ads/, /adv/, /preroll/, /midroll/)
        if (group.segments.all { EXPLICIT_AD_PATH_REGEX.containsMatchIn(it.uriInfo.encodedPath) }) {
            return true
        }

        // All remaining rules strictly require a #EXT-X-DISCONTINUITY boundary
        if (!isDiscontinuityBounded) return false

        // 3. Never classify in-directory movie segments or KKPhim `convertvN/` watermarked movie chunks as ads!
        val anyInsideMainHierarchy = group.segments.any { seg ->
            CONVERT_MOVIE_SUBDIR_REGEX.matches(seg.rawUri.substringBefore('?')) ||
                isInsideMainContentHierarchy(seg, effectiveBaseDir, effectiveMovieRootDir, dominantHost)
        }
        if (anyInsideMainHierarchy) {
            return false
        }

        // 4. KKPhim versioned root hash ad pool: /v9/<32-hex>/segment_0001.ts, /v10/<32-hex>/segment_0001.ts
        if (group.segments.all { VERSIONED_HASH_AD_POOL_REGEX.matches(it.uriInfo.encodedPath) }) {
            return true
        }

        // 5. Multi-signal structural interstitial ad check (future-proof against renamed ad folders/domains):
        //    Requires ALL of:
        //    (a) Short interstitial duration (<= 120s, <= 36 segments, and < 28% of total playlist duration)
        //    (b) Every segment escapes the movie's root directory hierarchy (already guaranteed by step 3)
        //    (c) At least one strong corroborating anomaly:
        //        - Foreign ad CDN host (when dominant host owns >= 80% of playlist segments)
        //        - Stitcher-injected `#EXT-X-KEY:METHOD=NONE` on an unencrypted main playlist
        //        - Ad segment filename pattern (`segment_0001.ts` / `000000.ts`) differs from main movie's
        //          random hash token filenames (`PS91eOlp.ts`)
        val isShortInterstitial = group.segments.size <= MAX_AD_BLOCK_SEGMENTS &&
            group.totalDurationSec in 0.5..MAX_AD_BLOCK_DURATION_SEC &&
            (totalPlaylistDuration <= 0.0 || group.totalDurationSec / totalPlaylistDuration <= MAX_SINGLE_AD_DURATION_RATIO)
        if (!isShortInterstitial) return false

        val isForeignHost = dominantHost.isNotEmpty() &&
            dominantHostRatio >= 0.80 &&
            group.segments.all { it.uriInfo.host.isNotEmpty() && it.uriInfo.host != dominantHost }

        val hasInjectedRedundantKeyNone = !mainContentHasEncryption &&
            group.segments.first().explicitKeyDeclaredInGroup &&
            group.segments.all { it.effectiveKey == null }

        val hasDistinctAdFileNaming = dominantNaming == FileNamingKind.RANDOM_HASH_TOKEN &&
            group.segments.all {
                it.uriInfo.namingKind == FileNamingKind.INDEXED_SEGMENT ||
                    it.uriInfo.namingKind == FileNamingKind.ZERO_PADDED_NUM
            }

        return isForeignHost || hasInjectedRedundantKeyNone || hasDistinctAdFileNaming
    }

    private fun isInsideMainContentHierarchy(
        segment: HlsSegment,
        effectiveBaseDir: String,
        effectiveMovieRootDir: String,
        dominantHost: String,
    ): Boolean {
        val info = segment.uriInfo
        if (dominantHost.isNotEmpty() && info.host.isNotEmpty() && info.host != dominantHost) {
            return false
        }
        if (effectiveBaseDir.isNotEmpty() && effectiveBaseDir != "/" && info.encodedPath.startsWith(effectiveBaseDir)) {
            return true
        }
        if (effectiveMovieRootDir.isNotEmpty() && effectiveMovieRootDir != "/" && info.encodedPath.startsWith(effectiveMovieRootDir)) {
            return true
        }
        return false
    }

    private fun requiresStreamBoundaryDiscontinuity(
        beforeAd: HlsSegment,
        afterAd: HlsSegment,
    ): Boolean {
        if (beforeAd.effectiveKey != afterAd.effectiveKey) return true
        if (beforeAd.effectiveMap != afterAd.effectiveMap) return true
        if (beforeAd.uriInfo.host != afterAd.uriInfo.host) return true
        if (beforeAd.uriInfo.directoryPath != afterAd.uriInfo.directoryPath) return true
        if (beforeAd.uriInfo.namingKind != afterAd.uriInfo.namingKind) return true
        return false
    }

    private fun isKeyMethodNone(keyLine: String): Boolean {
        val afterColon = keyLine.substringAfter(':', "").trim()
        for (part in afterColon.split(',')) {
            val trimmed = part.trim()
            if (trimmed.startsWith("METHOD=", ignoreCase = true)) {
                val method = trimmed.substringAfter('=').trim().trim('"')
                return method.equals("NONE", ignoreCase = true)
            }
        }
        return false
    }

    private fun parseExtInfDurationFast(line: String): Double {
        val len = line.length
        var i = 8 // "#EXTINF:".length
        while (i < len && (line[i] == ' ' || line[i] == '\t')) i++
        if (i >= len || line[i] !in '0'..'9') {
            return EXTINF_DURATION_REGEX.find(line)
                ?.groupValues?.getOrNull(1)
                ?.toDoubleOrNull()
                ?.coerceAtLeast(0.0) ?: 0.0
        }
        var intPart = 0L
        var intDigits = 0
        while (i < len && line[i] in '0'..'9') {
            if (intDigits < 12) {
                intPart = intPart * 10L + (line[i] - '0')
            }
            intDigits++
            i++
        }
        var result = intPart.toDouble()
        if (i < len && line[i] == '.') {
            i++
            var fracPart = 0L
            var fracScale = 1.0
            var fracDigits = 0
            while (i < len && line[i] in '0'..'9') {
                if (fracDigits < 9) {
                    fracPart = fracPart * 10L + (line[i] - '0')
                    fracScale *= 10.0
                    fracDigits++
                }
                i++
            }
            if (fracDigits > 0) {
                result += fracPart.toDouble() / fracScale
            }
        }
        return result.coerceAtLeast(0.0)
    }

    private fun isSimpleRelativePathSegment(raw: String): Boolean {
        val len = raw.length
        if (len == 0 || raw[0] == '/') return false
        for (i in 0 until len) {
            when (raw[i]) {
                '?', '#', ':' -> return false
                '.' -> {
                    if (i + 1 < len && raw[i + 1] == '.' && (i == 0 || raw[i - 1] == '/') &&
                        (i + 2 == len || raw[i + 2] == '/')
                    ) {
                        return false
                    }
                    if ((i == 0 || raw[i - 1] == '/') && (i + 1 == len || raw[i + 1] == '/')) {
                        return false
                    }
                }
            }
        }
        return true
    }

    private fun resolveUriInfo(
        baseHttpUrl: HttpUrl?,
        baseUri: URI?,
        baseHost: String,
        baseDirPath: String,
        rawLine: String,
    ): ResolvedUriInfo {
        val raw = rawLine.trim()
        // Zero-HttpUrl fast-path for standard relative HLS segment paths (e.g. "PS91eOlp.ts", "convertv9/001.ts")
        if (baseHost.isNotEmpty() && baseDirPath.startsWith('/') && isSimpleRelativePathSegment(raw)) {
            val slashIdx = raw.lastIndexOf('/')
            val encodedPath: String
            val dirPath: String
            val fileName: String
            if (slashIdx < 0) {
                dirPath = baseDirPath
                fileName = raw
                encodedPath = baseDirPath + raw
            } else {
                val subDir = raw.substring(0, slashIdx + 1)
                dirPath = baseDirPath + subDir
                fileName = raw.substring(slashIdx + 1)
                encodedPath = dirPath + fileName
            }
            return ResolvedUriInfo(
                rawUri = raw,
                host = baseHost,
                encodedPath = encodedPath,
                directoryPath = dirPath,
                fileName = fileName,
                namingKind = classifyFileNaming(fileName),
            )
        }

        val resolvedHttpUrl = when {
            raw.startsWith("http://", ignoreCase = true) || raw.startsWith("https://", ignoreCase = true) ->
                raw.toHttpUrlOrNull()
            else -> baseHttpUrl?.resolve(raw)
        }

        if (resolvedHttpUrl != null) {
            val path = resolvedHttpUrl.encodedPath
            val fileName = path.substringAfterLast('/')
            return ResolvedUriInfo(
                rawUri = raw,
                host = resolvedHttpUrl.host.lowercase(Locale.ROOT),
                encodedPath = path,
                directoryPath = extractDirectoryPath(path),
                fileName = fileName,
                namingKind = classifyFileNaming(fileName),
            )
        }

        val resolvedUri = runCatching {
            if (raw.startsWith("http://", ignoreCase = true) || raw.startsWith("https://", ignoreCase = true)) {
                URI(raw)
            } else {
                baseUri?.resolve(raw)
            }
        }.getOrNull()

        val host = resolvedUri?.host?.lowercase(Locale.ROOT) ?: baseHost
        val cleanNoQuery = raw.substringBefore('?').substringBefore('#')
        val path = resolvedUri?.rawPath?.takeIf { it.isNotEmpty() }
            ?: if (cleanNoQuery.startsWith("/")) cleanNoQuery else "$baseDirPath$cleanNoQuery"
        val fileName = path.substringAfterLast('/')

        return ResolvedUriInfo(
            rawUri = raw,
            host = host,
            encodedPath = path,
            directoryPath = extractDirectoryPath(path),
            fileName = fileName,
            namingKind = classifyFileNaming(fileName),
        )
    }

    private fun classifyFileNaming(fileName: String): FileNamingKind {
        val len = fileName.length
        if (len == 0) return FileNamingKind.OTHER
        val dot = fileName.lastIndexOf('.')
        if (dot <= 0 || dot >= len - 1) return FileNamingKind.OTHER
        for (i in (dot + 1) until len) {
            val c = fileName[i]
            if (c !in 'a'..'z' && c !in 'A'..'Z' && c !in '0'..'9') return FileNamingKind.OTHER
        }

        // 1. Zero-padded numeric filename: ^0\d{3,}\.[a-z0-9]+$
        if (dot >= 4 && fileName[0] == '0') {
            var allDigits = true
            for (i in 1 until dot) {
                if (fileName[i] !in '0'..'9') {
                    allDigits = false
                    break
                }
            }
            if (allDigits) return FileNamingKind.ZERO_PADDED_NUM
        }

        // 2. Indexed segment filename: ^(?:segment|seg|chunk|ad)[_-]?\d+\.[a-z0-9]+$
        val prefixEnd = when {
            dot > 7 && fileName.regionMatches(0, "segment", 0, 7, ignoreCase = true) -> 7
            dot > 5 && fileName.regionMatches(0, "chunk", 0, 5, ignoreCase = true) -> 5
            dot > 3 && fileName.regionMatches(0, "seg", 0, 3, ignoreCase = true) -> 3
            dot > 2 && fileName.regionMatches(0, "ad", 0, 2, ignoreCase = true) -> 2
            else -> -1
        }
        if (prefixEnd > 0) {
            var digitStart = prefixEnd
            if (digitStart < dot && (fileName[digitStart] == '_' || fileName[digitStart] == '-')) {
                digitStart++
            }
            if (digitStart < dot) {
                var allDigits = true
                for (i in digitStart until dot) {
                    if (fileName[i] !in '0'..'9') {
                        allDigits = false
                        break
                    }
                }
                if (allDigits) return FileNamingKind.INDEXED_SEGMENT
            }
        }

        // 3. Random alphanumeric token filename: ^[A-Za-z0-9]{6,16}\.[a-z0-9]+$
        if (dot in 6..16) {
            var allAlnum = true
            for (i in 0 until dot) {
                val c = fileName[i]
                if (c !in 'a'..'z' && c !in 'A'..'Z' && c !in '0'..'9') {
                    allAlnum = false
                    break
                }
            }
            if (allAlnum) return FileNamingKind.RANDOM_HASH_TOKEN
        }

        return FileNamingKind.OTHER
    }

    private fun extractDirectoryPath(encodedPath: String): String {
        if (encodedPath.isEmpty()) return "/"
        val lastSlash = encodedPath.lastIndexOf('/')
        return if (lastSlash >= 0) encodedPath.substring(0, lastSlash + 1) else "/"
    }

    /**
     * Given a playlist directory like `/20261226/SopWXsw0/6000kb/hls/`, returns the movie-level
     * directory `/20261226/SopWXsw0/` (at least 2 path segments deep) so sibling bitrate/convert
     * directories of the same movie are recognized as part of the movie hierarchy, whereas root-level
     * `/v9/<hash>/` or `/adjump/...` are outside it.
     */
    private fun extractMovieRootDir(baseDirPath: String): String {
        val segments = baseDirPath.trim('/').split('/').filter { it.isNotEmpty() }
        if (segments.isEmpty()) return "/"
        return if (segments.size >= 2) {
            "/${segments[0]}/${segments[1]}/"
        } else {
            "/${segments[0]}/"
        }
    }
}
