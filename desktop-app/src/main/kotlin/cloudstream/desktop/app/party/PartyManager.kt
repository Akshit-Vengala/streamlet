package cloudstream.desktop.app.party

import cloudstream.desktop.app.AppController
import cloudstream.desktop.app.AppLog
import cloudstream.desktop.app.SourceChoice
import cloudstream.desktop.app.domain.EpisodeItem
import cloudstream.desktop.app.domain.MediaCard
import cloudstream.desktop.app.domain.SourceLink
import cloudstream.desktop.app.vm.DetailsLoad
import cloudstream.desktop.app.vm.DetailsViewModel
import cloudstream.desktop.app.vm.Screen
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import javax.swing.SwingUtilities
import kotlin.coroutines.resume

/**
 * What an open player screen offers the party (implemented by the player screen; libmpv only). Every call may block
 * briefly (mpv property reads): the party calls it from its own thread, never the UI thread.
 */
interface PartyTarget {
    /** What this screen plays (known before the file is loaded). */
    val intended: MediaRef
    /** The file is open and has a duration: positions mean something now. */
    fun loaded(): Boolean
    fun positionMs(): Long
    /** Not paused (true while buffering too). */
    fun isPlaying(): Boolean
    fun isBuffering(): Boolean
    fun aheadMs(): Long?
    fun play()
    fun pause()
    fun seek(ms: Long)
    fun setSpeed(speed: Double)
}

/** A chat panel line. */
data class PartyChatLine(val name: String, val text: String, val self: Boolean, val system: Boolean = false, val quiet: Boolean = false)

/** The active party as the UI sees it. */
class PartyInfo(val code: String, val link: String, val session: PartySession, internal val scope: CoroutineScope)

/**
 * App-wide watch party: at most one at a time. The room is independent of any video: it can start empty, and leaving
 * the player only detaches this member ([leftPlayer]) so they can browse, switch profile or watch something else. Owns the [PartySession], the public relay transport and the [PartyPlayer] adapter over whichever player
 * screen is open ([register] / [unregister]).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PartyManager(private val c: AppController) {
    private val log = AppLog.get("party")
    private val _active = MutableStateFlow<PartyInfo?>(null)
    val active: StateFlow<PartyInfo?> = _active.asStateFlow()
    private val _chat = MutableStateFlow<List<PartyChatLine>>(emptyList())
    val chat: StateFlow<List<PartyChatLine>> = _chat.asStateFlow()

    private val scope: CoroutineScope? get() = _active.value?.scope
    private val lock = Any()
    @Volatile private var target: PartyTarget? = null
    /** Room media a target was opened FOR (it may describe the same episode differently, e.g. matched by number). */
    @Volatile private var targetRoomMedia: MediaRef? = null
    @Volatile private var pending: Pending? = null
    @Volatile private var lastSpeed = 1.0

    private data class Pending(val provider: String, val titleUrl: String, val episodeData: String, val media: MediaRef)

    val session: PartySession? get() = _active.value?.session
    val isActive: Boolean get() = _active.value != null
    val isGuest: Boolean get() = session?.ui?.value?.isHost == false
    /** The open player follows the room. false = no party, an empty room, or watching / browsing on one's own. */
    val inSync: Boolean get() = session?.ui?.value?.let(::follows) ?: false
    val inSyncChanges = _active.flatMapLatest { i -> i?.session?.ui?.map(::follows) ?: flowOf(false) }.distinctUntilChanged()
    private fun follows(u: PartyUi) = !u.detached && u.room.media != null

    /**
     * The source that last played for THIS member in this party, tried first for the next episode. Every member keeps
     * their own (links, regions and blocks differ per person), so together they hold the combination that worked.
     */
    @Volatile private var worked: Worked? = null
    private class Worked(val link: SourceLink, val titleUrl: String, val choice: SourceChoice)

    fun sourceWorked(media: MediaRef, link: SourceLink) {
        if (!inSync || link.isLocalFile || worked?.let { it.link === link && it.titleUrl == media.titleUrl } == true) return
        worked = Worked(link, media.titleUrl, SourceChoice.of(link, emptyList()))
        session?.setSource(media)
    }
    /** See [worked]; the flag: it played this very title, so it is worth waiting a little for. */
    fun workingSource(titleUrl: String): Pair<SourceChoice, Boolean>? =
        worked?.takeIf { inSync }?.let { it.choice to (it.titleUrl == titleUrl) }

    init {
        // Closing the app says goodbye, so the others do not wait for a timeout.
        Runtime.getRuntime().addShutdownHook(Thread({
            val info = _active.value ?: return@Thread
            _active.value = null
            runBlocking { withTimeoutOrNull(1500) { shutdown(info) } }
        }, "party-leave"))
    }

    // ---- start / join / leave ------------------------------------------------------------------------------------

    /** The name to offer in the start / join forms: the last one used, else the profile's, else the OS user's. */
    fun defaultName(): String = c.services.globalSettings.partyName.value.ifBlank {
        c.services.profiles.current.value.name.takeIf { it.isNotBlank() && !it.equals("Default", ignoreCase = true) }
            ?: System.getProperty("user.name").orEmpty()
    }

    /** Guests watch what the host plays: unless the host chose otherwise, only they control it ([setEveryoneControls]). */
    fun start(name: String) {
        if (isActive) return
        val key = PartyKey.random()
        val s = open(key, name) ?: return
        val g = c.services.globalSettings
        s.host(if (g.partyEveryoneControls) ControlMode.Everyone else ControlMode.HostOnly, g.partySpeed)
        // A video still loading is the room's video too (the session only sees loaded ones).
        synchronized(lock) { target?.takeIf { !it.loaded() } }?.let { s.changeEpisode(it.intended) }
        _chat.value = listOf(PartyChatLine("", "Watch party started. Share the code: ${key.code}", self = false, system = true))
        val copied = copyToClipboard(key.code).isSuccess // another program can be holding the clipboard
        c.services.toast("Watch party started - invite code" + (if (copied) " copied" else "") + ":\n${key.code}")
    }

    /** false = not a valid code. */
    fun join(code: String, name: String): Boolean {
        val key = PartyKey.parse(code) ?: return false
        leave()
        val s = open(key, name) ?: return false
        s.join()
        _chat.value = listOf(PartyChatLine("", "Joining...", self = false, system = true))
        c.services.toast("Joining the watch party...")
        return true
    }

    /** Host: may guests play, pause and seek too? Remembered for the next party. */
    fun setEveryoneControls(on: Boolean) {
        c.services.globalSettings.partyEveryoneControls = on
        session?.setMode(if (on) ControlMode.Everyone else ControlMode.HostOnly)
    }

    /** Leave the party (a host hands it to someone else first); [endForAll] (host only) closes it for everyone. */
    fun leave(endForAll: Boolean = false) {
        val info = _active.value ?: return
        _active.value = null
        targetRoomMedia = null; pending = null
        c.services.scope.launch { shutdown(info, endForAll) }
    }

    private suspend fun shutdown(info: PartyInfo, endForAll: Boolean = false) {
        runCatching { info.session.leave(endForAll) }
        info.scope.cancel()
        log.info("Left the watch party")
    }

    private fun open(key: PartyKey, chosenName: String): PartySession? {
        worked = null
        val sc = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
        val transport = PublicRelayTransport(key.roomId, scope = c.services.scope, log = { log.info(it) })
        transport.start()
        val name = chosenName.trim().take(40).ifBlank { defaultName() }.ifBlank { "Guest" }
        if (chosenName.isNotBlank()) c.services.globalSettings.setPartyName(name)
        val s = PartySession(key, transport, Adapter(), sc, name, appVersion = cloudstream.desktop.app.update.BuildInfo.version,
            log = { log.info(it) })
        _active.value = PartyInfo(key.code, key.link, s, sc)
        sc.launch { s.events.collect { onEvent(it) } }
        var wasConnected = false
        sc.launch { s.ui.collect { u -> if (u.connected && !wasConnected) { wasConnected = true; system(if (u.isHost) "You are the host" else "Joined the watch party") } } }
        log.info("Watch party $key opened")
        return s
    }

    private fun onEvent(e: PartyEvent) {
        when (e) {
            is PartyEvent.Toast -> { if (e.quiet) { log.info(e.text); _hints.tryEmit(e.text) } else toast(e.text); system(e.text, e.quiet) }
            is PartyEvent.ChatLine -> { add(PartyChatLine(e.name, e.text, e.self)); if (!e.self) toast("${e.name}: ${e.text}") }
            is PartyEvent.Reaction -> { add(PartyChatLine(e.name, e.emoji, e.self)); if (!e.self) toast("${e.name} ${e.emoji}") }
            PartyEvent.Ended -> { c.services.toast("The host ended the watch party"); leave() }
            is PartyEvent.Nudge -> toast("${e.name} wants to ${e.action.name.lowercase()}")
            is PartyEvent.NoSource -> {
                val msg = "Could not open \"${e.media.titleName}\" ${e.media.episodeLabel}: " +
                    if (c.providerByName(e.media.apiName) == null) "install the extension that provides ${e.media.apiName}" else "no working source"
                c.services.toast(msg); system(msg)
            }
        }
    }
    private val _hints = MutableSharedFlow<String>(extraBufferCapacity = 8)
    /** Routine playback news for the open player (see [PartyEvent.Toast.quiet]). */
    val hints: SharedFlow<String> = _hints.asSharedFlow()
    private var lastToast: Pair<String, Long>? = null
    /** The same popup again within a couple of seconds (spam, repeats) is shown once; it still goes to the chat log. */
    private fun toast(text: String) {
        val t = System.currentTimeMillis()
        lastToast?.let { (txt, at) -> if (txt == text && t - at < 2500) return }
        lastToast = text to t
        c.services.toast(text)
    }
    private fun system(text: String, quiet: Boolean = false) = add(PartyChatLine("", text, self = false, system = true, quiet = quiet))
    /** Routine news in a row keeps only its newest line, or pausing and seeking would push the chat away. */
    private fun add(l: PartyChatLine) { _chat.value = (_chat.value.let { if (l.quiet && it.lastOrNull()?.quiet == true) it.dropLast(1) else it } + l).takeLast(200) }

    // ---- controls from the player screen ---------------------------------------------------------------------

    /** Play/pause from the local controls: decided by the player's real pause flag (the UI flag flips first). */
    fun togglePlay() {
        val s = session ?: return
        scope?.launch { if (synchronized(lock) { target?.isPlaying() } == true) s.pause() else s.play() }
    }
    fun seek(ms: Long) { session?.seek(ms.coerceAtLeast(0)) }
    /** Host only: the room's speed (the session waits for the value to settle before sending it). [keep] for the next party. */
    fun changeSpeed(x: Double, keep: Boolean = false) {
        if (keep && !isGuest) c.services.globalSettings.partySpeed = x
        session?.changeSpeed(x)
    }
    fun seekBy(deltaMs: Long) {
        val s = session ?: return
        scope?.launch { synchronized(lock) { target?.positionMs() }?.let { s.seek((it + deltaMs).coerceAtLeast(0)) } }
    }

    /** A guest's Next / Previous / episode pick: asks the room (the host's answer navigates everyone, this one too). */
    fun requestEpisode(vm: DetailsViewModel, ep: EpisodeItem) {
        val d = (vm.state.value.load as? DetailsLoad.Loaded)?.details ?: return
        session?.changeEpisode(mediaRef(vm.card, d.name, ep, null))
    }

    /** Source the room plays, for a guest's source pick (null = own priority). */
    fun preferredSource(provider: String, titleUrl: String, episodeData: String): String? =
        targetRoomMedia?.takeIf { pending?.let { p -> p.provider == provider && p.titleUrl == titleUrl && p.episodeData == episodeData } == true }
            // The host may have found its source only after this screen opened.
            ?.let { m -> session?.ui?.value?.room?.media?.takeIf { it.sameAs(m) }?.sourceName ?: m.sourceName }

    // ---- player screens --------------------------------------------------------------------------------------

    /**
     * A player screen opened. In a party: tie it to the room, make it the room's new video (the host, or a member who
     * may control), or leave the member to watch it on their own.
     */
    fun register(t: PartyTarget) {
        val p = pending
        val forRoom = p != null && p.provider == t.intended.apiName && p.titleUrl == t.intended.titleUrl && p.episodeData == t.intended.episodeKey
        synchronized(lock) { target = t; targetRoomMedia = if (forRoom) p!!.media else null }
        if (!forRoom) pending = null // opened by hand: going back to the room's earlier episode is by hand too
        val s = session ?: return
        scope?.launch {
            val ui = s.ui.value
            if (!ui.connected) return@launch // still joining: the room's video opens once in
            val mine = targetRoomMedia ?: t.intended
            val ofRoom = mine.sameAs(ui.room.media) || (forRoom && !ui.detached)
            // Speed is room state; the screen applied the user's own speed.
            if (ofRoom || ui.canControl(ui.selfId)) t.setSpeed(lastSpeed)
            when {
                ofRoom -> if (ui.detached) s.rejoin()
                ui.isHost -> s.changeEpisode(t.intended)
                else -> {
                    // On their own until the host's answer (if they may control) makes this the room's video.
                    s.detach(pause = false)
                    if (ui.canControl(ui.selfId)) s.changeEpisode(t.intended)
                    else c.services.toast("Watching on your own - the party goes on, rejoin any time")
                }
            }
        }
    }

    /** The player screen is going away: after this returns the party never touches that player again. */
    fun unregister(t: PartyTarget) { synchronized(lock) { if (target === t) { target = null; targetRoomMedia = null } } }

    /**
     * The user left the player for another screen (not for another episode): out of sync until Rejoin, at once, so the
     * room's next heartbeat does not bring the video back.
     */
    fun leftPlayer() {
        val s = session ?: return
        if (!inSync || !s.ui.value.connected) return // an empty room: nothing to leave, its first video still opens
        s.detach()
        c.services.toast("Still in the watch party - rejoin from the top bar")
    }

    fun rejoin() { session?.rejoin() }

    // ---- the PartyPlayer adapter -----------------------------------------------------------------------------

    private inner class Adapter : PartyPlayer {
        private inline fun <T> on(default: T, f: (PartyTarget) -> T): T = synchronized(lock) {
            val t = target ?: return default
            try { f(t) } catch (e: Exception) { default }
        }
        override fun positionMs() = on(0L) { it.positionMs() }
        override fun isPlaying() = on(false) { it.loaded() && it.isPlaying() }
        override fun isBuffering() = on(false) { it.isBuffering() }
        override fun aheadMs() = on(null) { it.aheadMs() }
        override fun play() = on(Unit) { it.play() }
        override fun pause() = on(Unit) { it.pause() }
        override fun seek(ms: Long) = on(Unit) { it.seek(ms) }
        override fun setSpeed(speed: Double) { lastSpeed = speed; on(Unit) { it.setSpeed(speed) } }
        override fun speed() = c.services.settings.playbackSpeed.value
        override fun currentMedia(): MediaRef? = synchronized(lock) { target?.takeIf { it.loaded() }?.let { targetRoomMedia ?: it.intended } }
        override suspend fun open(media: MediaRef): Boolean = openMedia(media)
    }

    /** Brings [media] up in a player screen (title page, episode, source lookup) and waits until its file is open. */
    private suspend fun openMedia(media: MediaRef): Boolean {
        val open = synchronized(lock) { target }
        if (open != null && (targetRoomMedia ?: open.intended).sameAs(media)) return awaitLoaded(media, sameScreen = open)
        if (c.providerByName(media.apiName) == null) return false
        val card = MediaCard(media.apiName, media.titleName, media.titleUrl, media.posterUrl)
        val vm = onUi { c.detailsVm(card) }
        val st = withTimeoutOrNull(60_000) { vm.state.first { it.load !is DetailsLoad.Loading } } ?: return false
        val d = (st.load as? DetailsLoad.Loaded)?.details ?: return false
        val ep = d.episodes.firstOrNull { it.data == media.episodeKey }
            ?: d.episodes.firstOrNull { media.episode != null && it.season == media.season && it.episode == media.episode }
            ?: d.episodes.takeIf { d.isMovie || it.size == 1 }?.firstOrNull()
            ?: return false
        pending = Pending(card.provider, card.url, ep.data, media)
        onUi {
            if (c.nav.current is Screen.Player) c.back()
            val onTitle = (c.nav.current as? Screen.Details)?.card?.let { it.url == card.url && it.provider == card.provider } == true
            if (!onTitle) c.openDetails(card)
            c.playEpisode(vm, ep)
        }
        return awaitLoaded(media, sameScreen = null)
    }

    private suspend fun awaitLoaded(media: MediaRef, sameScreen: PartyTarget?): Boolean = withTimeoutOrNull(150_000) {
        while (true) {
            val ok = synchronized(lock) {
                val t = target
                t != null && (sameScreen == null || t === sameScreen) && (targetRoomMedia ?: t.intended).sameAs(media) && t.loaded()
            }
            if (ok) return@withTimeoutOrNull true
            delay(250)
        }
        @Suppress("UNREACHABLE_CODE") false
    } ?: false

    private suspend fun <T> onUi(block: () -> T): T = suspendCancellableCoroutine { cont ->
        SwingUtilities.invokeLater { if (cont.isActive) cont.resume(block()) } // cancelled (user left): do not navigate
    }

    companion object {
        fun mediaRef(card: MediaCard, titleName: String, ep: EpisodeItem, sourceName: String?) = MediaRef(
            packageName = card.provider, packageVersion = 0, repoUrl = null, apiName = card.provider,
            titleUrl = card.url, titleName = titleName, episodeKey = ep.data,
            episodeLabel = ep.label.takeIf { it != "Play" && it != titleName } ?: "",
            sourceName = sourceName, season = ep.season, episode = ep.episode, posterUrl = card.posterUrl,
        )

        fun copyToClipboard(text: String) = runCatching {
            java.awt.Toolkit.getDefaultToolkit().systemClipboard.setContents(java.awt.datatransfer.StringSelection(text), null)
        }
    }
}
