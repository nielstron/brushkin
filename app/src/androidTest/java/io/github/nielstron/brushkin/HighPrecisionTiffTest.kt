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
class HighPrecisionTiffTest {
    @Test fun grayscaleSampleRangesDisplayTheSameSixLevels() {
        // One odd-width ramp per page, stored as packed uint12, int16, int32 and float32.
        val file = InstrumentationRegistry.getInstrumentation().context.assets
            .open("tiff/sample-ranges.tif").use { it.readBytes() }
        val expected = intArrayOf(0, 1, 16, 64, 128, 255).map { Color.rgb(it, it, it) }.toIntArray()
        val stack = ImageImport.open(file, "sample-ranges.tif").stack
        assertEquals(3, stack.width)
        assertEquals(2, stack.height)
        assertEquals(4, stack.layers.size)
        for (layer in stack.layers) {
            assertArrayEquals(layer.name, expected, layer.pixels.readRows(0, 2))
        }
    }

    @Test fun associatedInksAndWhiteIsZeroGrayPreserveHalfTransparentColors() {
        val data = InstrumentationRegistry.getInstrumentation().context.assets
            .open("tiff/associated-colors.tif").use { it.readBytes() }
        // Rows show half-transparent cyan and magenta over nothing, then white and black.
        val layers = ImageImport.open(data, "associated-colors.tif").stack.layers.associateBy { it.name }
        val cmyk = layers.getValue("Page 1").pixels.readRows(0, 1)
        val whiteIsZero = layers.getValue("Page 2").pixels.readRows(0, 1)
        assertEquals(Color.argb(128, 0, 255, 255), cmyk[0])
        assertEquals(Color.argb(128, 255, 0, 255), cmyk[1])
        assertEquals(Color.argb(128, 255, 255, 255), whiteIsZero[0])
        assertEquals(Color.argb(128, 0, 0, 0), whiteIsZero[1])
    }
}
