package cloudstream.desktop.app

import cloudstream.desktop.app.party.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.math.abs
import kotlin.test.*

class PartyKeyTest {
    @Test fun `code round trips and parsing is forgiving`() {
        val k = PartyKey.random()
        assertTrue(Regex("WP(-[0-9A-HJKMNP-TV-Z]{5}){4}").matches(k.code), k.code)
        assertEquals(k, PartyKey.parse(k.code))
        assertEquals(k, PartyKey.parse(k.code.lowercase().replace("-", " ")))
        assertEquals(k, PartyKey.parse(k.link))
        assertEquals(k, PartyKey.parse(k.code.removePrefix("WP-")))
        assertEquals(PartyKey.parse("WP-10000-00000-00000-00000"), PartyKey.parse("wp-lOooo-ooooo-ooooo-ooooo"))
        assertNull(PartyKey.parse("WP-12345"))
        assertNull(PartyKey.parse("WP-UUUUU-UUUUU-UUUUU-UUUUU")) // U is not in the alphabet
    }

    @Test fun `seal and open, wrong key and tampering rejected`() {
        val k = PartyKey.random()
        val frame = k.seal("hello".toByteArray())
        assertEquals("hello", String(k.open(frame)!!))
        assertNull(PartyKey.random().open(frame))
        assertNull(k.open(frame.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }))
        assertNotEquals(frame.toList(), k.seal("hello".toByteArray()).toList(), "fresh nonce per frame")
        assertFalse(k.toString().contains(k.code.substring(3, 8)), "the code never ends up in logs")
    }

    @Test fun `messages survive the codec, unknown ones are ignored`() {
        val m = StateMsg("a", RoomState(seq = 3, media = media("ep1"), positionMs = 5, atHostMs = 7, playing = true, speed = 1.5), "b", Action.Seek)
        assertEquals(m, PartyCodec.decode(PartyCodec.encode(m)))
        val w = Welcome("h", "g", listOf(Member("h", "Host", 1)), "h", ControlMode.HostOnly, RoomState())
        assertEquals(w, PartyCodec.decode(PartyCodec.encode(w)))
        assertNull(PartyCodec.decode("""{"t":"FutureThing","from":"x"}""".toByteArray()))
        assertNull(PartyCodec.decode("not json".toByteArray()))
    }

    @Test fun `incomplete or out-of-range frames are rejected, not half-decoded`() {
        fun d(json: String) = PartyCodec.decode(json.toByteArray())
        assertNull(d("""{"t":"Hello","from":"x"}"""), "missing name")
        assertNotNull(d("""{"t":"Hello","from":"x","name":"Ann"}"""))
        assertNull(d("""{"t":"StateMsg","from":"h","room":{"speed":0}}"""), "speed 0 would freeze the timeline")
        assertNull(d("""{"t":"Roster","from":"h","members":[{"id":"a"}],"hostId":"a","mode":"Everyone"}"""), "member without name")
        assertNull(d("""{"t":"Roster","from":"h","members":[],"hostId":"a","mode":"Anarchy"}"""), "unknown enum")
        assertNull(d("""{"t":"Request","from":"g","action":"Pause"}"""), "missing baseSeq")
        assertNull(d("""{"t":"Request","from":"g","action":"Episode","baseSeq":1,"media":{"titleUrl":"u"}}"""), "incomplete media")
        val r = Request("g", Action.Episode, 0, media("2"), 4)
        assertEquals(PartyFrame(r, 77), PartyCodec.decodeFrame(PartyCodec.encode(r, 77)))
    }
}

class PartyClockTest {
    @Test fun `offset from the least delayed sample`() {
        val c = ClockSync()
        // Host is 10 s ahead. One fast symmetric sample, one slow asymmetric one.
        c.add(t0 = 1000, hostT = 11_010, t2 = 1020)
        c.add(t0 = 2000, hostT = 12_400, t2 = 2500)
        assertEquals(10_000, c.offsetMs)
    }

    @Test fun `drift thresholds`() {
        val d = DriftController()
        assertEquals(DriftDecision(null, 1.0), d.update(0, 10_000, 10_080, 1.0))
        assertEquals(DriftDecision(null, 1.05), d.update(500, 10_000, 9_500, 1.0)) // 500 ms behind: faster
        assertEquals(DriftDecision(null, 1.05), d.update(1000, 10_000, 9_940, 1.0)) // still nudging (hysteresis)
        assertEquals(DriftDecision(null, 1.0), d.update(1500, 10_000, 9_980, 1.0)) // settled
        assertEquals(DriftDecision(null, 0.95), d.update(2000, 10_000, 10_600, 1.0)) // ahead: slower
        assertEquals(DriftDecision(10_000, 1.0), d.update(2500, 10_000, 5_000, 1.0)) // far: seek
    }

    @Test fun `catch-ups that do not hold make the guest slow`() {
        val d = DriftController()
        assertNotNull(d.update(0, 20_000, 10_000, 1.0).seekTo)
        assertNull(d.update(5_000, 30_000, 20_000, 1.0).seekTo, "no second seek within 15 s")
        assertNotNull(d.update(16_000, 40_000, 30_000, 1.0).seekTo) // failed once
        assertFalse(d.slow)
        assertNull(d.update(32_000, 60_000, 50_000, 1.0).seekTo) // failed twice: give up
        assertTrue(d.slow)
        d.reset(); assertFalse(d.slow)
    }
}

fun media(ep: String) = MediaRef("Pkg", 1, "https://x/repo.json", "Api", "https://site/title", "Title", ep, "Episode $ep", "Server A", 1080)

/** A player on virtual time: plays at [rate] x speed, stalls for [seekStallMs] after each seek / open. */
class FakePlayer(private val clock: () -> Long, var media: MediaRef? = null) : PartyPlayer {
    var pos = 0.0
    var playing = false
    var curSpeed = 1.0
    var rate = 1.0
    var stallUntil = 0L
    var seekStallMs = 0L
    var openDelayMs = 0L
    var canOpen = true
    /** Episodes the party opened in this player (in the app: navigated to). */
    val opened = ArrayList<String>()
    var seeks = 0
    val seekLog = ArrayList<Long>()
    var failNextPlay = false
    private var last = clock()

    private fun advance() {
        val t = clock()
        val from = maxOf(last, stallUntil)
        if (playing && t > from) pos += (t - from) * curSpeed * rate
        last = t
    }

    fun stall(ms: Long) { advance(); stallUntil = clock() + ms }
    override fun positionMs(): Long { advance(); return pos.toLong() }
    override fun isPlaying() = playing
    override fun isBuffering() = clock() < stallUntil
    override fun aheadMs(): Long? = if (isBuffering()) 0 else 30_000
    override fun play() { if (failNextPlay) { failNextPlay = false; error("player hiccup") }; advance(); playing = true }
    override fun pause() { advance(); playing = false }
    override fun seek(ms: Long) { advance(); pos = ms.toDouble(); seeks++; seekLog += ms; if (seekStallMs > 0) stallUntil = clock() + seekStallMs }
    override fun setSpeed(speed: Double) { advance(); curSpeed = speed }
    override fun speed() = curSpeed
    override fun currentMedia() = media
    override suspend fun open(media: MediaRef): Boolean {
        delay(openDelayMs)
        if (!canOpen) return false
        advance(); this.media = media; pos = 0.0; playing = false; opened += media.episodeKey
        return true
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class PartySessionTest {
    private class Peer(val session: PartySession, val player: FakePlayer) {
        val ui get() = session.ui.value
        val events = ArrayList<PartyEvent>()
    }

    private val key = PartyKey.random()
    private var relay = InMemoryRelay()

    private fun TestScope.peer(name: String, skewMs: Long = 0, config: PartyConfig = PartyConfig(), media: MediaRef? = null, id: String = name): Peer {
        val clock = { testScheduler.currentTime + skewMs }
        val p = FakePlayer(clock, media)
        val scope: CoroutineScope = backgroundScope
        val s = PartySession(key, relay.connect(), p, scope, name, selfId = id, now = clock, config = config)
        return Peer(s, p).also { peer -> scope.launch { s.events.collect { peer.events += it } } }
    }

    private fun TestScope.wait(ms: Long) { advanceTimeBy(ms); runCurrent() }

    private fun assertNear(expected: Long, actual: Long, tol: Long, what: String) =
        assertTrue(abs(expected - actual) <= tol, "$what: expected ~$expected, was $actual")

    @Test fun `guest follows play, pause and seek`() = runTest {
        val host = peer("host", media = media("1"))
        val guest = peer("guest")
        host.session.host(); runCurrent()
        guest.session.join(); wait(3000)
        assertEquals("host", guest.ui.hostId)
        assertTrue(media("1").sameAs(guest.player.media), "guest opened the room's episode itself")

        host.session.play(); wait(10_000)
        assertTrue(guest.player.playing)
        assertNear(host.player.positionMs(), guest.player.positionMs(), 300, "in sync while playing")

        host.session.pause(); wait(1000)
        assertFalse(guest.player.playing)
        assertNear(host.player.positionMs(), guest.player.positionMs(), 50, "paused at the same frame")

        host.session.seek(600_000); wait(1000)
        assertNear(600_000, guest.player.positionMs(), 50, "followed the seek")
        assertTrue(guest.events.any { it is PartyEvent.Toast && it.quiet && "jumped to 10:00" in it.text })
    }

    @Test fun `host sets the speed for everyone without moving the timeline`() = runTest {
        val host = peer("host", media = media("1"))
        val guest = peer("guest")
        host.session.host(); runCurrent(); guest.session.join(); wait(3000)
        host.session.play(); wait(5000)
        val before = host.ui.room.positionAt(testScheduler.currentTime)
        // A dragged slider: only where it stops is sent.
        host.session.changeSpeed(1.25); wait(100); host.session.changeSpeed(1.5); wait(1000)
        assertEquals(1.5, host.ui.room.speed)
        assertEquals(1.5, guest.ui.room.speed)
        // 400 ms at 1x (until the debounce fires), then 700 ms at 1.5x.
        assertNear(before + 400 + 1050, host.ui.room.positionAt(testScheduler.currentTime), 100, "rebased, no jump")
        assertTrue(guest.events.none { it is PartyEvent.Toast && "speed" in it.text }, "speed changes are only logged")
        wait(10_000)
        assertNear(host.player.positionMs(), guest.player.positionMs(), 300, "in sync at 1.5x")
        guest.session.changeSpeed(3.0); wait(1000)
        assertEquals(1.5, host.ui.room.speed, "only the host changes the speed")
    }

    @Test fun `members with the same name get distinct names`() = runTest {
        val host = peer("host", media = media("1"))
        // Both say they are "Default" (same profile name on two machines).
        val a = peer("Default", id = "a"); val b = peer("Default", id = "b")
        host.session.host(); runCurrent()
        a.session.join(); b.session.join(); wait(3000)
        val names = host.ui.members.map { it.name }
        assertEquals(names.size, names.toSet().size, "unique: $names")
    }

    @Test fun `a leaving host hands the room on, ending closes it for everyone`() = runTest {
        val host = peer("host", media = media("1"))
        val g1 = peer("g1"); val g2 = peer("g2")
        host.session.host(); runCurrent(); g1.session.join(); wait(1500); g2.session.join(); wait(3000)
        host.session.leave(); wait(2000)
        assertEquals("g1", g1.ui.hostId); assertTrue(g1.ui.isHost)
        assertEquals("g1", g2.ui.hostId)
        assertEquals(listOf("g1", "g2"), g1.ui.members.map { it.id })

        val before = g2.events.size
        g1.session.leave(endForAll = true); wait(1000)
        assertTrue(g2.events.any { it == PartyEvent.Ended })
        // The host's goodbye right behind its End must not make the other guest "the new host" (wrong toast).
        val after = g2.events.drop(before)
        assertEquals(1, after.count { it == PartyEvent.Ended }, "one Ended")
        assertTrue(after.none { it is PartyEvent.Toast && "now the host" in it.text }, "no election after End: $after")
    }

    @Test fun `the host role can be passed on and back while playing, with different clocks`() = runTest {
        val host = peer("host", media = media("1"))
        val g1 = peer("g1", skewMs = 3_600_000); val g2 = peer("g2", skewMs = 50_000)
        host.session.host(ControlMode.HostOnly, speed = 1.25); runCurrent(); g1.session.join(); g2.session.join(); wait(3000)
        host.session.play(); wait(5000)
        g1.session.makeHost("g1"); wait(500)
        assertEquals("host", host.ui.hostId, "a guest cannot take the role")

        fun inSync(what: String) {
            for (p in listOf(host, g1, g2)) { assertTrue(p.player.playing, "$what: playing"); assertNear(host.player.positionMs(), p.player.positionMs(), 300, what) }
        }
        val before = host.player.positionMs()
        host.session.makeHost("g1"); wait(6000)
        for (p in listOf(host, g1, g2)) assertEquals("g1", p.ui.hostId)
        assertTrue(host.events.any { it is PartyEvent.Toast && it.text == "g1 is now the host" })
        assertNear(before + 7500, host.player.positionMs(), 500, "playback just went on, same speed")
        inSync("after the hand-over")

        host.session.pause(); wait(1000)
        assertTrue(g1.player.playing, "the old host no longer controls")
        g1.session.pause(); wait(1000)
        for (p in listOf(host, g1, g2)) assertFalse(p.player.playing)
        g1.session.play(); wait(1000)
        g1.session.makeHost("host"); wait(6000)
        for (p in listOf(host, g1, g2)) assertEquals("host", p.ui.hostId)
        inSync("and back")
    }

    @Test fun `any member can control by default, host only turns it into a nudge`() = runTest {
        val host = peer("host", media = media("1"))
        val guest = peer("guest")
        host.session.host(); runCurrent(); guest.session.join(); wait(3000)
        host.session.play(); wait(5000)

        guest.session.pause(); wait(1000)
        assertFalse(host.player.playing, "guest's pause reached the host")
        assertTrue(host.events.any { it is PartyEvent.Toast && it.text.startsWith("guest paused at") })

        host.session.setMode(ControlMode.HostOnly); wait(1000)
        guest.session.play(); wait(1000)
        assertFalse(host.player.playing, "no control: nothing happens")
        assertFalse(guest.player.playing)
        assertTrue(host.events.any { it is PartyEvent.Nudge && it.action == Action.Play })
    }

    @Test fun `a seek made against an older timeline is dropped`() = runTest {
        val host = peer("host", media = media("1"))
        val g1 = peer("g1"); val g2 = peer("g2")
        host.session.host(); runCurrent(); g1.session.join(); g2.session.join(); wait(3000)
        // g2's seek is sent before it has seen g1's: simulate by raising the host's seq in between without delivering.
        g1.session.seek(100_000); g2.session.seek(5_000); wait(1000)
        assertNear(100_000, host.player.positionMs(), 50, "g2's seek was relative to the old timeline")
        assertNear(100_000, g2.player.positionMs(), 50, "and g2 was brought to the room's position")
    }

    @Test fun `room waits for a buffering guest, ignores short stalls, caps the wait`() = runTest {
        val host = peer("host", media = media("1"))
        val guest = peer("guest")
        host.session.host(); runCurrent(); guest.session.join(); wait(3000)
        host.session.play(); wait(5000)

        guest.player.stall(800); wait(3000)
        assertTrue(host.player.playing, "a short stall does not pause everyone")

        guest.player.stall(4000); wait(2500)
        assertFalse(host.player.playing, "paused for the buffering guest")
        assertTrue(host.ui.room.waiting)
        wait(3000)
        assertTrue(host.player.playing, "resumed once the guest was ready")
        wait(5000)
        assertNear(host.player.positionMs(), guest.player.positionMs(), 300, "back in sync")

        guest.player.stall(120_000); wait(25_000)
        assertTrue(host.player.playing, "waited at most 20 s")
        assertTrue(host.events.any { it is PartyEvent.Toast && it.text.startsWith("Continuing without guest") })
        wait(10_000)
        assertTrue(host.player.playing, "and does not pause for the same guest again until it recovers")
    }

    @Test fun `episode change waits until everyone has opened it`() = runTest {
        val host = peer("host", media = media("1"))
        val guest = peer("guest")
        host.session.host(); runCurrent(); guest.session.join(); wait(3000)
        host.session.play(); wait(3000)
        guest.player.openDelayMs = 4000
        host.player.media = media("2"); host.player.pos = 0.0
        host.session.changeEpisode(media("2")); wait(2000)
        assertFalse(host.player.playing, "host waits while the guest resolves the episode")
        wait(4000)
        assertTrue(host.player.playing && guest.player.playing)
        assertTrue(media("2").sameAs(guest.player.media))
        wait(5000)
        assertNear(host.player.positionMs(), guest.player.positionMs(), 300, "started together")
    }

    @Test fun `skewed clock and a slightly slow player still converge`() = runTest {
        val host = peer("host", media = media("1"))
        val guest = peer("guest", skewMs = 7_000) // guest's clock is 7 s ahead
        guest.player.rate = 0.99
        host.session.host(); runCurrent(); guest.session.join(); wait(5000)
        host.session.play(); wait(120_000)
        assertNear(host.player.positionMs(), guest.player.positionMs(), 300, "clock offset and speed nudges")
        assertTrue(guest.player.seeks <= 2, "corrected by speed, not by repeated seeks (${guest.player.seeks})")
    }

    @Test fun `a guest that buffers after every catch-up is marked slow instead of seeking forever`() = runTest {
        val cfg = PartyConfig(waitForEveryone = false)
        val host = peer("host", config = cfg, media = media("1"))
        val guest = peer("guest", config = cfg)
        host.session.host(); runCurrent(); guest.session.join(); wait(3000)
        guest.player.seekStallMs = 3000
        host.session.play(); wait(3000)
        guest.player.stall(5000) // falls behind once; every catch-up seek then stalls 3 s again
        wait(90_000)
        assertTrue(guest.ui.slow)
        assertTrue(guest.player.seeks <= 4, "seeks: ${guest.player.seeks}")
        assertTrue(host.player.playing, "the room never waited")
        guest.session.catchUp(); runCurrent()
        assertFalse(guest.ui.slow)
    }

    @Test fun `when the host leaves the longest-connected guest takes over`() = runTest {
        val host = peer("host", media = media("1"))
        val g1 = peer("g1"); val g2 = peer("g2")
        host.session.host(); runCurrent()
        g1.session.join(); wait(1000); g2.session.join(); wait(3000)
        host.session.play(); wait(5000)
        host.session.leave(); wait(2000)
        assertEquals("g1", g1.ui.hostId); assertEquals("g1", g2.ui.hostId)
        assertTrue(g1.ui.isHost)
        assertTrue(g2.player.playing, "playback carried on")
        g1.session.pause(); wait(1000)
        assertFalse(g2.player.playing, "g2 follows the new host")
        assertNear(g1.player.positionMs(), g2.player.positionMs(), 50, "same frame")
    }

    @Test fun `a silent member is dropped and the room stops waiting for it`() = runTest {
        val host = peer("host", media = media("1"))
        val guest = peer("guest")
        host.session.host(); runCurrent(); guest.session.join(); wait(3000)
        assertEquals(2, host.ui.members.size)
        guest.session.leave(); wait(1000)
        assertEquals(1, host.ui.members.size)
        assertTrue(host.events.any { it is PartyEvent.Toast && it.text == "guest left" })
    }

    @Test fun `a detached guest is not waited for and rejoins at the room position`() = runTest {
        val host = peer("host", media = media("1"))
        val guest = peer("guest")
        host.session.host(); runCurrent(); guest.session.join(); wait(3000)
        host.session.play(); wait(3000)
        guest.session.detach(); wait(10_000)
        assertFalse(guest.player.playing)
        assertTrue(host.player.playing, "the room did not wait")
        guest.session.rejoin(); wait(3000)
        assertTrue(guest.player.playing)
        assertNear(host.player.positionMs(), guest.player.positionMs(), 300, "back at the room position")
    }

    @Test fun `a host that browsed away and opens another video takes the room there, not back`() = runTest {
        val host = peer("host", media = media("1"))
        val guest = peer("guest")
        host.session.host(ControlMode.HostOnly); runCurrent(); guest.session.join(); wait(3000)
        host.session.play(); wait(3000)
        host.session.detach(); host.player.media = null; wait(20_000) // left the player, browsing
        assertEquals(emptyList(), host.player.opened, "nothing pulls a browsing host back")
        assertTrue(guest.player.playing, "the room goes on")
        host.session.changeEpisode(media("2")); wait(5000)
        assertEquals(listOf("2"), host.player.opened, "the old video is never reopened")
        assertEquals("2", guest.player.media?.episodeKey)
        assertFalse(host.ui.detached)
        assertTrue(host.player.playing && guest.player.playing)
    }

    @Test fun `a guest on their own is left alone until they rejoin`() = runTest {
        val host = peer("host", media = media("1"))
        val guest = peer("guest")
        host.session.host(ControlMode.HostOnly); runCurrent(); guest.session.join(); wait(3000)
        host.session.play(); wait(3000)
        guest.player.opened.clear()
        guest.session.detach(pause = false); guest.player.media = media("own"); guest.player.playing = true; wait(1000)
        host.session.seek(50_000); wait(10_000)
        host.session.changeEpisode(media("2")); wait(10_000)
        assertEquals(emptyList(), guest.player.opened)
        assertTrue(guest.player.playing, "their own video plays on")
        guest.session.rejoin(); wait(5000)
        assertEquals(listOf("2"), guest.player.opened)
        assertNear(host.player.positionMs(), guest.player.positionMs(), 300, "rejoined in sync")
    }

    @Test fun `leaving while the room's video is still opening cancels it`() = runTest {
        val host = peer("host", media = media("1"))
        val guest = peer("guest")
        guest.player.openDelayMs = 5000
        host.session.host(); runCurrent(); guest.session.join(); wait(2000)
        guest.session.detach(); wait(20_000)
        assertEquals(emptyList(), guest.player.opened)
    }

    @Test fun `a member who may control and opens a video while away brings the room along`() = runTest {
        val host = peer("host", media = media("1"))
        val guest = peer("guest")
        host.session.host(ControlMode.Everyone); runCurrent(); guest.session.join(); wait(3000)
        guest.session.detach(); guest.player.media = null; wait(1000)
        guest.player.opened.clear()
        guest.session.changeEpisode(media("2")); wait(5000)
        assertEquals("2", host.player.media?.episodeKey)
        assertEquals(listOf("2"), guest.player.opened)
        assertFalse(guest.ui.detached)
        assertTrue(guest.player.playing)
    }

    @Test fun `a party can start without a video, its first one plays from the start however slow it opens`() = runTest {
        val host = peer("host")
        val guest = peer("guest", media = media("own"))
        guest.player.playing = true
        host.session.host(ControlMode.HostOnly); runCurrent(); guest.session.join(); wait(10_000)
        assertTrue(guest.player.playing, "an empty room touches nobody's player")
        assertEquals(0, guest.player.seeks)
        guest.session.leave(); wait(1000)
        host.player.openDelayMs = 40_000
        host.session.changeEpisode(media("1")); wait(42_000)
        assertTrue(host.player.playing)
        assertTrue(host.player.positionMs() < 3000, "did not skip the time it took to open")
    }

    @Test fun `a party starts at the host's remembered speed and keeps it for the next episode`() = runTest {
        val host = peer("host", media = media("1"))
        val guest = peer("guest")
        host.session.host(ControlMode.HostOnly, speed = 1.25); runCurrent(); guest.session.join(); wait(3000)
        host.session.play(); wait(5000)
        assertEquals(1.25, host.player.curSpeed)
        assertEquals(1.25, guest.ui.room.speed)
        host.session.changeEpisode(media("2")); wait(8000)
        assertEquals(1.25, host.ui.room.speed)
        assertNear(host.player.positionMs(), guest.player.positionMs(), 300, "in sync at that speed")
    }

    @Test fun `the host's source reaches guests without reopening or moving anything`() = runTest {
        val host = peer("host", media = media("1").copy(sourceName = null))
        val guest = peer("guest")
        host.session.host(ControlMode.HostOnly); runCurrent(); guest.session.join(); wait(3000)
        host.session.play(); wait(3000)
        val opened = guest.player.opened.size; val seeks = guest.player.seeks; val seq = host.ui.room.seq
        host.session.setSource(media("other").copy(sourceName = "X")); wait(1000)
        assertNull(guest.ui.room.media?.sourceName, "not what the room plays")
        guest.session.setSource(media("1").copy(sourceName = "G")); wait(1000)
        assertNull(host.ui.room.media?.sourceName, "only the host's counts")
        host.session.setSource(media("1").copy(sourceName = "Server B")); wait(1000)
        assertEquals("Server B", guest.ui.room.media?.sourceName)
        assertEquals(listOf(opened, seeks), listOf(guest.player.opened.size, guest.player.seeks))
        assertEquals(seq, host.ui.room.seq)
        assertTrue(guest.player.playing)
    }

    @Test fun `a guest that cannot open the episode is told and not waited for`() = runTest {
        val host = peer("host", media = media("1"))
        val guest = peer("guest")
        guest.player.canOpen = false
        host.session.host(); runCurrent(); guest.session.join(); wait(3000)
        assertTrue(guest.events.any { it is PartyEvent.NoSource })
        host.session.play(); wait(3000)
        host.session.seek(50_000); wait(2000)
        assertTrue(host.player.playing, "seek barrier skipped the member without a source")
    }

    @Test fun `with real network delay, play still starts on the same frame`() = runTest {
        relay = InMemoryRelay(latencyMs = 150, scope = backgroundScope)
        val host = peer("host", media = media("1"))
        val guest = peer("guest", skewMs = -3_000)
        host.session.host(); runCurrent(); guest.session.join(); wait(6000)
        host.session.play(); wait(300)
        assertFalse(host.player.playing, "host waits for the scheduled start too")
        wait(5000)
        assertNear(host.player.positionMs(), guest.player.positionMs(), 15, "scheduled start absorbed 150 ms of delay")
        host.session.pause(); wait(1000)
        assertNear(host.player.positionMs(), guest.player.positionMs(), 40, "a late-arriving pause lands on the host's frame")
        guest.session.pause(); wait(1000); guest.session.play(); wait(5000)
        assertNear(host.player.positionMs(), guest.player.positionMs(), 15, "also when a guest presses play")
    }

    @Test fun `chat and reactions reach everyone`() = runTest {
        val host = peer("host", media = media("1"))
        val guest = peer("guest")
        host.session.host(); runCurrent(); guest.session.join(); wait(3000)
        guest.session.chat("  hi all  "); guest.session.react("🔥"); wait(500)
        assertTrue(host.events.contains(PartyEvent.ChatLine("guest", "hi all", self = false)))
        assertTrue(host.events.contains(PartyEvent.Reaction("guest", "🔥")))
    }

    @Test fun `frames from another room are ignored`() = runTest {
        val host = peer("host", media = media("1"))
        host.session.host(); runCurrent()
        val other = PartyKey.random()
        relay.connect().send(other.seal(PartyCodec.encode(Hello("intruder", "Mallory", ""))))
        wait(1000)
        assertEquals(listOf("host"), host.ui.members.map { it.id })
    }

    @Test fun `a short host stall moves the room timeline to the host's video`() = runTest {
        val host = peer("host", media = media("1"))
        val guest = peer("guest")
        host.session.host(); runCurrent(); guest.session.join(); wait(3000)
        host.session.play(); wait(5000)
        host.player.stall(1000); wait(1200) // under the 1.5 s "ignore" limit: the room does not wait
        assertTrue(host.player.playing && !host.ui.room.waiting)
        wait(40_000)
        assertNear(host.player.positionMs(), host.ui.room.positionAt(testScheduler.currentTime), 100, "timeline follows the host's video")
        assertNear(host.player.positionMs(), guest.player.positionMs(), 150, "guest is with the host, not with the old timeline")
    }

    @Test fun `a guest's own seek is not undone while the host's answer is on its way`() = runTest {
        relay = InMemoryRelay(latencyMs = 300, scope = backgroundScope)
        val host = peer("host", media = media("1"))
        val guest = peer("guest")
        host.session.host(); runCurrent(); guest.session.join(); wait(6000)
        host.session.play(); wait(8000)
        guest.player.seekLog.clear()
        guest.session.seek(300_000); wait(5000)
        assertTrue(guest.player.seekLog.all { it >= 299_000 }, "no seek back to the old position: ${guest.player.seekLog}")
        assertNear(300_000, host.player.positionMs(), 6000, "host followed")
    }

    @Test fun `an optimistic action the host drops snaps back to the room`() = runTest {
        val host = peer("host", config = PartyConfig(maxRequestsPerSecond = 0), media = media("1")) // drops every request
        val guest = peer("guest")
        host.session.host(); runCurrent(); guest.session.join(); wait(3000)
        host.session.play(); wait(3000)
        guest.session.pause(); wait(500)
        assertFalse(guest.player.playing, "paused locally at once")
        wait(3000)
        assertTrue(guest.player.playing, "no answer: back with the room")
        assertNear(host.player.positionMs(), guest.player.positionMs(), 300, "in sync")
    }

    @Test fun `a guest with a wildly different clock joins a playing room without wild seeks`() = runTest {
        val host = peer("host", media = media("1"))
        val guest = peer("guest", skewMs = 3 * 3600_000L) // monotonic clocks: hours apart is normal
        host.session.host(); runCurrent()
        host.session.play(); wait(60_000)
        guest.session.join(); wait(10_000)
        assertNear(host.player.positionMs(), guest.player.positionMs(), 300, "in sync")
        assertTrue(guest.player.seekLog.all { abs(it - 62_000) < 10_000 }, "only sensible seeks: ${guest.player.seekLog}")
    }

    @Test fun `requests from non-members and replayed frames are ignored`() = runTest {
        val host = peer("host", media = media("1"))
        val guest = peer("guest")
        val sniffed = ArrayList<ByteArray>()
        val tap = relay.connect()
        backgroundScope.launch { tap.incoming.collect { sniffed += it } }
        host.session.host(); runCurrent(); guest.session.join(); wait(3000) // the tap records everything, Hello included
        host.session.play(); wait(3000)

        tap.send(key.seal(PartyCodec.encode(Request("stranger", Action.Pause, baseSeq = 99), 1))); wait(1000)
        assertTrue(host.player.playing, "someone with the key but not in the room cannot control it")

        guest.session.pause(); wait(1000)
        assertFalse(host.player.playing)
        host.session.play(); wait(3000)
        assertTrue(host.player.playing)
        sniffed.toList().forEach { tap.send(it) }; wait(1000) // the whole stream again: Hello first, then the pause
        assertTrue(host.player.playing, "replayed pause ignored")
    }

    @Test fun `no bogus host-change toast when a heartbeat roster beats the welcome`() = runTest {
        relay = InMemoryRelay(latencyMs = 150, scope = backgroundScope)
        val host = peer("host", media = media("1"))
        val guest = peer("guest")
        host.session.host(); wait(4900)
        guest.session.join(); wait(3000) // hello lands ~5050, the heartbeat roster sent at 5000 reaches the guest first
        assertEquals("host", guest.ui.hostId)
        assertFalse(guest.events.any { it is PartyEvent.Toast && "is now the host" in it.text }, guest.events.toString())
    }

    @Test fun `leaving cancels a pending scheduled start and restores the own speed`() = runTest {
        val host = peer("host", media = media("1"))
        val guest = peer("guest")
        host.player.curSpeed = 1.25
        host.session.host(); runCurrent(); guest.session.join(); wait(3000)
        assertEquals(1.0, host.player.curSpeed, "speed is room state in a party")
        host.session.play(); wait(100) // starts 400 ms from now
        host.session.leave(); wait(2000)
        assertFalse(host.player.playing, "nothing starts after leaving")
        assertEquals(1.25, host.player.curSpeed)
    }

    @Test fun `a player that throws does not stop the session`() = runTest {
        val host = peer("host", media = media("1"))
        val guest = peer("guest")
        host.session.host(); runCurrent(); guest.session.join(); wait(3000)
        guest.player.failNextPlay = true
        host.session.play(); wait(5000)
        host.session.pause(); wait(1000)
        host.session.play(); wait(5000)
        assertTrue(guest.player.playing, "still following after the failure")
        assertNear(host.player.positionMs(), guest.player.positionMs(), 300, "in sync")
    }
}
