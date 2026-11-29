package io.github.nielstron.brushkin

import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.nielstron.brushkin.export.ImageImport
import io.github.nielstron.brushkin.export.NativeExport
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WebpOrientationTest {
    private fun asset(name: String) =
        InstrumentationRegistry.getInstrumentation().context.assets.open("decoder/$name")

    private data class Frame(val width: Int, val height: Int, val argb: IntArray)

    @Test fun staticWebpDisplaysEveryExifOrientation() {
        // The 19×11 lossless fixture was generated with this asymmetric color pattern.
        val frame = Frame(19, 11, IntArray(19 * 11) { index ->
            val x = index % 19
            val y = index / 19
            Color.rgb((19*x + 5*y) % 256, (31*x + 17*y) % 256, (7*x + 47*y) % 256)
        })
        checkOrientations("orientation-pattern.webp", listOf(frame))
    }

    @Test fun animatedWebpOrientsEachCompositedFrameAndKeepsPlayback() {
        val frames = (0 until 4).map { index ->
            val bitmap = asset("webp-$index.png").use { BitmapFactory.decodeStream(it) }
            try {
                val argb = IntArray(bitmap.width * bitmap.height)
                bitmap.getPixels(argb, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                Frame(bitmap.width, bitmap.height, argb)
            } finally {
                bitmap.recycle()
            }
        }
        checkOrientations("disposal.webp", frames, durations = listOf(120, 250, 70, 180))
    }

    private fun checkOrientations(filename: String, frames: List<Frame>, durations: List<Int> = emptyList()) {
        val webp = asset(filename).use { it.readBytes() }
        for (tag in 1..8) for (prefixed in listOf(false, true)) {
            val label = "$filename orientation $tag, prefixed=$prefixed"
            // Little-endian TIFF with one SHORT (Orientation) in IFD0.
            val tiff = byteArrayOf(73, 73, 42, 0, 8, 0, 0, 0, 1, 0, 18, 1, 3, 0, 1, 0, 0, 0,
                tag.toByte(), 0, 0, 0, 0, 0, 0, 0)
            val exif = if (prefixed) "Exif\u0000\u0000".toByteArray() + tiff else tiff
            val data = NativeExport.webpMetadata(webp, exif, null, null)
            val original = data.copyOf()
            val doc = ImageImport.open(data, filename)
            val stack = doc.stack
            val first = frames.first()
            val width = if (tag >= 5) first.height else first.width
            val height = if (tag >= 5) first.width else first.height
            assertEquals("$label document width", width, doc.originalWidth)
            assertEquals("$label document height", height, doc.originalHeight)
            assertEquals("$label canvas width", width, stack.width)
            assertEquals("$label canvas height", height, stack.height)
            assertEquals("$label frame count", frames.size, stack.layers.size)
            assertFalse("$label metadata warning", doc.metadataWarning)
            assertArrayEquals("$label TIFF metadata", tiff, stack.exportMetadata.exif)
            assertArrayEquals("$label source bytes", original, data)
            if (tag == 6) {
                val preview = ImageImport.firstFrame(data, maxDim = 10)
                try {
                    assertEquals("$label preview original width", width, preview.originalWidth)
                    assertEquals("$label preview original height", height, preview.originalHeight)
                    assertEquals("$label preview width", 10 * width / height, preview.bitmap.width)
                    assertEquals("$label preview height", 10, preview.bitmap.height)
                } finally {
                    preview.bitmap.recycle()
                }
            }
            if (durations.isNotEmpty()) assertEquals("$label plays", 3, stack.exportMetadata.animationLoops)
            for ((index, frame) in frames.withIndex()) {
                val layer = stack.layers[index]
                if (durations.isNotEmpty()) {
                    assertEquals("$label frame timing", "Frame ${index + 1} (${durations[index]}ms) (replace)", layer.name)
                }
                assertEquals("$label frame width", width, layer.pixels.width)
                assertEquals("$label frame height", height, layer.pixels.height)
                val oriented = IntArray(width * height) { offset ->
                    val x = offset % width
                    val y = offset / width
                    val (sx, sy) = when (tag) {
                        1 -> x to y
                        2 -> frame.width - 1 - x to y
                        3 -> frame.width - 1 - x to frame.height - 1 - y
                        4 -> x to frame.height - 1 - y
                        5 -> y to x
                        6 -> y to frame.height - 1 - x
                        7 -> frame.width - 1 - y to frame.height - 1 - x
                        else -> frame.width - 1 - y to x
                    }
                    frame.argb[sy * frame.width + sx]
                }
                assertArrayEquals("$label frame $index pixels", oriented, layer.pixels.toPixels())
            }
        }
    }
}
