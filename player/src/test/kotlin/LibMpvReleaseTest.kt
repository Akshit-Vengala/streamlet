package cloudstream.desktop.player

import com.sun.jna.Memory
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.*

class LibMpvReleaseTest {
    @Test fun `release waits for a call in progress, then nothing reaches mpv`() {
        val calls = CopyOnWriteArrayList<String>()
        val inCall = CountDownLatch(1); val finish = CountDownLatch(1)
        val handle = Memory(64).apply { clear() } // also serves as the "no event" reply
        val api = Proxy.newProxyInstance(MpvApi::class.java.classLoader, arrayOf(MpvApi::class.java)) { _, m, a ->
            if (a?.getOrNull(1) == "slow") { inCall.countDown(); finish.await(10, TimeUnit.SECONDS) }
            calls += m.name + (if (a?.getOrNull(1) == "slow") ":slow" else "")
            when (m.returnType) {
                Int::class.javaPrimitiveType -> 0
                Long::class.javaPrimitiveType -> 0L
                else -> if (m.name == "mpv_create" || m.name == "mpv_wait_event") handle else null
            }
        } as MpvApi
        val p = LibMpvPlayer(api)
        p.start()
        val reader = thread { p.property("slow") }
        assertTrue(inCall.await(5, TimeUnit.SECONDS))
        val releaser = thread { p.release() }
        releaser.join(300)
        assertTrue(releaser.isAlive, "still waiting for the call")
        assertFalse("mpv_terminate_destroy" in calls)
        finish.countDown(); reader.join(5000); releaser.join(5000)
        assertEquals("mpv_terminate_destroy", calls.last())
        p.release(); p.stop(); p.pause(); p.start()
        assertNull(p.property("pause"))
        assertEquals("mpv_terminate_destroy", calls.last(), "nothing after it, and only once")
        assertEquals(1, calls.count { it == "mpv_terminate_destroy" })
    }

    @Test fun `the log says what the sound is doing`() {
        assumeTrue(System.getProperty("cloudstream.mpv.tests") == "true" && MpvLocator.findDll() != null)
        val wav = java.io.File.createTempFile("tone", ".wav")
        val pcm = ByteArray(44_100 * 2 * 8) // 8 s of mono 16-bit silence
        javax.sound.sampled.AudioSystem.write(javax.sound.sampled.AudioInputStream(pcm.inputStream(),
            javax.sound.sampled.AudioFormat(44_100f, 16, 1, true, false), pcm.size / 2L), javax.sound.sampled.AudioFileFormat.Type.WAVE, wav)
        val lines = CopyOnWriteArrayList<String>(); val seen = CountDownLatch(1)
        val h = object : java.util.logging.Handler() {
            override fun publish(r: java.util.logging.LogRecord) { if (r.message.startsWith("Audio: ")) { lines += r.message; seen.countDown() } }
            override fun flush() {}
            override fun close() {}
        }
        val log = java.util.logging.Logger.getLogger("streamlet.mpv").apply { addHandler(h) }
        val mute = System.setProperty("cloudstream.mpv.mute", "true") // never make noise on the user's machine
        val p = LibMpvPlayer(renderMode = true)
        try {
            p.open(cloudstream.desktop.contracts.PlaybackSource(wav.absolutePath, emptyMap(), null, false, false, emptyList()))
            assertTrue(seen.await(15, TimeUnit.SECONDS), "logged")
            println(lines)
            assertContains(lines.single(), "of 1, pcm_s16le 1 ch"); assertContains(lines.single(), "MUTED")
        } finally {
            p.release(); log.removeHandler(h); wav.delete()
            if (mute == null) System.clearProperty("cloudstream.mpv.mute") else System.setProperty("cloudstream.mpv.mute", mute)
        }
    }

    @Test fun `released players leave no render thread behind`() {
        assumeTrue(System.getProperty("cloudstream.mpv.tests") == "true" && MpvLocator.findDll() != null)
        fun renderThreads() = Thread.getAllStackTraces().keys.count { it.name == "mpv-render" }
        val before = renderThreads()
        val players = List(4) { LibMpvPlayer(renderMode = true).apply { setRenderSize(640, 360); start() } }
        assertEquals(before + 4, renderThreads())
        players.forEach { it.release() }
        assertEquals(before, renderThreads())
    }
}
