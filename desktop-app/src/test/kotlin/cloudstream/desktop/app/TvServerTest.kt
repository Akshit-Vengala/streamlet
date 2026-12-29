package cloudstream.desktop.app

import cloudstream.desktop.app.domain.EpisodeItem
import cloudstream.desktop.app.domain.HomePage
import cloudstream.desktop.app.domain.HomeRow
import cloudstream.desktop.app.domain.MainPageSection
import cloudstream.desktop.app.domain.MediaCard
import cloudstream.desktop.app.domain.MediaDetails
import cloudstream.desktop.app.domain.Provider
import cloudstream.desktop.app.domain.ProviderCatalog
import cloudstream.desktop.app.domain.SourceLink
import cloudstream.desktop.app.domain.SubtitleItem
import cloudstream.desktop.app.tv.TvMedia
import cloudstream.desktop.app.tv.TvServer
import cloudstream.desktop.app.tv.audioRank
import cloudstream.desktop.app.tv.isLanguage
import cloudstream.desktop.app.tv.mergeSame
import cloudstream.desktop.app.tv.nextIndex
import cloudstream.desktop.app.tv.playIndex
import cloudstream.desktop.app.tv.sameEpisode
import cloudstream.desktop.app.tv.sameTitle
import cloudstream.desktop.app.tv.unclear
import cloudstream.desktop.contracts.ResumePoint
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sun.net.httpserver.HttpServer
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TvServerTest {
    private val segment = ByteArray(5000) { it.toByte() }

    /** A video site: /good needs its Referer, /dead is gone, /page answers with a web page, /plain.mp4 is a file with ranges. */
    private val site = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { ex ->
            val referer = ex.requestHeaders.getFirst("Referer")
            val range = ex.requestHeaders.getFirst("Range")
            val (code, type, body) = when (ex.requestURI.path) {
                "/good/master.m3u8" -> Triple(200, "text/plain", "#EXTM3U\n#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\",URI=\"audio.m3u8\"\n#EXT-X-STREAM-INF:BANDWIDTH=1\nv/index.m3u8\n".toByteArray())
                "/good/v/index.m3u8" -> Triple(200, "text/plain", "#EXTM3U\n#EXTINF:4,\n../seg1.png?t=1\n#EXT-X-ENDLIST\n".toByteArray())
                "/good/seg1.png" -> Triple(200, "image/png", segment)
                "/page" -> Triple(200, "text/html", "<html>Gone</html>".toByteArray())
                "/plain.mp4" -> if (range == "bytes=10-19") Triple(206, "video/mp4", segment.copyOfRange(10, 20)) else Triple(200, "video/mp4", segment)
                "/en.ass" -> Triple(200, "text/plain", "[Events]\nFormat: Layer, Start, End, Text\nDialogue: 0,0:00:01.50,0:00:02.00,{\\i1}Hello, you\n".toByteArray())
                else -> Triple(404, "text/plain", "no".toByteArray())
            }.let { if (ex.requestURI.path.startsWith("/good") && referer != "https://site.example/") Triple(403, "text/plain", "no".toByteArray()) else it }
            ex.responseHeaders.set("Content-Type", type)
            if (code == 206) ex.responseHeaders.set("Content-Range", "bytes 10-19/5000")
            ex.sendResponseHeaders(code, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        start()
    }
    private val base = "http://127.0.0.1:${site.address.port}"

    private inner class TestProvider : Provider {
        override val name = "Test"; override val lang = "en"; override val types = setOf("TvSeries"); override val hasMainPage = true
        override val mainPageSections = listOf(MainPageSection("Trending", "t", false))
        override val searchTimeoutMs = 5000L; override val loadTimeoutMs = 5000L; override val linksTimeoutMs = 5000L
        private val card = MediaCard(name, "A Show", "show://1", "$base/poster.jpg")
        override suspend fun search(query: String, page: Int) = listOf(card).filter { it.name.contains(query, true) }
        override suspend fun mainPage(section: MainPageSection, page: Int) = HomePage(listOf(HomeRow(section.name, listOf(card), false)), false)
        override suspend fun load(url: String) = MediaDetails(name, "A Show", url, null, null, "Plot", 2024, emptyList(), 8.0, "TvSeries", null,
            listOf(ep(1), ep(2)), emptyList(), isMovie = false)
        override suspend fun loadLinks(data: String, onLink: (SourceLink) -> Unit, onSubtitle: (SubtitleItem) -> Unit): Boolean {
            fun link(n: String, path: String, q: Int, m3u8: Boolean) = onLink(SourceLink(n, n, base + path, "https://site.example/", q, emptyMap(), m3u8, false))
            link("Dead", "/dead.m3u8", 1080, true)
            link("Page", "/page", 1080, false)
            link("Good", "/good/master.m3u8", 720, true)
            link("Plain", "/plain.mp4", 480, false)
            onSubtitle(SubtitleItem("French", "$base/fr.srt", emptyMap()))
            onSubtitle(SubtitleItem("English", "$base/en.ass", emptyMap()))
            return true
        }
    }
    private fun ep(n: Int, group: String? = null, airDate: Long? = null) = EpisodeItem("e$n$group", null, 1, n, null, null, group, airDate)

    private val services = AppServices.fakes(catalog = object : ProviderCatalog { val l = listOf(TestProvider()); override fun providers() = l })
    private val host = "http://127.0.0.1:${TvServer(AppController(services), 0).start()}"
    private val http = HttpClient.newHttpClient()

    @AfterTest fun stop() { services.close(); site.stop(0) }

    private fun get(path: String, vararg headers: String): HttpResponse<ByteArray> =
        http.send(HttpRequest.newBuilder(URI(host + path)).apply { if (headers.isNotEmpty()) headers(*headers) }.build(), HttpResponse.BodyHandlers.ofByteArray())
    private fun api(call: String, body: String? = null, host: String = this.host): JsonObject {
        val b = HttpRequest.newBuilder(URI("$host/api/$call")).header("X-Streamlet", "1")
        if (body != null) b.POST(HttpRequest.BodyPublishers.ofString(body))
        return JsonParser.parseString(http.send(b.build(), HttpResponse.BodyHandlers.ofString()).body()).asJsonObject
    }
    private fun waitFor(what: () -> JsonObject, done: (JsonObject) -> Boolean): JsonObject {
        repeat(100) { what().let { if (done(it)) return it }; Thread.sleep(100) }
        error("Timed out: ${what()}")
    }
    private fun playing(id: String, host: String = this.host) = waitFor({ api("session?id=$id", host = host) }) { it.has("stream") }.getAsJsonObject("stream")

    @Test fun `press play, get a source that works, and the next one when it fails`() {
        val home = waitFor({ api("home") }) { !it.get("loading").asBoolean }
        val card = home.getAsJsonArray("rows")[0].asJsonObject.getAsJsonArray("items")[0]
        val found = waitFor({ api("search?q=a%20show") }) { !it.get("loading").asBoolean }
        assertEquals(card, found.getAsJsonArray("rows")[0].asJsonObject.getAsJsonArray("items")[0])
        val title = api("title", """{"card":$card}""")
        assertEquals(0, title.get("play").asInt)

        // Twice: a TV app that was killed never said it stopped, and the same episode must still start.
        api("play", """{"card":$card,"episode":0}""")
        val session = api("play", """{"card":$card,"episode":0}""")
        val id = session.get("id").asString
        assertEquals(1, session.get("next").asInt)
        val first = playing(id)
        assertEquals("hls", first.get("type").asString, "the dead source and the web page were passed over")

        // Playlist -> variant -> segment, all through the host, with the Referer the site insists on.
        fun addresses(b: ByteArray) = String(b).lines().filter { it.isNotBlank() && !it.startsWith("#") }
        val master = get(first.get("url").asString).body()
        assertTrue("URI=\"/media/" in String(master) && base !in String(master))
        val seg = get(addresses(get(addresses(master)[0]).body())[0])
        assertContentEquals(segment, seg.body())
        assertEquals("application/octet-stream", seg.headers().firstValue("content-type").get(), "not a picture")

        // The preferred language first, whatever its format, as SRT.
        val sub = first.getAsJsonArray("subtitles")[0].asJsonObject
        assertEquals("en", sub.get("lang").asString)
        assertEquals("1\n00:00:01,500 --> 00:00:02,000\nHello, you\n", String(get(sub.get("url").asString).body()))

        // It played, then broke: reopened where it was. The viewer wants another one: the next source, same position.
        api("progress", """{"id":"$id","position":60000,"duration":1200000}""")
        api("failed", """{"id":"$id","stream":"${first.get("id").asString}","why":"test"}""")
        val again = playing(id)
        assertEquals("hls", again.get("type").asString)
        assertNotEquals(first.get("id"), again.get("id"))
        api("failed", """{"id":"$id","stream":"${first.get("id").asString}","why":"late report about the old one"}""")
        assertEquals(again.get("id"), playing(id).get("id"))
        api("failed", """{"id":"$id","stream":"${again.get("id").asString}","another":true}""")
        val other = playing(id)
        assertEquals("file", other.get("type").asString)
        assertEquals(60000, other.get("start").asLong)
        val part = get(other.get("url").asString, "Range", "bytes=10-19")
        assertEquals(206, part.statusCode())
        assertEquals("bytes 10-19/5000", part.headers().firstValue("content-range").get())
        assertContentEquals(segment.copyOfRange(10, 20), part.body())

        api("failed", """{"id":"$id","stream":"${other.get("id").asString}","why":"test"}""")
        assertTrue(waitFor({ api("session?id=$id") }) { it.get("gaveUp").asBoolean }.get("message").asString.startsWith("None of the 4"))
        api("progress", """{"id":"$id","position":1190000,"duration":1200000,"stop":true}""")
        assertTrue(api("session?id=$id").has("error"))
        // Watched to the end: Play goes on with episode 2, and the show is under Continue watching.
        assertEquals(1, api("title", """{"card":$card}""").get("play").asInt)
        fun firstRow() = api("home").getAsJsonArray("rows")[0].asJsonObject.get("title").asString
        assertEquals("Continue watching", firstRow())
        assertTrue(api("forget", "{}").has("error"), "nothing named, nothing removed")
        api("forget", """{"card":{"provider":"other","url":"other"}}""")
        assertEquals("Continue watching", firstRow())
        api("forget", """{"card":$card}""")
        assertNotEquals("Continue watching", firstRow())
        assertEquals(1, api("title", """{"card":$card}""").get("play").asInt, "the place in the show is kept")
    }

    /** [year] and [ids] tell which "A Show" it is; [links]: path of its only source; [opens]: load() works. */
    private inner class Site(override val name: String, val year: Int, val ids: Map<String, String> = emptyMap(), val links: String = "/dead.m3u8",
        val opens: Boolean = true, val home: Boolean = false, val title: String = "A Show") : Provider {
        override val lang = "en"; override val types = setOf("TvSeries"); override val hasMainPage = true
        override val mainPageSections = listOf(MainPageSection("From $name", "t", false))
        override val searchTimeoutMs = 5000L; override val loadTimeoutMs = 5000L; override val linksTimeoutMs = 5000L
        var asked = 0
        private val card = MediaCard(name, title, "$name://1", null, "TvSeries")
        override suspend fun search(query: String, page: Int) = listOf(card)
        override suspend fun mainPage(section: MainPageSection, page: Int) = if (home) HomePage(listOf(HomeRow(section.name, listOf(card), false)), false) else error("down")
        override suspend fun load(url: String) = if (!opens) error("down") else MediaDetails(name, title, url, null, null, "Plot", year, emptyList(), 8.0, "TvSeries", null,
            listOf(ep(1), ep(2)).map { it.copy(data = "$name ${it.data}") }, emptyList(), isMovie = false, syncIds = ids)
        override suspend fun loadLinks(data: String, onLink: (SourceLink) -> Unit, onSubtitle: (SubtitleItem) -> Unit): Boolean {
            asked++
            onLink(SourceLink(name, name, base + links, "https://site.example/", 720, emptyMap(), links.endsWith("m3u8"), false))
            return true
        }
    }

    @Test fun `another extension steps in for the home screen, a title and its sources`() {
        val main = Site("Main", 2024, mapOf("imdb" to "tt1", "tmdb" to "7"))
        val remake = Site("Remake", 1999, links = "/plain.mp4")
        val shut = Site("Shut", 2024, opens = false)
        val good = Site("Zgood", 2023, mapOf("tmdb" to "7"), links = "/good/master.m3u8", home = true)
        val s = AppServices.fakes(catalog = object : ProviderCatalog { override fun providers() = listOf(main, remake, shut, good) })
        s.settings.setHomeProvider("Main")
        val host = "http://127.0.0.1:${TvServer(AppController(s), 0).start()}"
        try {
            val home = waitFor({ api("home", host = host) }) { !it.get("loading").asBoolean }
            assertEquals("From Zgood", home.getAsJsonArray("rows")[0].asJsonObject.get("title").asString)

            val found = waitFor({ api("search?q=a%20show", host = host) }) { !it.get("loading").asBoolean }.getAsJsonArray("rows")
            val cards = found.single().asJsonObject.also { assertEquals("Shows", it.get("title").asString) }.getAsJsonArray("items")
            assertEquals(listOf("Main"), cards.map { it.asJsonObject.get("provider").asString }, "one card, the home extension's")

            val id = api("play", """{"card":${cards[0]},"episode":1}""", host).get("id").asString
            assertEquals("hls", playing(id, host).get("type").asString)
            assertEquals(listOf(1, 0, 0, 1), listOf(main, remake, shut, good).map { it.asked }, "never the other show of that name")
            api("progress", """{"id":"$id","position":60000,"duration":1200000,"stop":true}""", host)
            val seen = api("home", host = host).getAsJsonArray("rows")[0].asJsonObject.getAsJsonArray("items")[0].asJsonObject
            assertEquals("Main", seen.get("provider").asString)
            assertEquals(1, api("title", """{"card":$seen}""", host).get("play").asInt, "the place is the title's, wherever the video came from")

            val opened = api("title", """{"card":{"provider":"Shut","name":"A Show","url":"Shut://1"}}""", host)
            assertEquals("Main", opened.getAsJsonObject("card").get("provider").asString)
            assertTrue(api("title", """{"card":{"provider":"Shut","name":"Unknown","url":"Shut://2"}}""", host).has("error"))
        } finally { s.close() }
    }

    @Test fun `the same title is found again, and only that one`() {
        fun card(p: String, name: String, type: String? = "Movie", year: Int? = null, url: String = "$p/$name/$type/$year") = MediaCard(p, name, url, null, type, year = year)
        fun merged(q: String, vararg r: List<MediaCard>) = mergeSame(r.toList(), q).map { g -> g.joinToString("+") { it.provider } + " " + g[0].name }
        assertEquals(listOf("A+B+C Amélie & Co", "A Amélie & Co: Part 2", "B Other"), merged("amelie and co",
            listOf(card("A", "Amélie & Co: Part 2"), card("A", "Amélie & Co")), listOf(card("B", "Other"), card("B", "Amelie and Co (2001)")), listOf(card("C", "AMELIE AND CO", "Anime", 2001))))
        assertEquals(listOf("A X", "B X"), merged("x", listOf(card("A", "X")), listOf(card("B", "X", "TvSeries"))), "a film and a series")
        assertEquals(listOf("A X", "B X"), merged("x", listOf(card("A", "X", year = 1998)), listOf(card("B", "X", year = 2014))))
        assertEquals(listOf("A+B X", "C X", "A X"), merged("x", listOf(card("A", "X", url = "1"), card("A", "X", url = "2")), listOf(card("B", "X", url = "1")), listOf(card("C", "X", url = "9"))))
        assertEquals(listOf("A 君の名は。", "A 聲の形"), merged("君の名は", listOf(card("A", "聲の形"), card("A", "君の名は。"))))

        fun details(name: String, year: Int?, vararg ids: Pair<String, String>, movie: Boolean = true, eps: List<EpisodeItem> = emptyList()) =
            MediaDetails("P", name, "u", null, null, null, year, emptyList(), null, if (movie) "Movie" else "TvSeries", null, eps, emptyList(), movie, mapOf(*ids))
        assertTrue(sameTitle(details("X", 2000, "imdb" to "1", "tmdb" to "5"), details("Y", 2001, "tmdb" to "5")))
        assertFalse(sameTitle(details("X", 2000, "imdb" to "1"), details("X", 2000, "imdb" to "2")))
        assertTrue(sameTitle(details("X", 2000, "imdb" to "1"), details("x!", 2000, "tmdb" to "2")))
        assertFalse(sameTitle(details("X", null), details("X", null)) || sameTitle(details("X", 2000), details("X", 2001)))
        assertFalse(sameTitle(details("X", 2000, "tmdb" to "5"), details("X", 2000, "tmdb" to "5", movie = false)))

        fun show(vararg e: EpisodeItem) = details("S", 2000, movie = false, eps = e.toList())
        val e1 = ep(1).copy(data = "wanted"); val s2 = ep(1).copy(season = 2)
        assertEquals(e1, sameEpisode(show(ep(1), ep(2)), ep(1), show(s2, ep(2), e1)))
        assertEquals("wanted", sameEpisode(show(ep(1)), ep(1), show(e1.copy(season = null)))?.data)
        assertNull(sameEpisode(show(s2), s2, show(ep(1), ep(2))))
        assertNull(sameEpisode(show(ep(1, "Dubbed")), ep(1, "Dubbed"), show(ep(1, "Subbed"))))
        assertNull(sameEpisode(show(ep(1), ep(2), ep(3)), ep(1), show(ep(1), ep(2))), "a season cut in another way")
        val day = 24 * 3_600_000L; val t = 1_000_000_000_000
        val weekly = (0..3).map { ep(it + 1, airDate = t + it * 7 * day) }.toTypedArray(); val atOnce = (1..4).map { ep(it, airDate = t) }.toTypedArray()
        val behind = weekly.take(3).map { it.copy(airDate = it.airDate!! + day) }.toTypedArray()
        assertEquals(weekly[1], sameEpisode(show(*behind), behind[1], show(*weekly)), "one behind in a running season, another time zone")
        assertNull(sameEpisode(show(*weekly), weekly[1], show(*weekly.map { it.copy(airDate = it.airDate!! + 7 * day) }.toTypedArray())))
        assertNull(sameEpisode(show(*atOnce.copyOf(3).requireNoNulls()), atOnce[1], show(*atOnce)), "all on one day: the day proves nothing")
        // Two of one name at A: details tell which one B's is.
        val a1 = card("A", "X", url = "1"); val a2 = card("A", "X", url = "2"); val b = card("B", "X", url = "9")
        assertEquals(listOf(a1, a2), unclear(listOf(listOf(a1, a2, card("A", "Y"))), "x"))
        assertEquals(listOf(listOf(a1), listOf(a2, b)), mergeSame(listOf(listOf(a1, a2), listOf(b)), "x",
            mapOf(a1 to details("X", 1998), a2 to details("X", 2014, "tmdb" to "3"), b to details("X", 2014, "imdb" to "4"))))
    }

    @Test fun `only what the host handed out is fetched, and setup needs the code`() {
        assertEquals(403, get("/api/home").statusCode(), "a web page in a browser cannot send the header")
        assertEquals(401, get("/setup").statusCode())
        assertEquals(401, get("/setup", "X-Setup-Code", "wrong").statusCode())
        assertEquals(200, get("/setup", "X-Setup-Code", java.io.File(services.rootDir, "tv-setup-code.txt").readText()).statusCode())
        val media = TvMedia { error("no network") }
        val (_, prefix, sig, encoded) = media.path("media", "http://a/b").split('/')
        assertEquals("http://a/b", media.url(prefix, sig, encoded))
        assertNull(media.url("img", sig, encoded))
        assertNull(media.url(prefix, sig, media.path("media", "http://localhost/").substringAfterLast('/')))

        assertTrue(listOf("192.168.0.9", "10.1.2.3", "100.100.1.1", "127.0.0.1", "::1", "fd00::1").all { TvServer.isLocal(InetAddress.getByName(it)) })
        assertFalse(listOf("8.8.8.8", "100.128.0.1", "2001:db8::1").any { TvServer.isLocal(InetAddress.getByName(it)) })
        assertTrue(listOf("192.168.0.9:8484", "ubuntu:8484", "ubuntu.local", "[::1]:8484").all(TvServer::isLocalName))
        assertFalse(listOf("evil.example:8484", null).any(TvServer::isLocalName))
    }

    @Test fun `play picks up where the viewer left off, in the same dub or sub`() {
        val eps = listOf(ep(1, "Subbed"), ep(2, "Subbed"), ep(1, "Dubbed"), ep(2, "Dubbed"), ep(3, "Dubbed", airDate = Long.MAX_VALUE))
        fun at(i: Int, pos: Long, updated: Long) = eps[i].data to ResumePoint("", pos, 1_000_000, updated)
        assertEquals(0, playIndex(eps, emptyMap(), ""))
        assertEquals(2, playIndex(eps, emptyMap(), "English"))
        assertEquals(2, playIndex(eps, mapOf(at(1, 5000, 10), at(2, 5000, 20)), ""))
        assertEquals(3, playIndex(eps, mapOf(at(2, 1_000_000, 20)), ""))
        assertEquals(3, playIndex(eps, mapOf(at(3, 1_000_000, 20)), ""), "the next one is not out yet")
        assertNull(nextIndex(eps, 1), "no jump from subbed to dubbed")
        assertNull(playIndex(emptyList(), emptyMap(), ""))
    }

    @Test fun `languages and playlists`() {
        assertEquals(listOf(0, 1, 2, 0), listOf("S1 [Hindi]", "S1", "S1 Tamil", "S1 Multi Audio").map { audioRank(it, "Hindi") })
        assertEquals(0, audioRank("S1 Tamil", ""))
        assertTrue(isLanguage("English (SDH)", "English") && isLanguage("en", "English") && isLanguage("eng", "English"))
        assertFalse(isLanguage("French", "English") || isLanguage("English", ""))
        val out = TvMedia.rewritePlaylist("#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"/k\"\n#EXT-X-KEY:METHOD=X,URI=\"data:x\"\n\nhttps://cdn/a.ts\nb.ts",
            "https://h/x/i.m3u8".toHttpUrl()) { "<$it>" }
        assertEquals("#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"<https://h/k>\"\n#EXT-X-KEY:METHOD=X,URI=\"data:x\"\n\n<https://cdn/a.ts>\n<https://h/x/b.ts>", out)
    }
}
