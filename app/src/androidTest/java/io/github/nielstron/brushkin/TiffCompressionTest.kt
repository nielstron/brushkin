package io.github.nielstron.brushkin

import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.nielstron.brushkin.export.ImageImport
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TiffCompressionTest {
    // The same six-color chart, stored in one LZMA2 or lossless WebP strip.
    @Test fun lzmaAndWebpStripsPreserveTheDisplayPixels() {
        val expected = intArrayOf(Color.RED, Color.GREEN, Color.BLUE, Color.CYAN, Color.MAGENTA, Color.YELLOW)
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        for (filename in listOf("grid-lzma.tif", "grid-webp.tif")) {
            val bytes = assets.open("tiff/$filename").use { it.readBytes() }
            val image = ImageImport.open(bytes, filename).stack
            assertEquals(filename, 3, image.width)
            assertEquals(filename, 2, image.height)
            assertArrayEquals(filename, expected, image.layers.single().pixels.readRows(0, 2))
        }
    }
}
