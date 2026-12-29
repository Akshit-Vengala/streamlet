package cloudstream.desktop.app.tv

import cloudstream.desktop.app.ui.SubCue
import cloudstream.desktop.contracts.PlaybackSource
import cloudstream.desktop.player.MpvOptions
import com.sun.net.httpserver.HttpExchange
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okio.BufferedSource
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import org.jetbrains.skia.Rect
import org.jetbrains.skia.SamplingMode
import org.jetbrains.skia.Surface
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * What the TV loads by URL: video (with the headers a source's server insists on, over the host's own DNS setting) and
 * posters shrunk to TV size. Remote addresses are signed, so the host only ever fetches what it handed out itself.
 */
class TvMedia(private val client: () -> OkHttpClient) {
    private val key = SecretKeySpec(ByteArray(32).also { SecureRandom().nextBytes(it) }, "HmacSHA256")
    private fun sign(s: String) = Mac.getInstance("HmacSHA256").run { init(key); doFinal(s.toByteArray()) }.take(12).joinToString("") { "%02x".format(it) }

    /** "/[prefix]/signature/address" for [url]. */
    fun path(prefix: String, url: String) =
        "/$prefix/${sign("$prefix $url")}/${Base64.getUrlEncoder().withoutPadding().encodeToString(url.toByteArray())}"

    /** The address in a [path], or null when this host did not make it. */
    fun url(prefix: String, signature: String, encoded: String): String? {
        val url = runCatching { String(Base64.getUrlDecoder().decode(encoded)) }.getOrNull() ?: return null
        return url.takeIf { MessageDigest.isEqual(sign("$prefix $url").toByteArray(), signature.toByteArray()) }
    }

    private fun fetch(url: String, headers: Map<String, String>, timeoutSec: Long = 0): Response {
        val b = Request.Builder().url(url).header("User-Agent", MpvOptions.DEFAULT_UA)
        headers.forEach { (k, v) -> b.header(k, v) }
        return client().newBuilder().cache(null).callTimeout(timeoutSec, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()
            .newCall(b.build()).execute()
    }

    /** The playlist at [url] and the address it really came from, or null when there is no playlist there. Blocking. */
    fun playlist(url: String, src: PlaybackSource): Pair<String, HttpUrl>? = fetch(url, headersOf(src), PLAYLIST_SEC).use { r ->
        val body = r.body.source()
        if (r.isSuccessful && isPlaylist(body)) body.readUtf8() to r.request.url else null
    }

    /** [bytes] of a file that is [total] bytes long (0 = not known). */
    class Part(val bytes: ByteArray, val total: Long)

    /** Up to 64 KB of the file [src] from position [from], or null. Blocking. */
    fun part(src: PlaybackSource, from: Long): Part? =
        fetch(src.url, headersOf(src) + ("Range" to "bytes=$from-${from + PART_SIZE - 1}"), PLAYLIST_SEC).use { r ->
            if (!r.isSuccessful || (from > 0 && r.code != 206)) return null
            val body = r.body.source()
            body.request(PART_SIZE)
            val total = if (r.code == 206) r.header("Content-Range")?.substringAfterLast('/')?.toLongOrNull() else r.body.contentLength()
            Part(body.buffer.readByteArray(minOf(PART_SIZE, body.buffer.size)), total?.coerceAtLeast(0) ?: 0)
        }

    /** Opens [src] the way the TV will, down to its first video segment. Blocking; its type, or null when it doesn't work. */
    fun probe(src: PlaybackSource, isDash: Boolean): String? {
        fun works(url: String, depth: Int): String? = fetch(url, headersOf(src), PROBE_SEC).use { r ->
            val body = r.body.source()
            when {
                !r.isSuccessful || !body.request(1) -> null
                isPlaylist(body) -> {
                    val first = body.readUtf8().lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
                    first?.takeIf { depth < 3 }?.let { r.request.url.resolve(it) }?.let { works(it.toString(), depth + 1) }?.let { "hls" }
                }
                // An error page with status 200. Only for the source itself: some servers label real segments as text/html.
                depth == 0 && r.header("Content-Type").orEmpty().startsWith("text/html", true) -> null
                else -> if (isDash) "dash" else "file"
            }
        }
        return runCatching { works(src.url, 0) }.getOrNull()
    }

    /** Streams [url] to the TV; addresses inside an HLS playlist are replaced by [localPath] ones. */
    fun proxy(ex: HttpExchange, url: String, src: PlaybackSource, localPath: (String) -> String) {
        val range = ex.requestHeaders.getFirst("Range")?.let { mapOf("Range" to it) }.orEmpty()
        fetch(url, headersOf(src) + range).use { r ->
            val body = r.body.source()
            if (r.isSuccessful && isPlaylist(body)) {
                ex.send(200, "application/vnd.apple.mpegurl", rewritePlaylist(body.readUtf8(), r.request.url, localPath).toByteArray())
                return
            }
            for (h in listOf("Content-Range", "Accept-Ranges")) r.header(h)?.let { ex.responseHeaders.set(h, it) }
            // Some servers disguise segments as pictures or pages; the player should look at the bytes instead.
            val type = r.header("Content-Type")?.takeUnless { it.startsWith("image/", true) || it.startsWith("text/html", true) }
            ex.responseHeaders.set("Content-Type", type ?: "application/octet-stream")
            val length = r.body.contentLength()
            ex.sendResponseHeaders(r.code, if (length < 0) 0 else if (length == 0L) -1 else length)
            if (length != 0L) ex.responseBody.use { body.inputStream().copyTo(it, 64 * 1024) }
        }
    }

    /** The picture at [url] as a JPEG at most [width] pixels wide, or null. */
    fun picture(url: String, width: Int): ByteArray? = runCatching {
        val bytes = fetch(url, mapOf("User-Agent" to "Mozilla/5.0"), 15).use { r ->
            if (!r.isSuccessful || r.body.source().request(MAX_PICTURE)) return null
            r.body.bytes()
        }
        Image.makeFromEncoded(bytes).use { img ->
            val w = minOf(width, img.width)
            val h = (img.height.toLong() * w / img.width).toInt().coerceIn(1, 4 * width)
            Surface.makeRasterN32Premul(w, h).use { s ->
                s.canvas.drawImageRect(img, Rect.makeWH(img.width.toFloat(), img.height.toFloat()), Rect.makeWH(w.toFloat(), h.toFloat()), SamplingMode.MITCHELL, null, true)
                s.makeImageSnapshot().use { it.encodeToData(EncodedImageFormat.JPEG, 82)?.bytes }
            }
        }
    }.getOrNull()

    companion object {
        private const val PROBE_SEC = 10L
        private const val PLAYLIST_SEC = 5L
        private const val PART_SIZE = 64 * 1024L
        private const val MAX_PICTURE = 20_000_000L

        fun headersOf(src: PlaybackSource): Map<String, String> = src.headers + listOfNotNull(src.referer?.let { "Referer" to it })

        private fun isPlaylist(body: BufferedSource) = body.request(7) && body.peek().readUtf8(7) == "#EXTM3U"

        private val URI_ATTRIBUTE = Regex("URI=\"([^\"]*)\"")

        /** Every address in an HLS playlist (variants, segments, keys, audio tracks) made absolute and passed through [localPath]. */
        fun rewritePlaylist(text: String, base: HttpUrl, localPath: (String) -> String): String {
            fun local(u: String) = base.resolve(u)?.let { localPath(it.toString()) } ?: u // not http (data:, skd:): as it is
            return text.lineSequence().joinToString("\n") { line ->
                when {
                    line.isBlank() -> line
                    line.startsWith("#") -> URI_ATTRIBUTE.replace(line) { "URI=\"${local(it.groupValues[1])}\"" }
                    else -> local(line.trim())
                }
            }
        }

        /** Any subtitle format the desktop app reads, as plain SRT: the one format the TV has to know. */
        fun toSrt(cues: List<SubCue>): String {
            fun t(ms: Long) = "%02d:%02d:%02d,%03d".format(ms / 3_600_000, ms / 60_000 % 60, ms / 1000 % 60, ms % 1000)
            return cues.withIndex().joinToString("\n") { (i, c) -> "${i + 1}\n${t(c.startMs)} --> ${t(c.endMs)}\n${c.text}\n" }
        }
    }
}

internal fun HttpExchange.send(code: Int, type: String, body: ByteArray) {
    responseHeaders.set("Content-Type", type)
    sendResponseHeaders(code, if (body.isEmpty()) -1 else body.size.toLong())
    if (body.isNotEmpty()) responseBody.use { it.write(body) }
}
