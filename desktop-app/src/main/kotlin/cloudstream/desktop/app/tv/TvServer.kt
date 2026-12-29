package cloudstream.desktop.app.tv

import cloudstream.desktop.app.AppController
import cloudstream.desktop.app.AppLog
import cloudstream.desktop.app.domain.EpisodeItem
import cloudstream.desktop.app.domain.MediaCard
import cloudstream.desktop.app.domain.MediaDetails
import cloudstream.desktop.app.domain.Outcome
import cloudstream.desktop.app.domain.Provider
import cloudstream.desktop.app.domain.guarded
import cloudstream.desktop.app.sync.i
import cloudstream.desktop.app.sync.o
import cloudstream.desktop.app.sync.s
import cloudstream.desktop.app.ui.SubtitleCueLoader
import cloudstream.desktop.app.vm.DetailsLoad
import cloudstream.desktop.app.vm.DetailsViewModel
import cloudstream.desktop.app.vm.HomeState
import cloudstream.desktop.app.vm.HomeViewModel
import cloudstream.desktop.app.vm.ProviderResult
import cloudstream.desktop.app.vm.SearchViewModel
import cloudstream.desktop.app.vm.titleId
import cloudstream.desktop.app.vm.toCard
import cloudstream.desktop.contracts.LoadResult
import cloudstream.desktop.contracts.SubtitleSource
import cloudstream.desktop.contracts.WatchStatus
import cloudstream.desktop.player.MpvOptions
import cloudstream.desktop.webview.DohProvider
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * `--serve [port]`: Streamlet without a window, for TVs on the home network. The TV app (tv-client/) shows what this
 * answers and plays what it is told to; extensions, source choice, subtitles and progress all stay here.
 *
 *  /api/...    the TV app (needs the X-Streamlet header, so a web page open in someone's browser cannot call it)
 *  /media /sub /img   video, subtitles and posters, by signed / unguessable address
 *  /  /setup/...      the setup page; everything it does needs the setup code, since installing an extension runs its code
 */
class TvServer(private val c: AppController, private val port: Int) {
    private class ApiError(val code: Int, message: String) : Exception(message)
    /** Reused for [KEEP_MS]; then asked for again, or a host that runs for weeks would never see a new episode. */
    private class Kept<T>(val value: T, val at: Long = System.currentTimeMillis()) { val old get() = System.currentTimeMillis() - at > KEEP_MS }
    /** What one TV (by address) has open. */
    private class Tv {
        val titles = object : LinkedHashMap<String, Kept<DetailsViewModel>>(16, 0.75f, true) {
            override fun removeEldestEntry(e: MutableMap.MutableEntry<String, Kept<DetailsViewModel>>) = size > 8
        }
        var search: Kept<TitleSearch>? = null
        @Volatile var session: TvSession? = null
    }
    /** [provider]'s rows; another one than the [wanted] one while that doesn't load. */
    private class Home(val provider: String?, val rows: List<Pair<String, List<MediaCard>>>, val wanted: String?, val loading: Boolean)

    private val log = AppLog.get("tv")
    private val gson = Gson()
    private val services get() = c.services
    private val media = TvMedia { com.lagradost.cloudstream3.app.baseClient }
    private val tvs = ConcurrentHashMap<String, Tv>()
    @Volatile private var home = Home(null, emptyList(), null, loading = true)

    private val setupCode: String = File(services.rootDir, "tv-setup-code.txt").let { f ->
        f.takeIf { it.isFile }?.readText()?.trim()?.takeIf { it.length >= 10 } ?: randomId().take(12).also {
            f.parentFile.mkdirs(); f.writeText(it)
            f.setReadable(false, false); f.setReadable(true, true)
        }
    }

    /** Starts answering; the port it listens on (the one asked for, or a free one for 0). */
    fun start(): Int {
        val http = HttpServer.create(InetSocketAddress(port), 0)
        http.executor = Executors.newFixedThreadPool(64) { r -> Thread(r, "tv-http").apply { isDaemon = true } }
        http.createContext("/") { ex -> ex.use { answer(it) } }
        http.start()
        val actual = http.address.port
        services.scope.launch { keepHomeFresh() }
        Thread({ runCatching { answerDiscovery(actual) }.onFailure { log.warning("TVs must type this host's address (discovery is off): $it") } }, "tv-discovery")
            .apply { isDaemon = true }.start()
        log.info("TV host ready on port $actual. Setup page: http://<this machine>:$actual/  Setup code: $setupCode")
        return actual
    }

    // ---- requests

    private fun answer(ex: HttpExchange) {
        try {
            if (!isLocal(ex.remoteAddress.address) || !isLocalName(ex.requestHeaders.getFirst("Host"))) throw ApiError(403, "Home network only")
            val p = ex.requestURI.path.trim('/').split('/')
            when (p[0]) {
                "" -> ex.send(200, "text/html; charset=utf-8", javaClass.getResourceAsStream("/tv/setup.html")!!.readBytes())
                "img" -> picture(ex, p)
                "media" -> video(ex, p)
                "sub" -> subtitle(ex, p)
                "api" -> {
                    if (ex.requestHeaders.getFirst("X-Streamlet") == null) throw ApiError(403, "Not the TV app")
                    ex.json(200, api(ex, p.getOrNull(1)))
                }
                "setup" -> {
                    val code = ex.requestHeaders.getFirst("X-Setup-Code").orEmpty()
                    if (!MessageDigest.isEqual(code.toByteArray(), setupCode.toByteArray())) throw ApiError(401, "Wrong setup code")
                    if (ex.requestMethod == "POST") setup(ex.body())
                    ex.json(200, setupState())
                }
                else -> throw ApiError(404, "Not found")
            }
        } catch (e: ApiError) {
            ex.json(e.code, mapOf("error" to e.message))
        } catch (e: IOException) {
            // The TV hung up (seek, back), or a source's server did: the player asks again or reports it.
            runCatching { ex.sendResponseHeaders(502, -1) }
        } catch (t: Throwable) {
            log.log(java.util.logging.Level.WARNING, "TV request ${ex.requestURI.path} failed", t)
            runCatching { ex.json(500, mapOf("error" to (t.message ?: t::class.simpleName))) }
        }
    }

    private fun HttpExchange.json(code: Int, body: Any) = send(code, "application/json; charset=utf-8", gson.toJson(body).toByteArray())
    private fun HttpExchange.body(): JsonObject =
        runCatching { JsonParser.parseString(String(requestBody.readNBytes(1_000_000))).asJsonObject }.getOrElse { throw ApiError(400, "Bad request") }
    private fun HttpExchange.query(name: String): String? = requestURI.rawQuery?.split('&')?.firstOrNull { it.startsWith("$name=") }
        ?.substringAfter('=')?.let { java.net.URLDecoder.decode(it, Charsets.UTF_8) }

    private fun api(ex: HttpExchange, call: String?): Any = runBlocking {
        val tv = tvs.getOrPut(ex.remoteAddress.address.hostAddress) { Tv() }
        when (call) {
            "home" -> homeJson()
            "search" -> searchJson(tv, ex.query("q")?.trim().orEmpty())
            "title" -> titleJson(openTitle(tv, ex.body()))
            "list" -> {
                val b = ex.body()
                val vm = titleOf(tv, b)
                vm.setStatus(if (b.get("on")?.asBoolean == true) WatchStatus.PlanToWatch else null)
                titleJson(vm)
            }
            // Off Continue watching: one title, or everything. Where the viewer was in each video stays.
            "forget" -> {
                val b = ex.body()
                val all = b.get("all")?.asBoolean == true
                val card = b.o("card")
                val id = titleId(card.s("provider").orEmpty(), card.s("url") ?: if (all) "" else throw ApiError(400, "No title given"))
                services.library.history().filter { all || it.id == id }.forEach { services.library.removeHistory(it.id) }
                mapOf("ok" to true)
            }
            "play" -> {
                val b = ex.body()
                val vm = titleOf(tv, b)
                val d = details(vm)
                // The old one first: closing it stops the title's source lookup, which would be the new one's when it is the same episode.
                sessionJson(synchronized(tv) {
                    tv.session?.close(); tv.session = null
                    play(vm, d, b.i("episode") ?: -1).also { tv.session = it }
                })
            }
            "session" -> sessionJson(session(tv, ex.query("id")))
            "failed" -> {
                val b = ex.body()
                val s = session(tv, b.s("id"))
                s.failed(b.s("stream").orEmpty(), b.s("why").orEmpty(), another = b.get("another")?.asBoolean == true)
                sessionJson(s)
            }
            "progress" -> {
                val b = ex.body()
                val s = session(tv, b.s("id"))
                s.progress(b.get("position")?.asLong ?: 0, b.get("duration")?.asLong ?: 0)
                if (b.get("stop")?.asBoolean == true) synchronized(tv) { s.close(); if (tv.session === s) tv.session = null }
                mapOf("ok" to true)
            }
            else -> throw ApiError(404, "Not found")
        }
    }

    // ---- titles and playback

    private fun session(tv: Tv, id: String?) = tv.session?.takeIf { it.id == id } ?: throw ApiError(410, "This video was closed")

    private fun cardOf(body: JsonObject): MediaCard {
        val card = body.o("card")
        return MediaCard(card.s("provider") ?: throw ApiError(400, "No title given"), card.s("name").orEmpty(), card.s("url") ?: throw ApiError(400, "No title given"), null)
    }

    private fun newTitle(card: MediaCard) = DetailsViewModel(services.scope, { c.providerByName(card.provider) }, services.library, services.settings, card)

    /** [refresh]: load an [Kept.old] one again. Not for Play: the episode number the TV sends belongs to the list it was shown. */
    private fun kept(tv: Tv, card: MediaCard, refresh: Boolean = false): DetailsViewModel = synchronized(tv) {
        val id = titleId(card.provider, card.url)
        if (refresh && tv.titles[id]?.old == true) tv.titles.remove(id)
        tv.titles.getOrPut(id) { Kept(newTitle(card)) }.value
    }

    private suspend fun titleOf(tv: Tv, body: JsonObject): DetailsViewModel = kept(tv, cardOf(body)).also { details(it) }

    /** The title of a card, from another extension when the card's own one can't open it. */
    private suspend fun openTitle(tv: Tv, body: JsonObject): DetailsViewModel {
        val card = cardOf(body)
        val vm = kept(tv, card, refresh = true)
        if (opens(vm)) return vm
        val search = TitleSearch(card.name)
        search.finish()
        val found = search.titles()
        // Its extension may not even search any more: then the only title of this name.
        val same = found.firstOrNull { g -> g.any { it.provider == card.provider && it.url == card.url } }
            ?: found.filter { titleKey(it[0].name) == titleKey(card.name) }.singleOrNull()
        for (other in same.orEmpty().filter { it.provider != card.provider }) {
            val o = kept(tv, other)
            if (opens(o)) return o.also { log.info("${card.provider} can't open \"${card.name}\"; taking it from ${other.provider}") }
        }
        vm.state.first { it.load != DetailsLoad.Loading } // slow after all
        details(vm)
        return vm
    }

    private suspend fun opens(vm: DetailsViewModel) = withTimeoutOrNull(TITLE_WAIT_MS) {
        try { details(vm); true } catch (_: ApiError) { false }
    } ?: false

    /** A search in every extension whose results are titles, not one card per extension. */
    private inner class TitleSearch(val query: String) {
        private val vm = SearchViewModel(services.scope, { c.providers() }, ::searched).also { it.search(query) }
        private val details = ConcurrentHashMap<MediaCard, MediaDetails>()
        private fun found() = vm.state.value.results.map { it.items }
        /** Looks closer at titles that share the name searched for ("Godzilla"), so that each is listed once. */
        private val sorting = services.scope.launch {
            withTimeoutOrNull(5_000) { vm.state.first { !it.running } }
            for (card in unclear(found(), query).take(MAX_UNCLEAR)) launch {
                val t = newTitle(card)
                if (opens(t)) details[card] = details(t)
            }
        }
        val running get() = vm.state.value.running || sorting.isActive
        fun waitsFor(provider: String?) = vm.state.value.results.any { it.provider == provider && it.status == ProviderResult.Status.Loading }
        fun titles() = mergeSame(found(), query, details)
        suspend fun finish() { withTimeoutOrNull(TITLE_WAIT_MS) { vm.state.first { !it.running }; sorting.join() }; cancel() }
        fun cancel() { vm.cancel(); sorting.cancel() }
    }

    private fun searched(provider: String) = services.settings.isEnabled(provider) && services.settings.searchIncludes(provider)

    /** [ep] of [d] in the other extensions, as they are found. */
    private fun elsewhere(d: MediaDetails, ep: EpisodeItem): Flow<TvEpisode> = channelFlow {
        for (p in c.providers().filter { it.name != d.provider && searched(it.name) }) launch {
            val found = (guarded(TITLE_WAIT_MS) { p.search(d.name, 1) } as? Outcome.Ok)?.value.orEmpty()
            for (card in found.filter { titleKey(it.name) == titleKey(d.name) }.take(3)) { // remakes
                val vm = newTitle(card)
                if (!opens(vm)) continue
                val o = details(vm)
                val same = if (sameTitle(d, o)) sameEpisode(d, ep, o) else null
                if (same != null) { send(TvEpisode(vm, o, same)); break }
            }
        }
    }.take(MAX_ELSEWHERE)

    private suspend fun details(vm: DetailsViewModel): MediaDetails {
        if (vm.state.value.load !is DetailsLoad.Loaded) vm.load().join()
        return when (val l = vm.state.value.load) {
            is DetailsLoad.Loaded -> l.details
            is DetailsLoad.Failed -> throw ApiError(502, l.message)
            DetailsLoad.Loading -> throw ApiError(503, "Still loading")
        }
    }

    private fun play(vm: DetailsViewModel, d: MediaDetails, index: Int): TvSession {
        val ep = d.episodes.getOrNull(index) ?: throw ApiError(404, "No such episode")
        vm.refreshProgress()
        vm.recordHistory(services.history::record, ep)
        return TvSession(vm, d, index, services.settings, services.scope,
            probe = { src, isDash -> runInterruptible { media.probe(src, isDash) } },
            onlineSubtitle = { onlineSubtitle(d, ep) }, elsewhere = elsewhere(d, ep))
    }

    /** Asked only for sources without a subtitle in the preferred language; services that need an account are left out. */
    private suspend fun onlineSubtitle(d: MediaDetails, ep: EpisodeItem): SubtitleSource? {
        val lang = services.settings.subtitleLang.value.ifBlank { return null }
        val sync = services.sync
        val q = sync.subtitleQuery(d, d.name, ep, lang)
        for (s in sync.subtitles) {
            if ((s.loginKind != null) && s.loggedInAs == null) continue
            val file = runCatching { s.search(q).minByOrNull { it.hearingImpaired }?.let { s.download(it, File(services.rootDir, "subtitles")) } }.getOrNull()
            if (file != null) return SubtitleSource(file.absolutePath, "$lang (${s.name})", emptyMap())
        }
        return null
    }

    private fun picture(ex: HttpExchange, p: List<String>) {
        val width = p.getOrNull(1)?.toIntOrNull()?.takeIf { it in PICTURE_WIDTHS }
        val url = if (width != null && p.size == 4) media.url("img/$width", p[2], p[3]) else null
        val jpeg = url?.let { media.picture(it, width!!) } ?: throw ApiError(404, "No picture")
        ex.responseHeaders.set("Cache-Control", "max-age=604800")
        ex.send(200, "image/jpeg", jpeg)
    }

    private fun stream(id: String?) = tvs.values.firstNotNullOfOrNull { tv -> tv.session?.stream?.takeIf { it.id == id } } ?: throw ApiError(410, "This video was closed")

    private fun video(ex: HttpExchange, p: List<String>) {
        val stream = stream(p.getOrNull(1))
        val url = (if (p.size == 4) media.url("media/${stream.id}", p[2], p[3]) else null) ?: throw ApiError(404, "Not found")
        media.proxy(ex, url, stream.source) { media.path("media/${stream.id}", it) }
    }

    private fun subtitle(ex: HttpExchange, p: List<String>) {
        val sub = p.getOrNull(2)?.toIntOrNull()?.let { stream(p[1]).source.subtitles.getOrNull(it) } ?: throw ApiError(404, "Not found")
        fun load() = SubtitleCueLoader.load(sub.url, sub.headers)
        // Subtitle sites drop requests now and then. One that stays unreadable is an empty one: it must not stop the video.
        ex.send(200, "application/x-subrip; charset=utf-8", TvMedia.toSrt(load() ?: load().orEmpty()).toByteArray())
    }

    // ---- what the TV shows

    private fun picturePath(url: String?, width: Int) = url?.takeIf { it.startsWith("http", true) }?.let { media.path("img/$width", it) }
    private fun json(m: MediaCard) = mapOf("provider" to m.provider, "name" to m.name, "url" to m.url, "poster" to picturePath(m.posterUrl, PICTURE_WIDTHS[0]))
    private fun rowsJson(rows: List<Pair<String, List<MediaCard>>>) =
        rows.filter { it.second.isNotEmpty() }.map { (title, cards) -> mapOf("title" to title, "items" to cards.take(MAX_ROW).map(::json)) }

    private fun homeJson(): Any {
        val h = home
        val mine = listOf(
            "Continue watching" to services.library.history().take(20).map { it.toCard() },
            "My list" to services.library.bookmarks().sortedByDescending { it.addedAt }.take(40).map { it.toCard() },
        )
        val hint = if (h.loading || h.rows.any { it.second.isNotEmpty() }) null
            else if (c.providers().isEmpty()) "No sources yet. Add some with the puzzle button at the top right, or open this host's address in a browser on your phone or PC."
            else "Nothing to show from ${h.provider ?: "your extensions"} right now. Try Search."
        return mapOf("loading" to h.loading, "message" to hint, "rows" to rowsJson(mine + h.rows))
    }

    private fun searchJson(tv: Tv, q: String): Any {
        if (q.isEmpty()) throw ApiError(400, "Nothing to search for")
        val search = synchronized(tv) {
            tv.search?.takeIf { it.value.query == q && !it.old } ?: Kept(TitleSearch(q)).also { tv.search?.value?.cancel(); tv.search = it }
        }
        val running = search.value.running // before the titles: false means they are final
        val titles = search.value.titles()
        val main = home.wanted
        // Its cards are the ones shown: a short wait, so that they don't replace others under the viewer's finger.
        val early = search.value.waitsFor(main) && System.currentTimeMillis() - search.at < 4_000
        return mapOf("loading" to running, "rows" to if (early) emptyList() else rowsJson(searchRows(titles, main)),
            "message" to if (running || titles.isNotEmpty()) null else "Nothing found for \"$q\"")
    }

    /** One card per title: the one the viewer has watched or listed (it knows the place), else the [main] extension's. */
    private fun searchRows(titles: List<List<MediaCard>>, main: String?): List<Pair<String, List<MediaCard>>> {
        val mine = (services.library.history().map { it.id } + services.library.bookmarks().map { it.id }).toSet()
        return titles.groupBy(::searchRow)
            .map { (row, inRow) ->
                row to inRow.map { same ->
                    val card = same.minWith(compareBy({ titleId(it.provider, it.url) !in mine }, { it.provider != main }))
                    card.copy(posterUrl = card.posterUrl ?: same.firstNotNullOfOrNull { it.posterUrl })
                }
            }
    }

    private suspend fun titleJson(vm: DetailsViewModel): Any {
        val d = details(vm)
        vm.refreshProgress(); vm.syncStatus()
        val state = vm.state.value
        return mapOf(
            "card" to json(vm.card.copy(name = d.name, posterUrl = d.posterUrl)),
            "backdrop" to picturePath(d.backdropUrl ?: d.posterUrl, PICTURE_WIDTHS[1]),
            "plot" to d.plot, "movie" to d.isMovie, "inList" to state.bookmarked,
            "facts" to listOfNotNull(d.year?.toString(), d.durationMin?.let { "$it min" }, d.score?.let { "★ %.1f".format(java.util.Locale.ROOT, it) },
                d.tags.take(3).joinToString(", ").ifBlank { null }).joinToString("  •  "),
            "play" to playIndex(d.episodes, state.progress, services.settings.audioLang.value),
            "episodes" to d.episodes.map { e ->
                val p = state.progress[e.data]
                mapOf("label" to e.label, "season" to e.season, "group" to e.group, "upcoming" to e.upcoming(), "watched" to (p?.watched == true),
                    "percent" to p?.takeIf { !it.watched && it.durationMs > 0 }?.let { it.positionMs * 100 / it.durationMs })
            },
        )
    }

    private fun sessionJson(s: TvSession): Any {
        val subLang = services.settings.subtitleLang.value
        fun code(lang: String) = lang.ifBlank { null }?.let { MpvOptions.langCodes(it).first() }
        return mapOf(
            "id" to s.id, "message" to s.message, "gaveUp" to s.gaveUp, "next" to s.next, "line" to s.episode.label,
            "audio" to code(services.settings.audioLang.value), "text" to code(subLang),
            "stream" to s.stream?.let { st ->
                mapOf(
                    "id" to st.id, "type" to st.type, "start" to st.startMs,
                    // shortcut: DASH goes straight from the TV to the source's server; proxy it when one needs the host's DNS.
                    "url" to if (st.type == "dash") st.source.url else media.path("media/${st.id}", st.source.url),
                    "headers" to if (st.type == "dash") mapOf("User-Agent" to MpvOptions.DEFAULT_UA) + TvMedia.headersOf(st.source) else null,
                    "subtitles" to st.source.subtitles.mapIndexed { i, sub ->
                        mapOf("url" to "/sub/${st.id}/$i", "label" to sub.lang, "lang" to if (isLanguage(sub.lang, subLang)) code(subLang) else null)
                    },
                )
            },
        )
    }

    /** Home is loaded ahead of time, so a TV that is switched on shows it at once. */
    private suspend fun keepHomeFresh() = combine(services.catalogRevision, services.settings.homeProvider, services.settings.disabledProviders) { _, p, _ -> p }
        .collectLatest { preferred ->
            while (true) {
                val list = c.providers().filter { it.hasMainPage && services.settings.isEnabled(it.name) }
                val wanted = (list.firstOrNull { it.name == preferred } ?: list.firstOrNull())?.name
                // Stays up until there is something better to show.
                val old = home.takeIf { h -> h.wanted == wanted && h.rows.isNotEmpty() && list.any { it.name == h.provider } }
                // The first revision is published once every installed extension has been loaded.
                if (old == null) home = Home(null, emptyList(), wanted, loading = wanted != null || (services.catalogRevision.value == 0 && c.extensions.state.value.error == null))
                val got = wanted != null && loadHome(list, wanted, wanted, show = old == null)
                if (!got && wanted != null && old?.provider != wanted) {
                    val other = list.map { it.name }.firstOrNull { it != wanted && loadHome(list, it, wanted, show = old == null) }
                    if (old == null) log.warning("The home screen of $wanted does not load; showing ${other ?: "nothing"} until it does")
                    if (old == null && other == null) home = Home(wanted, emptyList(), wanted, loading = false)
                }
                delay(if (got || wanted == null) 30 * 60_000L else if (home.rows.isEmpty()) 60_000L else 10 * 60_000L)
            }
        }

    /** Loads [name]'s rows into [home], with [show] as they arrive, else all at once. False: it has none, or takes too long to give one. */
    private suspend fun loadHome(list: List<Provider>, name: String, wanted: String, show: Boolean): Boolean = coroutineScope {
        val vm = HomeViewModel(this) { list }
        fun rows(s: HomeState) = s.sections.map { it.title to it.items }.filter { it.second.isNotEmpty() }
        fun done(s: HomeState) = s.sections.all { it.loadedOnce }
        vm.selectProvider(name)
        vm.state.value.sections.indices.forEach(vm::ensureLoaded)
        withTimeoutOrNull(HOME_WAIT_MS) { vm.state.first { done(it) || rows(it).isNotEmpty() } }
        val got = rows(vm.state.value).isNotEmpty()
        if (got) vm.state.first { s ->
            if (show || done(s)) home = Home(name, rows(s), wanted, loading = !done(s))
            done(s)
        }
        coroutineContext.cancelChildren()
        got
    }

    // ---- setup page

    private fun setup(b: JsonObject) {
        val name = b.s("name").orEmpty()
        val ext = c.extensions
        when (b.s("do")) {
            "addRepo" -> ext.addRepo(b.s("url").orEmpty())
            "removeRepo" -> ext.removeRepo(b.s("url").orEmpty())
            "install" -> ext.state.value.repos.firstOrNull { it.repo.url == b.s("url") }?.plugins?.firstOrNull { it.internalName == name }?.let { ext.install(it) }
                ?: throw ApiError(404, "No such extension")
            "uninstall" -> ext.uninstall(name)
            "allow" -> ext.allowAndLoad(name)
            "settings" -> services.settings.let { st ->
                b.s("homeProvider")?.let { st.setHomeProvider(it.ifBlank { null }) }
                b.s("audioLang")?.let(st::setAudioLang)
                b.s("subtitleLang")?.let(st::setSubtitleLang)
                b.i("quality")?.let(st::setDefaultQuality)
                b.s("dns")?.let { n -> DohProvider.entries.firstOrNull { it.name == n }?.let(services.globalSettings::setDnsProvider) }
            }
            else -> throw ApiError(400, "Unknown action")
        }
    }

    private fun setupState(): Any {
        val s = c.extensions.state.value
        val st = services.settings
        val installed = s.installedNames
        return mapOf(
            "message" to s.message, "error" to s.error,
            "repos" to s.repos.map { r ->
                mapOf("name" to r.repo.name, "url" to r.repo.url, "error" to r.error, "loading" to r.loading, "plugins" to r.plugins
                    .filter { it.status != 0 && it.internalName !in installed }
                    .map { mapOf("name" to it.name, "id" to it.internalName, "about" to listOfNotNull(it.language, it.tvTypes.joinToString(", ")).joinToString(" - "), "busy" to s.busy[it.internalName]) })
            },
            "installed" to s.installed.map { r ->
                val load = r.load
                mapOf("name" to r.info.name, "id" to r.info.internalName, "busy" to s.busy[r.info.internalName],
                    "error" to (load as? LoadResult.Failed)?.error,
                    "blocked" to (r.safety?.blocked.orEmpty() + r.safety?.pendingUpdate.orEmpty()).map { it.label }.distinct())
            },
            "settings" to mapOf("homeProvider" to st.homeProvider.value.orEmpty(), "audioLang" to st.audioLang.value, "subtitleLang" to st.subtitleLang.value,
                "quality" to st.defaultQuality.value.toString(), "dns" to services.globalSettings.dnsProvider.value.name),
            "choices" to mapOf(
                "homeProvider" to listOf(listOf("", "Automatic")) + c.providers().filter { it.hasMainPage }.map { listOf(it.name, it.name) },
                "audioLang" to listOf(listOf("", "Automatic")) + TV_LANGUAGES.map { listOf(it, it) },
                "subtitleLang" to listOf(listOf("", "Off")) + TV_LANGUAGES.map { listOf(it, it) },
                "quality" to cloudstream.desktop.app.AppSettings.qualityChoices.map { listOf(it.first.toString(), it.second) },
                "dns" to DohProvider.entries.map { listOf(it.name, it.label) },
            ),
        )
    }

    /** A TV looking for its host broadcasts "streamlet?" on the same port number (UDP). */
    private fun answerDiscovery(port: Int) = DatagramSocket(port).use { socket ->
        while (true) {
            val p = DatagramPacket(ByteArray(64), 64)
            socket.receive(p)
            if (String(p.data, 0, p.length) == "streamlet?" && isLocal(p.address)) {
                val hello = "streamlet!".toByteArray()
                runCatching { socket.send(DatagramPacket(hello, hello.size, p.socketAddress)) }
            }
        }
    }

    companion object {
        const val DEFAULT_PORT = 8484
        /** Some providers fill a row with 500 titles: megabytes for a TV that shows seven at a time. */
        private const val MAX_ROW = 40
        private const val KEEP_MS = 15 * 60_000L
        /** An extension that takes longer is passed over: for a first row of the home screen, a search or a title. */
        private const val HOME_WAIT_MS = 30_000L
        private const val TITLE_WAIT_MS = 15_000L
        /** Extensions that look for sources next to the title's own one. */
        private const val MAX_ELSEWHERE = 4
        private const val MAX_UNCLEAR = 16
        /** Poster in a row, backdrop. */
        private val PICTURE_WIDTHS = listOf(240, 960)

        fun run(c: AppController, port: Int): Int {
            c.start()
            TvServer(c, port).start()
            Thread.currentThread().join() // until the service is stopped
            return 0
        }

        /** Private, loopback, link-local, or a VPN such as Tailscale (100.64.0.0/10). */
        fun isLocal(a: InetAddress): Boolean {
            val b = a.address
            return a.isLoopbackAddress || a.isSiteLocalAddress || a.isLinkLocalAddress ||
                (a is Inet6Address && (b[0].toInt() and 0xFE) == 0xFC) || (b.size == 4 && b[0].toInt() == 100 && (b[1].toInt() and 0xC0) == 64)
        }

        /** The Host header is an address or a local name: a website that points its own name at this machine is refused. */
        fun isLocalName(host: String?): Boolean {
            val h = host?.replace(Regex(":\\d+$"), "")?.lowercase() ?: return false
            return h.startsWith("[") || h.matches(Regex("[0-9.]+")) || '.' !in h || h.endsWith(".local")
        }
    }
}

private inline fun HttpExchange.use(block: (HttpExchange) -> Unit) = try { block(this) } finally { close() }
