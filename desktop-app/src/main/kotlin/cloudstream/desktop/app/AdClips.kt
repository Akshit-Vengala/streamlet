package cloudstream.desktop.app

import cloudstream.desktop.contracts.PlaybackSource
import cloudstream.desktop.player.stillFrames
import java.awt.image.BufferedImage

/**
 * Recordings with ads in the picture nearly all open with one of a few betting clips, the same ones for every film.
 * `ad-clips.txt` has the pictures of the first 14 seconds of those clips ([print], two per second).
 * shortcut: a fixed list of clips; add the new ones when sources with ads stop being recognised.
 */
object AdClips {
    /** Where to look: seconds from the start of a file. Clean ones show a studio logo or nothing there. */
    val LOOK_AT = listOf(3.0, 5.5, 8.0, 10.5, 13.0)
    /** So many of the 256 bits may differ. Seen: 0 to 35 for another copy of a clip, 77 and more for any other picture. */
    private const val SAME = 45

    private val known: List<LongArray> by lazy {
        AdClips::class.java.getResourceAsStream("/ad-clips.txt")!!.bufferedReader().readLines().filter { it.isNotBlank() && it[0] != '#' }
            .map { l -> LongArray(4) { l.substring(it * 16, it * 16 + 16).toULong(16).toLong() } }
    }

    /** Does [src] open with one of the clips? Null: could not be read (in time). Blocking, takes some seconds. */
    fun opensWithAd(src: PlaybackSource): Boolean? {
        var seen = 0; var found = 0
        // One matching picture can be chance, two are not.
        stillFrames(src, LOOK_AT) { seen++; if (isKnown(it)) found++; found < 2 }
        return if (found >= 2) true else if (seen == LOOK_AT.size) false else null
    }

    fun isKnown(picture: BufferedImage): Boolean = print(picture)?.let { p -> known.any { distance(p, it) <= SAME } } ?: false

    fun distance(a: LongArray, b: LongArray) = a.indices.sumOf { java.lang.Long.bitCount(a[it] xor b[it]) }

    /** 256 bits: where the picture gets darker from left to right, on a 17 x 16 grid without the black bars. Null: too dark or plain to tell. */
    fun print(img: BufferedImage): LongArray? {
        val w = img.width; val h = img.height
        val px = img.getRGB(0, 0, w, h, null, 0, w)
        fun light(x: Int, y: Int) = px[y * w + x].let { ((it shr 16 and 255) * 299 + (it shr 8 and 255) * 587 + (it and 255) * 114) / 1000 }
        // A small logo on a black bar doesn't make it part of the picture.
        val cols = (0 until w).filter { x -> (0 until h).count { light(x, it) > 24 } > h / 5 }
        val rows = (0 until h).filter { y -> (0 until w).count { light(it, y) > 24 } > w / 5 }
        if (cols.isEmpty() || rows.isEmpty()) return null
        val x0 = cols.first(); val y0 = rows.first(); val pw = cols.last() - x0 + 1; val ph = rows.last() - y0 + 1
        if (pw < 34 || ph < 32) return null
        val grid = Array(16) { r -> IntArray(17) { c ->
            var sum = 0; var n = 0
            for (y in y0 + r * ph / 16 until y0 + (r + 1) * ph / 16) for (x in x0 + c * pw / 17 until x0 + (c + 1) * pw / 17) { sum += light(x, y); n++ }
            sum / n
        } }
        if (grid.maxOf { it.max() } - grid.minOf { it.min() } < 50) return null
        val bits = LongArray(4)
        for (r in 0 until 16) for (c in 0 until 16) if (grid[r][c] > grid[r][c + 1]) bits[r / 4] = bits[r / 4] or (1L shl (r % 4 * 16 + c))
        return bits
    }
}
