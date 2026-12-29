/*
 * ZeePlay — Zeekr adaptation. GPLv3 (see LICENSE).
 *
 * Port of ZkPlay's CarPlayLyrics domestic providers (DomesticLyricClient,
 * LrcLibClient, LyricMatcher) with ZCarPlay 2.3.167's LRC parser. The Zeekr
 * media card reads the full LRC text and the current line; this class fetches
 * that text from the free providers ZkPlay uses — Kugou, NetEase, QQ Music —
 * then LRCLIB. A custom endpoint in `hud_config` is used only when the driver
 * sets one; no paid endpoint is contacted by default.
 *
 * Matching (0.2.25): candidates are scored, never first-come-first-served.
 * A wrong lyric is worse than none, so duration, artist and version-word
 * gates reject before scoring, and the cache is versioned (v2) with a
 * sidecar that is revalidated against the playing track's duration.
 */
package com.shilapi.xcertplay

import android.content.Context
import android.net.ConnectivityManager
import android.os.Handler
import android.util.Base64
import android.util.Log
import com.shilapi.xcertplay.media.CarPlayNowPlaying
import com.shilapi.xcertplay.update.InternetNetworkSelector
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.Future
import kotlin.math.abs
import kotlin.math.roundToLong
import org.json.JSONArray
import org.json.JSONObject

internal class ZeekrTimedLyrics
private constructor(val text: String, private val lines: List<Line>) {
    internal data class Line(val timeMillis: Long, val text: String, val translation: String = "")

    internal val lineCount: Int
        get() = lines.size

    /** ZCarPlay's LyricEngine.d(): the line at the playback index, first line before the start. */
    fun lineAt(positionMillis: Long): String {
        var index = -1
        for (i in lines.indices) {
            if (lines[i].timeMillis > positionMillis) break
            index = i
        }
        return lines.getOrNull(if (index >= 0) index else 0)?.text.orEmpty()
    }

    companion object {
        val EMPTY = ZeekrTimedLyrics("", emptyList())
        private val stamp = Regex("""\[(\d{1,2}):(\d{2})\.(\d{2,3})]""")
        private const val SENTENCE_END = ",.?!，。！？、"

        /** ZCarPlay's y11.b(): LRC text to timed lines. */
        fun parse(text: String): ZeekrTimedLyrics {
            if (text.isBlank()) return EMPTY
            val timed = sortedMapOf<Long, Pair<String, String>>()
            for (line in text.lineSequence()) {
                val tags = stamp.findAll(line).toList()
                if (tags.isEmpty()) continue
                val content = line.substring(tags.last().range.last + 1).trim()
                for (tag in tags) {
                    val minutes = tag.groupValues[1].toLong()
                    val seconds = tag.groupValues[2].toLong()
                    val fraction = tag.groupValues[3]
                    val millis =
                        minutes * 60_000 +
                            seconds * 1_000 +
                            fraction.toLong() * if (fraction.length == 2) 10 else 1
                    val previous = timed[millis]
                    // A repeated timestamp carries the translation of the same line.
                    timed[millis] =
                        if (previous == null) content to "" else previous.first to content
                }
            }
            var lines =
                timed.mapNotNull { (time, value) ->
                    value.first.takeIf { it.isNotEmpty() }?.let { Line(time, it, value.second) }
                }
            if (lines.size > 1 && lines.count { it.text.length <= 4 } >= lines.size * 0.6) {
                lines = mergeShortLines(lines)
            }
            return if (lines.isEmpty()) EMPTY else ZeekrTimedLyrics(text, lines)
        }

        /**
         * ZCarPlay joins per-character or per-word cues that are under 30 characters and 2 s apart.
         */
        private fun mergeShortLines(lines: List<Line>): List<Line> {
            val merged = ArrayList<Line>(lines.size)
            val text = StringBuilder()
            val translation = StringBuilder()
            var start = lines.first().timeMillis
            for ((index, line) in lines.withIndex()) {
                text.append(line.text)
                if (line.translation.isNotEmpty()) {
                    if (translation.isNotEmpty()) translation.append(' ')
                    translation.append(line.translation)
                }
                val next = lines.getOrNull(index + 1)
                val keep =
                    next != null &&
                        next.timeMillis - line.timeMillis <= 2_000 &&
                        (line.text.isEmpty() || line.text.last() !in SENTENCE_END) &&
                        text.length <= 30
                if (!keep) {
                    if (text.isNotEmpty())
                        merged += Line(start, text.toString().trim(), translation.toString().trim())
                    text.setLength(0)
                    translation.setLength(0)
                    start = next?.timeMillis ?: start
                }
            }
            return merged
        }
    }
}

/**
 * Pure candidate scoring for lyric providers. Returns null to reject.
 *
 * Artist: exact 100 > word-set equal (合唱/feat 对调, "Smith, John" inversion) 90 > main artist hit on
 * either side 75 > any shared token 40 > one side empty 30. Title: exact 100 > base (bracket/feat
 * suffix stripped) equal 55. Duration difference costs 3 points per second; below [MIN_SCORE]
 * rejects.
 *
 * Hard gates, applied before the threshold:
 * - candidate title empty, or a version word (Live/Remix/…) the query lacks: reject.
 * - duration difference > 8 s: reject. 3–8 s additionally needs a strong artist
 *   (exact/inversion/main), an exact title and identical version words.
 * - either duration missing (candidate 0 included — no bypass): only an exact artist plus exact
 *   title passes.
 * - either artist empty: only an exact title within 3 s passes.
 */
internal object ZeekrLyricMatcher {
    const val MIN_SCORE = 115
    private const val ARTIST_EXACT = 100
    private const val ARTIST_WORD_SET = 90
    private const val ARTIST_MAIN = 75
    private const val ARTIST_TOKEN = 40
    private const val ARTIST_EMPTY = 30
    private const val TITLE_EXACT = 100
    private const val TITLE_BASE = 55
    private const val UNKNOWN_DURATION_PENALTY = 10

    private val bracketOpeners = charArrayOf('(', '（', '[', '【', '{', '「', '『')
    private val artistDelimiters =
        charArrayOf('/', '&', ',', '，', '、', ';', '；', '·', '•', '×', '|')
    private val featMarkers = listOf(" feat.", " feat ", " ft.", " ft ")
    // Standalone collaboration words; \b keeps "Alive"/"Olive"/names containing x intact.
    private val artistWordDelimiters = Regex("""(?i)\b(feat\.?|ft\.?|with|vs\.?|x)\b""")
    private val latinVersionWords =
        setOf(
            "live",
            "remix",
            "dj",
            "acoustic",
            "cover",
            "slowed",
            "reverb",
            "instrumental",
            "spedup",
        )
    private val cjkVersionWords = listOf("伴奏", "翻唱", "现场", "纯音乐")
    private val bracketContent =
        Regex("""\(([^)]*)\)|\[([^\]]*)\]|【([^】]*)】|（([^）]*)）|「([^」]*)」|『([^』]*)』""")
    private val latinWord = Regex("""[a-z0-9]+""")
    private val stopWords = setOf("the", "feat", "ft", "with", "vs", "x", "and")

    fun normalized(value: String): String {
        val folded = Normalizer.normalize(value, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
        return folded.filter(Char::isLetterOrDigit)
    }

    /** v2 cache file name; the prefix invalidates every pre-0.2.25 entry. */
    fun cacheFileName(title: String, artist: String): String {
        val key = "v2\n${normalized(title)}\n${normalized(artist)}"
        val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8))
        return "v2-" + digest.joinToString("") { "%02x".format(it) } + ".lrc"
    }

    fun sidecarFileName(title: String, artist: String): String =
        cacheFileName(title, artist).removeSuffix(".lrc") + ".meta"

    /** LRCLIB reports duration as float seconds; missing/non-positive becomes 0 (unknown). */
    fun durationMillisFromSeconds(seconds: Double): Long =
        if (seconds.isFinite() && seconds > 0) (seconds * 1_000).roundToLong() else 0L

    fun score(
        queryTitle: String,
        queryArtist: String,
        queryDurationMillis: Long?,
        candidateTitle: String,
        candidateArtist: String,
        candidateDurationMillis: Long,
    ): Int? {
        if (candidateTitle.isBlank()) return null
        val queryTitleNorm = normalized(queryTitle)
        val candidateTitleNorm = normalized(candidateTitle)
        if (queryTitleNorm.isEmpty() || candidateTitleNorm.isEmpty()) return null
        val queryTags = versionTags(queryTitle)
        val candidateTags = versionTags(candidateTitle)
        if ((candidateTags - queryTags).isNotEmpty()) return null
        val titleScore =
            when {
                queryTitleNorm == candidateTitleNorm -> TITLE_EXACT
                baseTitle(queryTitle).let { it.isNotEmpty() && it == baseTitle(candidateTitle) } ->
                    TITLE_BASE
                else -> return null
            }
        val artistScore = artistScore(queryArtist, candidateArtist) ?: return null

        val queryDuration = queryDurationMillis?.takeIf { it > 0 }
        val candidateDuration = candidateDurationMillis.takeIf { it > 0 }
        if (queryDuration == null || candidateDuration == null) {
            // No duration to verify against: exact artist + exact title or nothing.
            if (artistScore != ARTIST_EXACT || titleScore != TITLE_EXACT) return null
            return (artistScore + titleScore - UNKNOWN_DURATION_PENALTY).takeIf { it >= MIN_SCORE }
        }
        val difference = abs(candidateDuration - queryDuration)
        if (difference > 8_000) return null
        if (artistScore == ARTIST_EMPTY && (titleScore != TITLE_EXACT || difference > 3_000))
            return null
        if (
            difference > 3_000 &&
                (artistScore < ARTIST_MAIN ||
                    titleScore != TITLE_EXACT ||
                    candidateTags != queryTags)
        )
            return null
        val penalty = (difference * 3 / 1_000.0).roundToLong().toInt()
        return (artistScore + titleScore - penalty).takeIf { it >= MIN_SCORE }
    }

    /** LRCLIB row validation: instrumental rows never carry usable synced lyrics. */
    fun lrclibScore(
        queryTitle: String,
        queryArtist: String,
        queryDurationMillis: Long?,
        trackName: String,
        artistName: String,
        durationSeconds: Double,
        instrumental: Boolean,
    ): Int? {
        if (instrumental) return null
        return score(
            queryTitle,
            queryArtist,
            queryDurationMillis,
            trackName,
            artistName,
            durationMillisFromSeconds(durationSeconds),
        )
    }

    /**
     * Version words are only read from bracket contents, the segment after a dash-like separator,
     * or trailing words — "Alive", "Olive" and a title that merely contains "Live" up front do not
     * count.
     */
    fun versionTags(title: String): Set<String> {
        val folded = Normalizer.normalize(title, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
        val segments = ArrayList<String>()
        bracketContent.findAll(folded).forEach { match ->
            segments += match.groupValues.drop(1).firstOrNull { it.isNotEmpty() }.orEmpty()
        }
        val separator = folded.indexOfAny(charArrayOf('-', '–', '—', '~', '|'))
        if (separator >= 0) segments += folded.substring(separator + 1)
        // Trailing words only: "song sped up", "song live", "song acoustic version".
        // A version word up front ("Live Forever") is part of the title, not a tag.
        val words = latinWord.findAll(folded).map { it.value }.toList()
        val trailing = HashSet<String>()
        val last = words.lastOrNull()
        if (last != null && last in latinVersionWords) trailing += last
        if (words.size >= 2) {
            val beforeLast = words[words.size - 2]
            if (beforeLast == "sped" && last == "up") trailing += "spedup"
            if (last in setOf("version", "ver", "mix") && beforeLast in latinVersionWords)
                trailing += beforeLast
        }
        val tags = HashSet<String>()
        for (segment in segments) {
            val segmentWords = latinWord.findAll(segment).map { it.value }.toList()
            for (word in segmentWords) if (word in latinVersionWords) tags += word
            if (segmentWords.zipWithNext().any { (a, b) -> a == "sped" && b == "up" })
                tags += "spedup"
            for (word in cjkVersionWords) if (segment.contains(word)) tags += word
        }
        val trimmed = folded.trim().trimEnd(')', '）', ']', '】', ' ', '版')
        for (word in cjkVersionWords) if (trimmed.endsWith(word)) tags += word
        return tags + trailing
    }

    private fun baseTitle(value: String): String {
        var working = Normalizer.normalize(value, Normalizer.Form.NFKC).trim()
        for (marker in featMarkers) {
            val index = working.indexOf(marker, ignoreCase = true)
            if (index > 0) working = working.substring(0, index).trim()
        }
        val bracket = working.indexOfAny(bracketOpeners)
        if (bracket > 0) working = working.substring(0, bracket)
        return normalized(
            working.trimEnd { it.isWhitespace() || it == '-' || it == '—' || it == '–' }
        )
    }

    private fun artistScore(queryArtist: String, candidateArtist: String): Int? {
        val queryNorm = normalized(queryArtist)
        val candidateNorm = normalized(candidateArtist)
        if (queryNorm.isEmpty() || candidateNorm.isEmpty()) return ARTIST_EMPTY
        if (queryNorm == candidateNorm) return ARTIST_EXACT
        val querySegments = artistSegments(queryArtist)
        val candidateSegments = artistSegments(candidateArtist)
        if (querySegments.isEmpty() || candidateSegments.isEmpty()) return ARTIST_EMPTY
        val queryWords = artistWords(queryArtist)
        val candidateWords = artistWords(candidateArtist)
        // 合唱/feat 对调 and "Smith, John" vs "John Smith": same words, other order.
        if (queryWords.size >= 2 && queryWords == candidateWords) return ARTIST_WORD_SET
        // Main artist hit on either side: the query's lead appears anywhere in
        // the candidate, or the candidate's lead anywhere in the query. A lead
        // that is one word of the other side's multi-word lead also counts
        // ("Weeknd" vs "The Weeknd", "Smith" vs "John Smith").
        val queryMain = querySegments.first()
        val candidateMain = candidateSegments.first()
        if (
            queryMain in candidateSegments ||
                candidateMain in querySegments ||
                candidateMain in artistWordsOfSegment(queryArtist) ||
                queryMain in artistWordsOfSegment(candidateArtist)
        )
            return ARTIST_MAIN
        if (
            querySegments.intersect(candidateSegments).isNotEmpty() ||
                queryWords.intersect(candidateWords).isNotEmpty()
        )
            return ARTIST_TOKEN
        return null
    }

    /** NFKC first so full-width separators (／＆，；) split like their ASCII forms. */
    private fun artistSegments(value: String): List<String> {
        val folded = Normalizer.normalize(value, Normalizer.Form.NFKC)
        val replaced = artistWordDelimiters.replace(folded, "/")
        return replaced.split(*artistDelimiters).map(::normalized).filter { it.isNotEmpty() }
    }

    private fun artistWords(value: String): Set<String> {
        val folded = Normalizer.normalize(value, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
        val replaced = artistWordDelimiters.replace(folded, " ")
        return replaced
            .split(*artistDelimiters, ' ', '\t')
            .map(::normalized)
            .filter { it.isNotEmpty() && it !in stopWords }
            .toSet()
    }

    /** Words of the lead segment only, for partial main-artist hits. */
    private fun artistWordsOfSegment(value: String): Set<String> {
        val folded = Normalizer.normalize(value, Normalizer.Form.NFKC)
        val lead =
            artistWordDelimiters
                .replace(folded, "/")
                .split(*artistDelimiters)
                .firstOrNull()
                .orEmpty()
        return lead
            .lowercase(Locale.ROOT)
            .split(' ', '\t')
            .map(::normalized)
            .filter { it.isNotEmpty() && it !in stopWords }
            .toSet()
    }
}

internal class ZeekrMediaLyrics(
    private val context: Context,
    private val worker: Handler,
    private val changed: () -> Unit,
) {
    private data class Track(
        val title: String,
        val artist: String,
        val album: String,
        val durationMillis: Long?,
    )

    /** A provider hit with the candidate metadata the cache sidecar must record. */
    private data class Hit(
        val text: String,
        val candidateArtist: String,
        val candidateDurationMillis: Long,
        val source: String,
        val cacheable: Boolean = true,
    )

    private data class Scored<T>(
        val score: Int,
        val payload: T,
        val artist: String,
        val durationMillis: Long,
    )

    /** Aggregate counts for the single diagnostic line per lookup; never titles or hashes. */
    private class Stats {
        var source = "none"
        var lines = 0
        var candidates = 0
        var rejected = 0
        var cache = "miss"
    }

    private val executor = Executors.newSingleThreadExecutor()
    private var pending: Future<*>? = null
    private var generation = 0
    private var requested: Track? = null
    private var latest: Track? = null
    private var attempts = 0
    private var inFlight = false
    private var lastRequestMillis = 0L
    private var lrc = ZeekrTimedLyrics.EMPTY
    @Volatile private var active: HttpURLConnection? = null

    /**
     * Same song (title equal, artist equal or one side still empty) is looked up at most
     * [MAX_ATTEMPTS] times. Artist/duration arriving late while the result is still empty
     * re-queries immediately instead of waiting out the repeat window; a different song resets the
     * attempt count.
     */
    fun forTrack(info: CarPlayNowPlaying): ZeekrTimedLyrics {
        val title = info.title?.trim()?.takeIf { it.isNotEmpty() } ?: return ZeekrTimedLyrics.EMPTY
        val track =
            Track(
                title,
                info.artist?.trim().orEmpty(),
                info.album?.trim().orEmpty(),
                info.durationMillis?.takeIf { it > 0 },
            )
        val previous = requested
        if (previous == null || !sameSong(previous, track)) {
            attempts = 0
            lrc = ZeekrTimedLyrics.EMPTY
            startLookup(track)
            return lrc
        }
        latest = track
        if (lrc.text.isNotEmpty() || inFlight || attempts >= MAX_ATTEMPTS) return lrc
        val metadataArrived =
            (previous.artist.isEmpty() && track.artist.isNotEmpty()) ||
                (previous.durationMillis == null && track.durationMillis != null)
        if (metadataArrived || System.currentTimeMillis() - lastRequestMillis >= REPEAT_MILLIS) {
            startLookup(track)
        }
        return lrc
    }

    private fun sameSong(a: Track, b: Track): Boolean {
        if (ZeekrLyricMatcher.normalized(a.title) != ZeekrLyricMatcher.normalized(b.title))
            return false
        val artistA = ZeekrLyricMatcher.normalized(a.artist)
        val artistB = ZeekrLyricMatcher.normalized(b.artist)
        if (artistA.isNotEmpty() && artistB.isNotEmpty() && artistA != artistB) return false
        // Same title/artist but a duration far apart is another recording
        // (studio vs live), not metadata arriving late.
        val durationA = a.durationMillis
        val durationB = b.durationMillis
        return durationA == null || durationB == null || abs(durationA - durationB) <= 8_000
    }

    private fun startLookup(track: Track) {
        requested = track
        latest = track
        attempts++
        inFlight = true
        lastRequestMillis = System.currentTimeMillis()
        pending?.cancel(true)
        // HttpURLConnection ignores interrupts; drop the previous track's socket so the
        // single lyric thread can start the new lookup instead of waiting out its timeout.
        runCatching { active?.disconnect() }
        active = null
        val current = ++generation
        val attempt = attempts
        pending =
            executor.submit {
                val result = lookup(track, attempt)
                worker.post {
                    if (current != generation) return@post
                    inFlight = false
                    if (result != null && result.text.isNotEmpty()) {
                        lrc = result
                        changed()
                        return@post
                    }
                    // Metadata that arrived while this lookup was in flight gets
                    // its immediate re-query now, within the attempt cap.
                    val newer = latest
                    if (
                        newer != null &&
                            attempts < MAX_ATTEMPTS &&
                            sameSong(track, newer) &&
                            ((track.artist.isEmpty() && newer.artist.isNotEmpty()) ||
                                (track.durationMillis == null && newer.durationMillis != null))
                    ) {
                        startLookup(newer)
                    }
                }
            }
    }

    fun close() {
        generation++
        requested = null
        latest = null
        attempts = 0
        inFlight = false
        pending?.cancel(true)
        runCatching { active?.disconnect() }
        active = null
        executor.shutdownNow()
    }

    /**
     * Cached file first, then ZkPlay's domestic providers, LRCLIB, and an explicitly configured
     * endpoint.
     */
    private fun lookup(track: Track, attempt: Int): ZeekrTimedLyrics? {
        val stats = Stats()
        val result =
            try {
                lookupInner(track, stats)
            } catch (interrupted: InterruptedException) {
                stats.source = "interrupted"
                throw interrupted
            } finally {
                WheelKeyLog.note(
                    "lyrics lookup: src=${stats.source} lines=${stats.lines} cand=${stats.candidates} " +
                        "rej=${stats.rejected} cache=${stats.cache} attempt=$attempt"
                )
            }
        return result
    }

    private fun lookupInner(track: Track, stats: Stats): ZeekrTimedLyrics? {
        val directory = File(context.cacheDir, "carplay-lyrics")
        cleanOldCacheOnce(directory)
        val file = File(directory, ZeekrLyricMatcher.cacheFileName(track.title, track.artist))
        val sidecar = File(directory, ZeekrLyricMatcher.sidecarFileName(track.title, track.artist))
        readCache(track, file, sidecar, stats)?.let {
            stats.source = "cache"
            stats.lines = it.lineCount
            return it
        }

        val hit =
            kugou(track, stats)
                ?: netEase(track, stats)
                ?: qqMusic(track, stats)
                ?: lrclibGet(track, stats)
                ?: lrclibSearch(track, stats)
                ?: customApi(track)
                ?: lrcCx(track)
        val parsed = ZeekrTimedLyrics.parse(hit?.text.orEmpty())
        stats.source = hit?.source ?: "none"
        stats.lines = parsed.lineCount
        // No duration on either side, or a custom endpoint: never cached.
        if (
            parsed.text.isNotEmpty() &&
                hit != null &&
                hit.cacheable &&
                track.durationMillis != null &&
                hit.candidateDurationMillis > 0
        ) {
            runCatching {
                    directory.mkdirs()
                    file.writeText(parsed.text)
                    sidecar.writeText(
                        JSONObject()
                            .put("artist", hit.candidateArtist)
                            .put("durationMillis", hit.candidateDurationMillis)
                            .put("source", hit.source)
                            .toString()
                    )
                }
                .onFailure { Log.w(TAG, "lyric cache write failed", it) }
        }
        return parsed
    }

    /**
     * A cache entry is trusted only with its sidecar, and only while the candidate duration it
     * recorded is within 8 s of the playing track. Unknown playing duration cannot validate, so it
     * misses.
     */
    private fun readCache(
        track: Track,
        file: File,
        sidecar: File,
        stats: Stats,
    ): ZeekrTimedLyrics? {
        if (!file.isFile) return null
        val duration = track.durationMillis
        val meta =
            if (sidecar.isFile) {
                runCatching { JSONObject(sidecar.readText()) }.getOrNull()
            } else null
        val candidateDuration = meta?.optLong("durationMillis", 0L) ?: 0L
        val valid =
            duration != null &&
                candidateDuration > 0 &&
                abs(candidateDuration - duration) <= 8_000 &&
                meta?.optString("source").isNullOrBlank().not()
        if (!valid) {
            stats.cache = "reject"
            return null
        }
        val cached = ZeekrTimedLyrics.parse(runCatching { file.readText() }.getOrNull().orEmpty())
        if (cached.text.isEmpty()) {
            stats.cache = "reject"
            return null
        }
        stats.cache = "hit"
        return cached
    }

    /** One-time removal of pre-v2 entries, whose keys carried no duration. */
    private fun cleanOldCacheOnce(directory: File) {
        if (!directory.isDirectory) return
        val marker = File(directory, ".v2-cleaned")
        if (marker.isFile) return
        runCatching {
            directory.listFiles()?.forEach { entry ->
                if (entry.isFile && !entry.name.startsWith("v2-") && entry.name != marker.name) {
                    entry.delete()
                }
            }
            marker.writeText("v2")
        }
    }

    private fun buildQueries(track: Track): List<String> {
        val title = track.title.trim()
        if (title.isEmpty()) return emptyList()
        val artist = track.artist.trim()
        return if (artist.isEmpty()) listOf(title) else listOf("$title $artist", title)
    }

    /** Scores every candidate, then fetches lyrics best-first until one parses. */
    private fun <T> bestFirst(
        track: Track,
        stats: Stats,
        candidates: List<Triple<String, String, Long>>,
        payloads: List<T>,
        fetch: (Scored<T>) -> String?,
    ): Hit? {
        val scored = ArrayList<Scored<T>>()
        for ((index, candidate) in candidates.withIndex()) {
            stats.candidates++
            val score =
                ZeekrLyricMatcher.score(
                    track.title,
                    track.artist,
                    track.durationMillis,
                    candidate.first,
                    candidate.second,
                    candidate.third,
                )
            if (score == null) stats.rejected++
            else scored += Scored(score, payloads[index], candidate.second, candidate.third)
        }
        scored.sortByDescending { it.score }
        for (entry in scored) {
            val text = fetch(entry) ?: continue
            if (ZeekrTimedLyrics.parse(text).text.isNotEmpty()) {
                return Hit(text, entry.artist, entry.durationMillis, "")
            }
        }
        return null
    }

    /** ZkPlay's first provider: Kugou search then the LRC download. */
    private fun kugou(track: Track, stats: Stats): Hit? {
        val duration = track.durationMillis?.toString().orEmpty()
        val rows = LinkedHashMap<String, JSONObject>()
        for (query in buildQueries(track)) {
            val search =
                request(
                    "https://lyrics.kugou.com/search?ver=1&man=yes&client=pc&keyword=${encode(query)}&duration=$duration&hash="
                ) ?: continue
            val candidates =
                runCatching { JSONObject(search).optJSONArray("candidates") }.getOrNull()
                    ?: continue
            for (index in 0 until candidates.length()) {
                val row = candidates.optJSONObject(index) ?: continue
                val id = row.optString("id")
                if (id.isNotBlank() && row.optString("accesskey").isNotBlank())
                    rows.putIfAbsent(id, row)
            }
        }
        val list = rows.values.toList()
        return bestFirst(
                track,
                stats,
                list.map {
                    Triple(it.optString("song"), it.optString("singer"), it.optLong("duration", 0L))
                },
                list,
            ) { entry ->
                val body =
                    request(
                        "https://lyrics.kugou.com/download?ver=1&client=pc&id=${encode(entry.payload.optString("id"))}" +
                            "&accesskey=${encode(entry.payload.optString("accesskey"))}&fmt=lrc&charset=utf8"
                    ) ?: return@bestFirst null
                val content =
                    runCatching { JSONObject(body).optString("content") }.getOrNull().orEmpty()
                if (content.isBlank()) null
                else
                    runCatching { String(Base64.decode(content, Base64.DEFAULT), Charsets.UTF_8) }
                        .getOrDefault(content)
            }
            ?.copy(source = "kugou")
    }

    /** ZkPlay's second provider: NetEase search then the lyric endpoint. */
    private fun netEase(track: Track, stats: Stats): Hit? {
        val rows = LinkedHashMap<Long, JSONObject>()
        for (query in buildQueries(track)) {
            val search =
                request(
                    "https://music.163.com/api/search/get",
                    mapOf("Referer" to "https://music.163.com/"),
                    "s=${encode(query)}&type=1&offset=0&total=true&limit=8",
                ) ?: continue
            val songs =
                runCatching { JSONObject(search).optJSONObject("result")?.optJSONArray("songs") }
                    .getOrNull() ?: continue
            for (index in 0 until songs.length()) {
                val row = songs.optJSONObject(index) ?: continue
                val id = row.optLong("id", 0L)
                if (id > 0) rows.putIfAbsent(id, row)
            }
        }
        val list = rows.values.toList()
        fun names(row: JSONObject): String {
            val artists = row.optJSONArray("artists") ?: row.optJSONArray("ar")
            return (0 until (artists?.length() ?: 0))
                .mapNotNull { artists?.optJSONObject(it)?.optString("name") }
                .filter { it.isNotBlank() }
                .joinToString(" / ")
        }
        return bestFirst(
                track,
                stats,
                list.map {
                    Triple(
                        it.optString("name"),
                        names(it),
                        it.optLong("duration", it.optLong("dt", 0L)),
                    )
                },
                list,
            ) { entry ->
                val body =
                    request(
                        "https://music.163.com/api/song/lyric?id=${entry.payload.optLong("id", 0L)}&lv=1&kv=1&tv=-1",
                        mapOf("Referer" to "https://music.163.com/"),
                    ) ?: return@bestFirst null
                runCatching { JSONObject(body).optJSONObject("lrc")?.optString("lyric") }
                    .getOrNull()
            }
            ?.copy(source = "netease")
    }

    /** ZkPlay's third provider: QQ Music search then the lyric endpoint. */
    private fun qqMusic(track: Track, stats: Stats): Hit? {
        val rows = LinkedHashMap<String, JSONObject>()
        for (query in buildQueries(track)) {
            val search =
                request(
                    "https://c.y.qq.com/soso/fcgi-bin/client_search_cp?format=json&n=8&p=1&w=${encode(query)}",
                    mapOf("Referer" to "https://y.qq.com/"),
                ) ?: continue
            val songs =
                runCatching {
                        JSONObject(search)
                            .optJSONObject("data")
                            ?.optJSONObject("song")
                            ?.optJSONArray("list")
                    }
                    .getOrNull() ?: continue
            for (index in 0 until songs.length()) {
                val row = songs.optJSONObject(index) ?: continue
                val mid = row.optString("songmid")
                if (mid.isNotBlank()) rows.putIfAbsent(mid, row)
            }
        }
        val list = rows.values.toList()
        fun names(row: JSONObject): String {
            val singers = row.optJSONArray("singer")
            return (0 until (singers?.length() ?: 0))
                .mapNotNull { singers?.optJSONObject(it)?.optString("name") }
                .filter { it.isNotBlank() }
                .joinToString(" / ")
        }
        return bestFirst(
                track,
                stats,
                list.map {
                    Triple(it.optString("songname"), names(it), it.optLong("interval", 0L) * 1_000)
                },
                list,
            ) { entry ->
                val body =
                    request(
                        "https://c.y.qq.com/lyric/fcgi-bin/fcg_query_lyric_new.fcg?format=json&nobase64=1" +
                            "&songmid=${encode(entry.payload.optString("songmid"))}",
                        mapOf("Referer" to "https://y.qq.com/"),
                    ) ?: return@bestFirst null
                runCatching { unescapeHtml(JSONObject(body).optString("lyric")) }.getOrNull()
            }
            ?.copy(source = "qq")
    }

    /** LRCLIB exact lookup with all four parameters, response revalidated by scoring. */
    private fun lrclibGet(track: Track, stats: Stats): Hit? {
        val parameters = ArrayList<String>()
        parameters += "track_name=${encode(track.title)}"
        if (track.artist.isNotBlank()) parameters += "artist_name=${encode(track.artist)}"
        if (track.album.isNotBlank()) parameters += "album_name=${encode(track.album)}"
        track.durationMillis?.let { parameters += "duration=${(it / 1_000.0).roundToLong()}" }
        val raw =
            request(
                "https://lrclib.net/api/get?" + parameters.joinToString("&"),
                timeoutMillis = LOOKUP_TIMEOUT_MILLIS,
            ) ?: return null
        val row = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        return lrclibHit(track, stats, row, "lrclib-get")
    }

    /** LRCLIB structured search, scored and duration-ordered like the domestic providers. */
    private fun lrclibSearch(track: Track, stats: Stats): Hit? {
        val parameters = ArrayList<String>()
        parameters += "track_name=${encode(track.title)}"
        if (track.artist.isNotBlank()) parameters += "artist_name=${encode(track.artist)}"
        if (track.album.isNotBlank()) parameters += "album_name=${encode(track.album)}"
        val raw =
            request(
                "https://lrclib.net/api/search?" + parameters.joinToString("&"),
                timeoutMillis = SEARCH_TIMEOUT_MILLIS,
            ) ?: return null
        val rows = runCatching { JSONArray(raw) }.getOrNull() ?: return null
        val scored = ArrayList<Pair<Int, JSONObject>>()
        for (index in 0 until rows.length()) {
            val row = rows.optJSONObject(index) ?: continue
            stats.candidates++
            val score =
                ZeekrLyricMatcher.lrclibScore(
                    track.title,
                    track.artist,
                    track.durationMillis,
                    row.optString("trackName"),
                    row.optString("artistName"),
                    row.optDouble("duration", Double.NaN),
                    row.optBoolean("instrumental", false),
                )
            if (score == null) stats.rejected++ else scored += score to row
        }
        // Score already penalizes duration distance; break ties by it directly.
        val wanted = track.durationMillis
        scored.sortWith(
            compareByDescending<Pair<Int, JSONObject>> { it.first }
                .thenBy {
                    val candidate =
                        ZeekrLyricMatcher.durationMillisFromSeconds(
                            it.second.optDouble("duration", Double.NaN)
                        )
                    if (wanted != null && candidate > 0) abs(candidate - wanted) else Long.MAX_VALUE
                }
        )
        for ((_, row) in scored) {
            val synced = row.optString("syncedLyrics")
            if (ZeekrTimedLyrics.parse(synced).text.isNotEmpty()) {
                return Hit(
                    synced,
                    row.optString("artistName"),
                    ZeekrLyricMatcher.durationMillisFromSeconds(
                        row.optDouble("duration", Double.NaN)
                    ),
                    "lrclib-search",
                )
            }
        }
        return null
    }

    private fun lrclibHit(track: Track, stats: Stats, row: JSONObject, source: String): Hit? {
        stats.candidates++
        val score =
            ZeekrLyricMatcher.lrclibScore(
                track.title,
                track.artist,
                track.durationMillis,
                row.optString("trackName"),
                row.optString("artistName"),
                row.optDouble("duration", Double.NaN),
                row.optBoolean("instrumental", false),
            )
        if (score == null) {
            stats.rejected++
            return null
        }
        val synced = row.optString("syncedLyrics")
        if (ZeekrTimedLyrics.parse(synced).text.isEmpty()) return null
        return Hit(
            synced,
            row.optString("artistName"),
            ZeekrLyricMatcher.durationMillisFromSeconds(row.optDouble("duration", Double.NaN)),
            source,
        )
    }

    /**
     * Only an endpoint the driver configured in `hud_config`; there is no paid default, and it is
     * never cached.
     */
    private fun customApi(track: Track): Hit? {
        val preferences = context.getSharedPreferences("hud_config", Context.MODE_PRIVATE)
        if (!preferences.getBoolean("custom_lyric_api_enabled", false)) return null
        val endpoint =
            preferences.getString("custom_lyric_api", null)?.trim()?.takeIf { it.isNotEmpty() }
                ?: return null
        val separator = if (endpoint.contains('?')) '&' else '?'
        val text =
            fetch(
                "$endpoint$separator" +
                    "title=${encode(track.title)}&artist=${encode(track.artist)}",
                API_TIMEOUT_MILLIS,
            ) ?: return null
        return Hit(text, "", 0L, "custom", cacheable = false)
    }

    /**
     * ZCarPlay's default public lyric endpoint, used as the last fallback. It sends only the
     * title and artist in the query and returns JSON or LRC text.
     */
    private fun lrcCx(track: Track): Hit? {
        if (track.title.isBlank()) return null
        val text =
            fetch(
                "https://api.lrc.cx/lyrics?title=${encode(track.title)}" +
                    "&artist=${encode(track.artist)}",
                API_TIMEOUT_MILLIS,
            ) ?: return null
        return Hit(text, track.artist, track.durationMillis ?: 0L, "lrc-cx")
    }

    /**
     * ZCarPlay's x11.g(): a JSON response is reduced to its LRC text; untimed text is not a result.
     */
    private fun fetch(address: String, timeoutMillis: Int): String? {
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
        val raw = request(address, timeoutMillis = timeoutMillis) ?: return null
        val trimmed = raw.trim()
        val lrcText =
            when {
                trimmed.startsWith("[") -> trimmed
                trimmed.startsWith("{") ->
                    runCatching { fromObject(JSONObject(trimmed), 0) }.getOrNull()
                else -> null
            } ?: return null
        return lrcText.takeIf { ZeekrTimedLyrics.parse(it).text.isNotEmpty() }
    }

    private fun request(
        address: String,
        headers: Map<String, String> = emptyMap(),
        postForm: String? = null,
        timeoutMillis: Int = DEFAULT_TIMEOUT_MILLIS,
    ): String? {
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
        val connection =
            try {
                val network =
                    context
                        .getSystemService(ConnectivityManager::class.java)
                        ?.let(InternetNetworkSelector::select)
                (network?.openConnection(URL(address)) ?: URL(address).openConnection())
                    as HttpURLConnection
            } catch (error: Exception) {
                Log.w(TAG, "lyric open failed: ${error.javaClass.simpleName}")
                return null
            }
        active = connection
        return try {
            connection.connectTimeout = CONNECT_TIMEOUT_MILLIS
            connection.readTimeout = timeoutMillis
            connection.setRequestProperty("User-Agent", "ZkPlay")
            connection.setRequestProperty("Accept", "application/json, text/plain, */*")
            headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
            if (postForm != null) {
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.setRequestProperty(
                    "Content-Type",
                    "application/x-www-form-urlencoded; charset=UTF-8",
                )
                connection.outputStream.use { it.write(postForm.toByteArray(Charsets.UTF_8)) }
            }
            when (connection.responseCode) {
                200 ->
                    connection.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                        val buffer = CharArray(4096)
                        buildString {
                            while (true) {
                                val count = reader.read(buffer)
                                if (count < 0) break
                                if (length + count > MAX_RESPONSE_CHARS) return null
                                append(buffer, 0, count)
                            }
                        }
                    }
                else -> null
            }
        } catch (interrupted: InterruptedException) {
            throw interrupted
        } catch (error: Exception) {
            Log.w(TAG, "lyric request failed: ${error.javaClass.simpleName}")
            null
        } finally {
            if (active === connection) active = null
            runCatching { connection.disconnect() }
        }
    }

    /**
     * ZCarPlay's x11.c(): the first lyric-bearing field of a JSON response, at most four levels
     * deep.
     */
    private fun fromObject(entry: JSONObject, depth: Int): String? {
        if (depth > 4) return null
        for (field in LYRIC_FIELDS) {
            val value = entry.optString(field)
            if (value.isNotBlank() && ZeekrTimedLyrics.parse(value).text.isNotEmpty()) return value
        }
        for (field in entry.keys()) {
            val nested = entry.optJSONObject(field) ?: continue
            fromObject(nested, depth + 1)?.let {
                return it
            }
        }
        return null
    }

    private fun encode(value: String) = URLEncoder.encode(value, "UTF-8")

    private fun unescapeHtml(text: String): String {
        var value = text
        for ((entity, replacement) in HTML_ENTITIES) value = value.replace(entity, replacement)
        return value
    }

    companion object {
        private const val TAG = "ZeePlay-Lyrics"
        private const val CONNECT_TIMEOUT_MILLIS = 2_500
        private const val DEFAULT_TIMEOUT_MILLIS = 3_500
        private const val API_TIMEOUT_MILLIS = 8_000
        private const val LOOKUP_TIMEOUT_MILLIS = 5_000
        private const val SEARCH_TIMEOUT_MILLIS = 8_000
        private const val MAX_RESPONSE_CHARS = 512 * 1024
        private const val REPEAT_MILLIS = 300_000L
        private const val MAX_ATTEMPTS = 2
        private val LYRIC_FIELDS = listOf("syncedLyrics", "lyrics", "lrc", "lyric")
        private val HTML_ENTITIES =
            listOf(
                "&#58;" to ":",
                "&#46;" to ".",
                "&#10;" to "\n",
                "&#13;" to "\r",
                "&#32;" to " ",
                "&#45;" to "-",
                "&#40;" to "(",
                "&#41;" to ")",
                "&apos;" to "'",
                "&quot;" to "\"",
                "&amp;" to "&",
            )
    }
}
