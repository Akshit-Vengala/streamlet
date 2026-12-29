package cloudstream.desktop.app

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.unit.dp
import cloudstream.desktop.app.ui.ImageCache
import cloudstream.desktop.app.ui.RemoteImage
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Color
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import org.jetbrains.skia.Surface
import java.net.InetSocketAddress
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ImageCacheTest {
    private fun red(w: Int, h: Int): Image = Surface.makeRasterN32Premul(w, h).run { canvas.clear(Color.RED); makeImageSnapshot() }
    private val ImageCache.Entry.freed get() = bmp!!.asSkiaBitmap().isClosed

    @Test fun `artwork pushed out is freed at once, or when it leaves the screen`() {
        fun add(i: Int) = ImageCache.put("evict-$i", red(1024, 1024).toComposeImageBitmap()) // 4 MB each, budget 64 MB
        val onScreen = add(0)
        val gone = add(1).also(ImageCache::release)
        assertFalse(gone.freed)
        val rest = (2..20).map(::add)
        assertTrue(gone.freed)
        assertFalse(onScreen.freed)
        ImageCache.release(onScreen)
        assertTrue(onScreen.freed)
        assertFalse(rest.last().freed)
        rest.forEach(ImageCache::release)
    }

    /** Far more artwork than the cache holds, there and back: what is on screen is always drawn, never a freed picture. */
    @Test fun `scrolling past the budget keeps drawing`() = runBlocking {
        val png = red(240, 360).encodeToData(EncodedImageFormat.PNG)!!.bytes
        val pool = Executors.newFixedThreadPool(8)
        val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = pool
            createContext("/") { ex -> ex.sendResponseHeaders(200, png.size.toLong()); ex.responseBody.use { it.write(png) } }
            start()
        }
        var page by mutableStateOf(0)
        val scene = ImageComposeScene(600, 300, coroutineContext = coroutineContext) {
            Column { repeat(3) { y -> Row { repeat(10) { x ->
                RemoteImage("http://127.0.0.1:${http.address.port}/${page * 30 + y * 10 + x}", Modifier.size(60.dp, 100.dp))
            } } } }
        }
        try {
            var t = 0L
            var seen = emptyList<String>()
            for (p in (0..9) + (8 downTo 0)) {
                page = p
                val drawn = withTimeoutOrNull(5_000) {
                    while (true) {
                        val shot = Bitmap.makeFromImage(scene.render(t)); t += 16_000_000
                        val colors = (0 until 30).map { shot.getColor(it % 10 * 60 + 30, it / 10 * 100 + 50) }
                        seen = colors.map(Integer::toHexString)
                        // Not exactly red: the copies kept on disk are JPEGs.
                        if (colors.all { Color.getR(it) > 245 && Color.getG(it) < 10 && Color.getB(it) < 10 }) break
                        delay(5)
                    }
                }
                assertNotNull(drawn, "page $p: $seen")
            }
        } finally { scene.close(); http.stop(0); pool.shutdown() }
    }
}
