package cloudstream.desktop.app

import cloudstream.desktop.app.domain.SourceLink
import cloudstream.desktop.app.tv.TV_LANGUAGES
import cloudstream.desktop.contracts.PlaybackSource
import cloudstream.desktop.contracts.fakes.InMemoryKeyValueStore
import cloudstream.desktop.player.MpvOptions
import com.sun.net.httpserver.HttpServer
import okhttp3.OkHttpClient
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StreamCheckTest {
    private fun link(name: String, q: Int = 1080, min: Double = 0.0, file: String = "", vararg audio: String) =
        SourceLink(name, name, "https://x/$name?token=1", "", q, emptyMap(), true, false, audio.toList(), (min * 60_000).toLong(), file)

    @Test fun `languages a stream offers`() {
        val master = "#EXTM3U\n" +
            "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\",NAME=\"Track 1\",ASSOC-LANGUAGE=\"fr\",LANGUAGE=\"hi\",URI=\"h.m3u8\"\n" +
            "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\",NAME=\"English 5.1\",URI=\"e.m3u8\"\n" +
            "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\",NAME=\"Track 3\",LANGUAGE=\"und\",URI=\"u.m3u8\"\n" +
            "#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID=\"s\",NAME=\"Tamil\",LANGUAGE=\"ta\",URI=\"t.m3u8\"\n"
        assertEquals(listOf("Hindi", "English", "?"), StreamCheck.audioLanguages(master))
        assertEquals(listOf("German", "Japanese", "Portuguese"), spokenLanguages(listOf("ger" to null, "jpn" to "Stereo", "pt-BR" to null)))
        assertEquals(emptyList(), spokenLanguages(listOf(null to null, "und" to "Stereo")))
        // Every language offered in Settings is one a track's code can be matched with.
        for (l in TV_LANGUAGES) {
            val codes = MpvOptions.langCodes(l)
            assertEquals(2, codes[0].length, "$l: $codes")
            assertEquals(listOf(l), spokenLanguages(listOf(codes[0] to null)), l)
            assertEquals(listOf(l), spokenLanguages(listOf(codes[1] to null)), l)
        }
    }

    @Test fun `sources in the preferred language come first`() {
        val links = listOf(link("Plain"), link("English 1"), link("Checked", audio = arrayOf("English")), link("Multi", audio = arrayOf("English", "Tamil")),
            link("Half", 720, audio = arrayOf("English", "?")), link("Server [Hindi]", 480), link("Found", 360, audio = arrayOf("English", "Hindi")))
        assertEquals(listOf("Server [Hindi]", "Found", "Plain", "Half", "English 1", "Checked", "Multi"),
            orderSources(links, emptyList(), emptySet(), 1080, "Hindi").map { it.name })
        assertEquals("Plain", orderSources(links, emptyList(), emptySet(), 1080).first().name)
        assertEquals("Found", orderSources(links, listOf("Plain", "Found"), emptySet(), 1080, "Hindi").first().name, "priority among those that fit")
    }

    @Test fun `files that run longer than the others are suspected`() {
        val a = link("A", min = 130.0); val b = link("B", min = 130.03); val ads = link("Ads", min = 132.5)
        assertEquals(mapOf(ads.url to 150_000L), longerThanUsual(listOf(ads, a, b, link("Unknown"))))
        assertEquals(emptyMap(), longerThanUsual(listOf(a, ads)), "two that differ: no telling which is right")
        assertEquals(emptyMap(), longerThanUsual(listOf(a, b, link("Short", min = 95.0), link("Extended", min = 160.0), link("Close", min = 130.1))))
        // Five copies of one file with ads count once: two different files that agree outweigh them.
        assertEquals(5, longerThanUsual((1..5).map { link("C$it", min = 133.0, file = "size:1") } + a + b).size)
        // Once marked, the bad copies no longer count as "the others".
        val copies = (1..3).map { link("C$it", min = 133.0, file = "size:1") } + (1..2).map { link("D$it", min = 130.0, file = "size:2") }
        assertEquals(emptyMap(), longerThanUsual(copies))
        assertEquals(3, longerThanUsual(copies, setOf("size:1")).size)
        assertEquals(setOf(ads.url), longerThanUsual(listOf(a, b, ads), adKeys(a)).keys, "a marked file of normal length still shows what is normal")
    }

    @Test fun `suspected sources go after clean ones, marked ones and their copies last, also after a restart`() {
        val kv = InMemoryKeyValueStore()
        val s = AppSettings(kv).apply { setAudioLang("Hindi"); moveSource("Ads", 0) }
        val bad = link("Bad [Hindi]", file = "size:9"); val copy = link("Copy [Hindi]", file = "size:9")
        val links = listOf(bad, copy, link("Ads", min = 132.0), link("A", 480, 130.0), link("B", 360, 130.0), link("English"))
        assertEquals(listOf("Bad [Hindi]", "Copy [Hindi]", "A", "B", "Ads", "English"), s.order(links).map { it.name })
        s.setHasAds(bad, true)
        val again = AppSettings(kv)
        assertEquals(listOf("A", "B", "Ads", "English", "Bad [Hindi]", "Copy [Hindi]"), again.order(links).map { it.name })
        assertTrue(hasAds(bad.copy(url = "https://x/Bad [Hindi]?token=2", fileId = ""), again.adFiles.value), "a new token in the address is the same file")
        again.setHasAds(copy, false)
        assertFalse(hasAds(copy, again.adFiles.value))
    }

    @Test fun `sources that open with an ad go after clean ones and don't count as the usual length`() {
        val ads = listOf("X", "Y", "Z").map { link(it, min = 133.0).copy(adClip = true) }
        val links = ads + link("A", 480, 130.0) + link("B", 360, 130.0) + link("Hindi", min = 133.0).copy(adClip = true)
        assertEquals(listOf("A", "B", "X", "Y", "Z", "Hindi"), orderSources(links, emptyList(), emptySet(), 1080).map { it.name })
        assertEquals("Hindi", orderSources(links, emptyList(), emptySet(), 1080, "Hindi").first().name, "the wanted language with ads beats another one without")
        assertEquals(4, longerThanUsual(links).size)
    }

    @Test fun `two sources in the same language`() {
        assertFalse(sameLanguage(link("Player 1 - Hindi"), link("Player 1 - Telugu")))
        assertFalse(sameLanguage(link("Player 1 - Hindi"), link("X", audio = arrayOf("Telugu"))))
        assertTrue(sameLanguage(link("Player 1 - Hindi"), link("X", audio = arrayOf("English", "Hindi"))))
        assertTrue(sameLanguage(link("Player 1 - Hindi"), link("WEB-DL")), "doesn't say")
    }

    @Test fun `ad clips are recognised by their pictures, black bars or not`() {
        val lines = javaClass.getResourceAsStream("/ad-clips.txt")!!.bufferedReader().readLines().filter { it[0] != '#' }
        val bits = LongArray(4) { lines[5].substring(it * 16, it * 16 + 16).toULong(16).toLong() }
        // A picture with just those brightness steps, 10 pixels per field, inside bars with a small logo on them.
        fun picture(bar: Int) = java.awt.image.BufferedImage(170 + 2 * bar, 160 + bar, java.awt.image.BufferedImage.TYPE_INT_RGB).also { img ->
            for (r in 0 until 16) {
                val row = IntArray(17); for (c in 0 until 16) row[c + 1] = row[c] + if (bits[r / 4] shr (r % 4 * 16 + c) and 1L == 1L) -12 else 4
                for (y in 0 until 10) for (x in 0 until 170) img.setRGB(bar + x, bar / 2 + r * 10 + y, java.awt.Color(row[x / 10] - row.min() + 30, row[x / 10] - row.min() + 30, row[x / 10] - row.min() + 30).rgb)
            }
            if (bar > 0) for (y in 0 until 12) for (x in 0 until 20) img.setRGB(x, y, -1)
        }
        assertEquals(0, AdClips.distance(bits, AdClips.print(picture(0))!!))
        assertTrue(AdClips.isKnown(picture(0)) && AdClips.isKnown(picture(40)))
        val other = java.awt.image.BufferedImage(170, 160, java.awt.image.BufferedImage.TYPE_INT_RGB).also { for (y in 0 until 160) for (x in 0 until 170) it.setRGB(x, y, java.awt.Color(x, y, 90).rgb) }
        assertFalse(AdClips.isKnown(other))
        assertFalse(AdClips.isKnown(java.awt.image.BufferedImage(170, 160, java.awt.image.BufferedImage.TYPE_INT_RGB)), "black says nothing")
    }

    // ---- reading files

    private fun box(type: String, body: ByteArray) = ByteBuffer.allocate(8 + body.size).putInt(8 + body.size).put(type.toByteArray()).put(body).array()
    private fun mvhd(scale: Int, length: Long, long: Boolean) = box("mvhd", ByteBuffer.allocate(108).apply {
        if (long) { put(0, 1); putInt(20, scale); putLong(24, length) } else { putInt(12, scale); putInt(16, length.toInt()) }
    }.array())
    private val ftyp = box("ftyp", "isom0000".toByteArray())
    private val mdat = box("mdat", ByteArray(200_000))
    private val mkv = ByteBuffer.allocate(100_000).apply {
        fun hex(s: String) = s.split(' ').forEach { put(it.toInt(16).toByte()) }
        hex("1A 45 DF A3 84 42 86 81 01") // header
        hex("18 53 80 67 01 FF FF FF FF FF FF FF") // Segment, size not known
        hex("EC 40 64"); put(ByteArray(100)) // Void
        hex("15 49 A9 66 8E 2A D7 B1 83 0F 42 40 44 89 84"); putFloat(5_400_000f)
    }.array()

    @Test fun `length and identity of a source, wherever the file keeps them`() {
        val list = "#EXTM3U\n#EXTINF:4.004,\na.ts\n#EXTINF:3.5,x\nb.ts\n"
        val pages = mapOf(
            "/front.mp4" to ftyp + box("moov", mvhd(1000, 7_200_000, false)) + mdat,
            "/back.mp4" to ftyp + mdat + box("free", ByteArray(20)) + box("moov", mvhd(90_000, 90_000L * 7200, true)),
            "/film.mkv" to mkv, "/page.mp4" to "<html>Gone</html>".toByteArray(), "/cut.mp4" to ftyp + mdat,
            "/master.m3u8" to "#EXTM3U\n#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\",NAME=\"x\",LANGUAGE=\"ta\",URI=\"a.m3u8\"\n#EXT-X-STREAM-INF:BANDWIDTH=1\nv/i.m3u8\n".toByteArray(),
            "/v/i.m3u8" to (list + "#EXT-X-ENDLIST\n").toByteArray(), "/live.m3u8" to list.toByteArray(),
            "/copy.m3u8" to (list.replace("4.004", "4.004000").replace("a.ts", "https://other/1.ts") + "#EXT-X-ENDLIST\n").toByteArray(),
            "/other.m3u8" to ("#EXTM3U\n#EXTINF:3.504,\na.ts\n#EXTINF:4.0,\nb.ts\n#EXT-X-ENDLIST\n").toByteArray(),
        )
        var ranges = true; var sent = 0L
        val site = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { ex ->
                val body = pages[ex.requestURI.path]?.takeIf { ex.requestHeaders.getFirst("Referer") == "https://site/" }
                val r = ex.requestHeaders.getFirst("Range")?.takeIf { ranges }?.removePrefix("bytes=")?.split('-')?.map { it.toInt() }
                if (body == null || (r != null && r[0] >= body.size)) { ex.sendResponseHeaders(if (body == null) 403 else 416, -1); return@createContext }
                val out = if (r == null) body else body.copyOfRange(r[0], minOf(r[1] + 1, body.size))
                if (r != null) ex.responseHeaders.set("Content-Range", "bytes ${r[0]}-${r[0] + out.size - 1}/${body.size}")
                sent += out.size
                ex.sendResponseHeaders(if (r == null) 200 else 206, out.size.toLong())
                runCatching { ex.responseBody.use { it.write(out) } }
            }
            start()
        }
        try {
            val check = StreamCheck { OkHttpClient() }
            fun look(path: String) = check.look(PlaybackSource("http://127.0.0.1:${site.address.port}$path", emptyMap(), "https://site/", path.endsWith("m3u8"), false, emptyList()))
            assertEquals(StreamInfo(lengthMs = 7_200_000, fileId = "size:${pages["/front.mp4"]!!.size}"), look("/front.mp4"))
            assertEquals(StreamInfo(lengthMs = 7_200_000, fileId = "size:${pages["/back.mp4"]!!.size}"), look("/back.mp4"))
            assertEquals(StreamInfo(lengthMs = 5_400_000, fileId = "size:100000"), look("/film.mkv"))
            assertTrue(sent < 300_000, "only the ends of the files were read: $sent")
            for (p in listOf("/page.mp4", "/cut.mp4", "/gone.mp4", "/gone.m3u8")) assertEquals(StreamInfo(), look(p), p)

            val hls = look("/master.m3u8")
            assertEquals(listOf("Tamil") to 7504L, hls.audio to hls.lengthMs)
            assertEquals(hls.fileId, look("/copy.m3u8").fileId, "the same file on another server")
            assertTrue(look("/other.m3u8").let { it.lengthMs == 7504L && it.fileId != hls.fileId }, "as long, but another file")
            assertEquals(StreamInfo(), look("/live.m3u8"))

            ranges = false // a server that always sends the whole file
            assertEquals(7_200_000, look("/front.mp4").lengthMs)
            assertEquals(StreamInfo(), look("/back.mp4"))
        } finally { site.stop(0) }
    }
}
