package cloudstream.desktop.app.tv

import cloudstream.desktop.app.AppLog
import cloudstream.desktop.app.AppSettings
import cloudstream.desktop.app.EARLY_START_COUNT
import cloudstream.desktop.app.countPreferred
import cloudstream.desktop.app.domain.EpisodeItem
import cloudstream.desktop.app.domain.MediaDetails
import cloudstream.desktop.app.domain.SourceLink
import cloudstream.desktop.app.redactUrl
import cloudstream.desktop.app.vm.DetailsViewModel
import cloudstream.desktop.app.vm.PlayRequest
import cloudstream.desktop.app.vm.buildPlaybackSource
import cloudstream.desktop.contracts.PlaybackSource
import cloudstream.desktop.contracts.ResumePoint
import cloudstream.desktop.contracts.SubtitleSource
import cloudstream.desktop.player.MpvOptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/** Languages offered on the setup page, and looked for in source names ("Server 1 [Hindi]"). */
val TV_LANGUAGES = listOf(
    "English", "Hindi", "Telugu", "Tamil", "Malayalam", "Kannada", "Bengali", "Marathi", "Punjabi", "Urdu", "Japanese", "Korean",
    "Chinese", "Spanish", "Portuguese", "French", "German", "Italian", "Russian", "Arabic", "Turkish", "Indonesian", "Thai", "Vietnamese", "Polish",
)

/** 0 = the source's name says [lang] (or several languages), 1 = says nothing, 2 = says only another language. "" = no preference. */
fun audioRank(name: String, lang: String): Int {
    if (lang.isBlank()) return 0
    val said = TV_LANGUAGES.filter { name.contains(it, ignoreCase = true) }
    return when {
        lang in said || name.contains("multi", true) || name.contains("dual", true) -> 0
        said.isEmpty() -> 1
        else -> 2
    }
}

fun isLanguage(label: String, lang: String) =
    lang.isNotBlank() && (label.contains(lang, ignoreCase = true) || MpvOptions.langCodes(lang).any { it.equals(label.trim(), true) })

/**
 * The episode "Play" starts (index into [eps]): the one watched last, or the one after it once finished. For a title not
 * started yet, the first one: dubbed when an audio language is set, else the provider's first group.
 */
fun playIndex(eps: List<EpisodeItem>, progress: Map<String, ResumePoint>, audioLang: String): Int? {
    fun point(i: Int) = progress[eps[i].data]?.takeIf { it.watched || it.positionMs > 0 }
    val last = eps.indices.filter { point(it) != null }.maxWithOrNull(compareBy({ point(it)!!.updatedAt }, { it }))
    if (last != null) return if (point(last)!!.watched) nextIndex(eps, last) ?: last else last
    val dub = eps.indices.firstOrNull { audioLang.isNotBlank() && eps[it].group == "Dubbed" && !eps[it].upcoming() }
    return dub ?: eps.indices.firstOrNull { !eps[it].upcoming() }
}

/** The episode after [i] in the same (sub / dub) group, if it is out. */
fun nextIndex(eps: List<EpisodeItem>, i: Int): Int? =
    (i + 1..eps.lastIndex).firstOrNull { eps[it].group == eps[i].group }?.takeIf { !eps[it].upcoming() }

internal fun randomId(): String = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }

/** A source that passed the check, as the TV plays it. [type]: "hls", "dash" or "file". */
class TvStream(val source: PlaybackSource, val type: String, val startMs: Long) { val id = randomId() }

/** An episode in one extension. */
class TvEpisode(val vm: DetailsViewModel, val details: MediaDetails, val episode: EpisodeItem)

/**
 * One episode playing on one TV. The TV only asks "what do I play now?" and says when it didn't work; finding, ordering,
 * checking and replacing sources happens here (same order and limits as the desktop player's PlayerSession). When the
 * title's own extension has nothing that works, the same episode in the others is tried; progress stays with the title.
 */
class TvSession(
    private val vm: DetailsViewModel,
    private val details: MediaDetails,
    index: Int,
    private val settings: AppSettings,
    parent: CoroutineScope,
    /** Opens the source like the TV will; its type, or null when it doesn't work. */
    private val probe: suspend (PlaybackSource, isDash: Boolean) -> String?,
    /** A subtitle in the preferred language from the online services, for sources that bring none. */
    private val onlineSubtitle: suspend () -> SubtitleSource?,
    /** The same episode in the other extensions, as they are found. */
    private val elsewhere: Flow<TvEpisode>,
) {
    val id = randomId()
    val episode = details.episodes[index]
    val next = nextIndex(details.episodes, index)
    @Volatile var message = "Looking for sources..."; private set
    /** Every source was tried: [message] says why. */
    @Volatile var gaveUp = false; private set
    @Volatile var stream: TvStream? = null; private set

    @Volatile private var positionMs = vm.state.value.progress[episode.data]?.startMs ?: 0
    @Volatile private var played = false
    private var reopens = 0
    private val bad = ConcurrentHashMap.newKeySet<String>()
    private val log = AppLog.get("tv")

    private val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))
    /** Where sources come from: the title's own extension first. */
    private val places = CopyOnWriteArrayList(listOf(TvEpisode(vm, details, episode)))
    @Volatile private var others: Job? = null

    init { vm.findSources(episode) }
    private val online = scope.async { runCatching { onlineSubtitle() }.getOrNull() }
    init { scope.launch { pick() } }

    private fun lookElsewhere() = scope.launch {
        log.info("\"${details.name}\" ${episode.label}: nothing that works from ${details.provider}, asking the other extensions")
        elsewhere.collect { e ->
            synchronized(this@TvSession) {
                ensureActive() // closed meanwhile: nobody would stop this lookup
                e.vm.findSources(e.episode)
                places += e
            }
        }
    }

    private suspend fun pick() {
        val began = System.currentTimeMillis()
        while (true) {
            val lang = settings.audioLang.value
            val searching = others?.isActive == true // read before the places it adds
            val found = places.map { it to it.vm.state.value.links }
            val loading = searching || found.any { it.second.loading }
            val links = found.flatMap { (e, l) -> l.links.map { e to it } }.filter { (_, l) -> l.playable && !l.isLocalFile && l.url !in bad }
                .sortedBy { (_, l) -> audioRank("${l.source} ${l.name}", lang) }
            // Start early on enough good links, or on anything after a few seconds: slow extractors can take minutes.
            val enough = countPreferred(links.map { it.second }.filter { audioRank("${it.source} ${it.name}", lang) < 2 }, settings.defaultQuality.value) >= EARLY_START_COUNT
            val ready = !loading || enough || System.currentTimeMillis() - began > DetailsViewModel.AUTO_PICK_GRACE_MS
            if (ready && links.isNotEmpty()) {
                message = "Checking ${links.size} source${if (links.size == 1) "" else "s"}..."
                val (e, link, type) = firstWorking(links.take(CHECK_AT_ONCE)) ?: continue
                open(e, link, type)
                return
            }
            if (links.isEmpty() && others == null && (!loading || System.currentTimeMillis() - began > ELSEWHERE_AFTER_MS)) {
                others = lookElsewhere()
                continue
            }
            if (!loading) {
                message = if (bad.isEmpty()) found[0].second.message ?: "No sources found" else "None of the ${bad.size} sources work right now"
                gaveUp = true
                return
            }
            message = if (links.isEmpty()) (if (others == null) "Looking for sources..." else "Looking in more places...") else "Found ${links.size} source${if (links.size == 1) "" else "s"}..."
            delay(250)
        }
    }

    /** Checks [links] at the same time, but the best one that works wins, not the fastest. */
    private suspend fun firstWorking(links: List<Pair<TvEpisode, SourceLink>>): Triple<TvEpisode, SourceLink, String>? = coroutineScope {
        val checks = links.map { (e, l) -> async(Dispatchers.IO) { probe(toSource(e, l), l.isDash) } }
        for ((i, check) in checks.withIndex()) {
            val (e, l) = links[i]
            val type = check.await()
            if (type != null) { checks.forEach { it.cancel() }; return@coroutineScope Triple(e, l, type) }
            log.info("Source ${l.source} / ${l.name} (${l.qualityLabel}) doesn't work: ${redactUrl(l.url)}")
            bad += l.url
        }
        null
    }

    private fun toSource(e: TvEpisode, l: SourceLink): PlaybackSource =
        buildPlaybackSource(PlayRequest(e.vm.card, e.details.name, e.episode, l, e.vm.state.value.links.subtitles, positionMs), settings.subtitleLang.value)

    private suspend fun open(e: TvEpisode, link: SourceLink, type: String) {
        val lang = settings.subtitleLang.value
        val src = toSource(e, link).let { s -> s.copy(subtitles = s.subtitles.sortedByDescending { isLanguage(it.lang, lang) }.take(MAX_SUBTITLES)) }
        val extra = if (lang.isBlank() || src.subtitles.any { isLanguage(it.lang, lang) }) null else withTimeoutOrNull(3_000) { online.await() }
        log.info("Playing \"${details.name}\" ${episode.label} from ${e.details.provider}: ${link.source} / ${link.name} (${link.qualityLabel}, $type) at ${positionMs / 1000} s")
        played = false
        stream = TvStream(src.copy(subtitles = listOfNotNull(extra) + src.subtitles), type, positionMs)
    }

    /**
     * The TV could not play [streamId]. A source that was already playing gets two more tries (a dropped connection is not
     * a dead source) unless the viewer asked for [another] one; then the next source continues at the same position.
     */
    @Synchronized fun failed(streamId: String, why: String, another: Boolean) {
        val s = stream?.takeIf { it.id == streamId } ?: return // about a source already replaced
        log.info("TV: ${redactUrl(s.source.url)}: ${why.take(200)}")
        stream = null
        if (played && reopens < 2 && !another) { reopens++; message = "Reconnecting..." }
        else { bad += s.source.url; reopens = 0; message = "Trying another source..." }
        scope.launch { pick() }
    }

    fun progress(positionMs: Long, durationMs: Long) {
        if (positionMs <= 0 || durationMs <= 0) return
        played = true
        this.positionMs = positionMs
        vm.markResume(episode, positionMs, durationMs)
    }

    @Synchronized fun close() {
        scope.cancel()
        stream = null
        places.forEach { it.vm.cancelSources(it.episode) }
    }

    private companion object {
        const val CHECK_AT_ONCE = 4
        /** An extension that is still looking after this long without a result gets company. */
        const val ELSEWHERE_AFTER_MS = 20_000L
        const val MAX_SUBTITLES = 6
    }
}
