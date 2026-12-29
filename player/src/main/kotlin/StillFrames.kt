package cloudstream.desktop.player

import cloudstream.desktop.contracts.PlaybackSource
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO

/**
 * Small pictures of [src] at the seconds [at], read by a libmpv of its own: no window, no sound. Given to [each] until that
 * says false, or [timeoutMs] is over. False when the source couldn't be opened. Blocking, can be interrupted.
 */
fun stillFrames(src: PlaybackSource, at: List<Double>, timeoutMs: Long = 12_000, each: (BufferedImage) -> Boolean): Boolean {
    val api = MpvApi.load()
    val mpv = api.mpv_create() ?: return false
    val file = File.createTempFile("still", ".jpg")
    val end = System.currentTimeMillis() + timeoutMs
    /** Until a frame is there after opening or seeking; false = there won't be one. */
    fun shown(): Boolean {
        while (System.currentTimeMillis() < end) {
            if (Thread.interrupted()) throw InterruptedException()
            when (api.mpv_wait_event(mpv, 0.1).getInt(0)) { EVENT_PLAYBACK_RESTART -> return true; EVENT_END_FILE -> return false }
        }
        return false
    }
    try {
        // Little read-ahead and the smallest variant: only a few seconds are looked at.
        val options = MpvOptions.map(src.copy(startMs = 0)).options + mapOf("vo" to "null", "audio" to "no", "sub" to "no", "pause" to "yes", "ytdl" to "no",
            "vf" to "scale=160:-2", "hls-bitrate" to "min", "cache-secs" to "2", "demuxer-max-bytes" to "4MiB", "vd-lavc-threads" to "2")
        options.forEach { (k, v) -> api.mpv_set_option_string(mpv, k, v) }
        if (api.mpv_initialize(mpv) < 0) return false
        api.mpv_command(mpv, arrayOf("loadfile", src.url, null))
        if (!shown()) return false
        for (t in at) {
            if (api.mpv_command(mpv, arrayOf("seek", "$t", "absolute+exact", null)) < 0 || !shown()) continue
            if (api.mpv_command(mpv, arrayOf("screenshot-to-file", file.absolutePath, "video", null)) < 0) continue
            if (!each(ImageIO.read(file) ?: continue)) break
        }
        return true
    } finally {
        api.mpv_terminate_destroy(mpv)
        file.delete()
    }
}

private const val EVENT_END_FILE = 7
private const val EVENT_PLAYBACK_RESTART = 21
