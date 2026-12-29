package cloudstream.desktop.app

import cloudstream.desktop.app.domain.SourceLink
import cloudstream.desktop.app.tv.TV_LANGUAGES
import cloudstream.desktop.app.tv.TvMedia
import cloudstream.desktop.app.tv.audioRank
import cloudstream.desktop.contracts.PlaybackSource
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import java.nio.ByteBuffer
import java.util.Locale

/** What the start of a stream tells about it (see the same fields of [SourceLink]); empty / 0 = it doesn't say. */
data class StreamInfo(val audio: List<String> = emptyList(), val lengthMs: Long = 0, val fileId: String = "")

/** Reads [StreamInfo] from a source without playing it: its playlists, or the first (and for some MP4s last) bytes of a file. */
class StreamCheck(client: () -> OkHttpClient) {
    private val media = TvMedia(client)

    /** Blocking. Anything that can't be read is just not known. */
    fun look(src: PlaybackSource): StreamInfo =
        runCatching { if (src.isM3u8) hls(src) else if (src.isDash) StreamInfo() else file(src) }.getOrDefault(StreamInfo())

    private fun hls(src: PlaybackSource): StreamInfo {
        val (text, base) = media.playlist(src.url, src) ?: return StreamInfo()
        val variant = firstVariant(text, base)
        val segments = runCatching { segmentLengths(if (variant == null) text else media.playlist(variant, src)?.first.orEmpty()) }.getOrDefault(emptyList())
        // Where the segments are cut depends on the video itself: the same list on another server is the same file.
        return StreamInfo(audioLanguages(text), segments.sum(), if (segments.isEmpty()) "" else "hls:${segments.sum()}:${segments.size}:${segments.hashCode()}")
    }

    private fun file(src: PlaybackSource): StreamInfo {
        var part = media.part(src, 0) ?: return StreamInfo()
        var ms = mkvLength(part.bytes)
        var at = 0L
        // An MP4's index can be behind the video: go where the next box starts.
        for (i in 0 until 3) {
            if (ms > 0 || (i == 0 && !part.bytes.startsWith("ftyp", 4))) break
            val (length, next) = mp4Length(part.bytes)
            ms = length
            if (ms > 0 || next <= 0) break
            at += next
            part = media.part(src, at) ?: break
        }
        return if (ms <= 0) StreamInfo() else StreamInfo(lengthMs = ms, fileId = if (part.total > 0) "size:${part.total}" else "")
    }

    companion object {
        private fun lines(playlist: String) = playlist.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }

        private fun firstVariant(master: String, base: HttpUrl): String? =
            lines(master).dropWhile { !it.startsWith("#EXT-X-STREAM-INF") }.firstOrNull { !it.startsWith("#") }?.let { base.resolve(it)?.toString() }

        /** Milliseconds of every segment of a finished media playlist; empty for a live one. */
        fun segmentLengths(playlist: String): List<Long> =
            if ("#EXT-X-ENDLIST" !in playlist) emptyList()
            else lines(playlist).filter { it.startsWith("#EXTINF:") }
                .map { ((it.substringAfter(':').substringBefore(',').trim().toDoubleOrNull() ?: 0.0) * 1000).let(Math::round) }.toList()

        /** Languages of the separate audio tracks a master playlist lists (see [spokenLanguages]). */
        fun audioLanguages(playlist: String): List<String> =
            spokenLanguages(lines(playlist).filter { it.startsWith("#EXT-X-MEDIA:") && "TYPE=AUDIO" in it }.map { l ->
                fun attr(name: String) = Regex("[:,]$name=\"([^\"]*)\"").find(l)?.groupValues?.get(1)
                attr("LANGUAGE") to attr("NAME")
            }.toList())

        private fun ByteArray.startsWith(s: String, at: Int) = size >= at + s.length && String(this, at, s.length, Charsets.ISO_8859_1) == s

        /** The length in ms of the MP4 whose boxes start at [b] (0 = not in here), and how far on the first box not in [b] starts. */
        fun mp4Length(b: ByteArray): Pair<Long, Long> {
            val buf = ByteBuffer.wrap(b)
            var at = 0L
            while (at + 16 <= b.size) {
                val p = at.toInt()
                val size = (buf.getInt(p).toLong() and 0xFFFFFFFFL).let { if (it == 1L) buf.getLong(p + 8) else it }
                if (size < 8) return 0L to 0L
                // "mvhd" is the first thing in "moov".
                if (b.startsWith("moov", p + 4)) {
                    if (!b.startsWith("mvhd", p + 12) || p + 48 > b.size) return 0L to 0L
                    val long = b[p + 16].toInt() == 1
                    val scale = buf.getInt(p + if (long) 36 else 28).toLong()
                    val length = if (long) buf.getLong(p + 40) else buf.getInt(p + 32).toLong()
                    return (if (scale > 0 && length > 0) length * 1000 / scale else 0L) to 0L
                }
                at += size
            }
            return 0L to at
        }

        /** The length in ms an MKV / WebM file starting with [b] gives; 0 = none, or another kind of file. */
        fun mkvLength(b: ByteArray): Long = runCatching {
            val buf = ByteBuffer.wrap(b)
            fun number(keepMark: Boolean): Long {
                val first = buf.get().toInt() and 0xFF
                val more = Integer.numberOfLeadingZeros(first) - 24
                var v = (if (keepMark) first else first and (0x7F shr more)).toLong()
                repeat(more) { v = (v shl 8) or (buf.get().toLong() and 0xFF) }
                return v
            }
            if (buf.getInt(0) != 0x1A45DFA3) return 0
            var scale = 1_000_000L; var length = 0.0
            // Falls off the end of [b] (caught below) when the header is longer than what was read.
            while (length == 0.0) {
                val id = number(true); val size = number(false)
                when (id) {
                    0x18538067L, 0x1549A966L -> {} // Segment, Info: look inside
                    0x1F43B675L -> return 0 // the video itself starts: no length given
                    0x2AD7B1L -> { scale = 0; repeat(size.toInt()) { scale = (scale shl 8) or (buf.get().toLong() and 0xFF) } }
                    0x4489L -> length = if (size == 4L) buf.getFloat().toDouble() else buf.getDouble()
                    else -> buf.position(Math.addExact(buf.position(), Math.toIntExact(size)))
                }
            }
            // The scale normally comes first; the rest of Info is not worth reading for the odd file where it doesn't.
            (length * scale / 1_000_000).toLong()
        }.getOrDefault(0)
    }
}

private val languageNames: Map<String, String> by lazy {
    val byCode = Locale.getISOLanguages().flatMap { code ->
        val l = Locale.forLanguageTag(code)
        val name = l.getDisplayLanguage(Locale.ENGLISH)
        listOfNotNull(code to name, runCatching { l.isO3Language }.getOrNull()?.let { it to name })
    }.toMap()
    // Codes Java doesn't know (the older 3-letter ones, common in video files) or names differently than our list.
    byCode + mapOf("ger" to "German", "fre" to "French", "chi" to "Chinese", "bn" to "Bengali", "ben" to "Bengali")
}

/** English names of the languages of audio tracks given as (code, title); "?" = one that doesn't say. Empty: none says. */
fun spokenLanguages(tracks: List<Pair<String?, String?>>): List<String> = tracks.map { (code, title) ->
    languageNames[code?.substringBefore('-')?.lowercase()] ?: TV_LANGUAGES.firstOrNull { "$code $title".contains(it, true) } ?: "?"
}.distinct().takeIf { it != listOf("?") }.orEmpty()

/** Like [audioRank], but the languages really found in the source ([SourceLink.audio]) beat what its name suggests. */
fun audioFit(l: SourceLink, lang: String): Int {
    val name = "${l.source} ${l.name}"
    return when {
        l.audio.isEmpty() || name.contains(lang, true) -> audioRank(name, lang)
        l.audio.any { it.equals(lang, true) } -> 0
        "?" in l.audio -> 1
        else -> 2
    }
}

/** Neither says it is in a language the other one isn't in. */
fun sameLanguage(a: SourceLink, b: SourceLink): Boolean {
    fun of(l: SourceLink) = l.audio.ifEmpty { TV_LANGUAGES.filter { "${l.source} ${l.name}".contains(it, true) } }
    val x = of(a); val y = of(b)
    return x.isEmpty() || y.isEmpty() || x.any { it in y }
}

/** What a file marked "has ads" is remembered by: the file itself where known (also finds its copies), and its address. */
fun adKeys(l: SourceLink): Set<String> = setOfNotNull(l.fileId.takeIf { it.isNotEmpty() }, "url:" + l.url.substringBefore('?'))

/** The user marked this file, or a copy of it on another server, as having ads in the picture. */
fun hasAds(l: SourceLink, marked: Set<String>) = marked.isNotEmpty() && adKeys(l).any { it in marked }

/** Lengths this close together are the same cut of a film without anything added. */
private const val SAME_LENGTH_MS = 5_000L
/** Longer by this much: probably ads. Even longer is another cut of the film, or something else entirely. */
private val ADS_LENGTH_MS = 15_000L..900_000L

/**
 * Sources that run longer than the others of the same title, probably because ads were put in: url -> how much longer (ms).
 * "The others" are the length most different files agree on, as ads differ from site to site; at least two must agree.
 */
fun longerThanUsual(links: List<SourceLink>, marked: Set<String> = emptySet()): Map<String, Long> {
    val known = links.filter { it.lengthMs > 0 }
    val clean = known.filterNot { it.adClip || hasAds(it, marked) }
    fun like(l: SourceLink, among: List<SourceLink>) = among.filter { Math.abs(it.lengthMs - l.lengthMs) <= SAME_LENGTH_MS }
    // A marked file may back up a clean one: an ad over the picture doesn't make it longer.
    val usual = clean.filter { like(it, known).size > 1 }
        .maxWithOrNull(compareBy({ l -> like(l, clean).distinctBy { it.fileKey }.size }, { like(it, known).size }, { -it.lengthMs })) ?: return emptyMap()
    return known.filter { it.lengthMs - usual.lengthMs in ADS_LENGTH_MS }.associate { it.url to it.lengthMs - usual.lengthMs }
}
