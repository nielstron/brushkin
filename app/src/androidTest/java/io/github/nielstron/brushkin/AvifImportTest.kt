package io.github.nielstron.brushkin

import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.nielstron.brushkin.export.ImageImport
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs

@RunWith(AndroidJUnit4::class)
class AvifImportTest {
    @Test fun croppedRotatedMirroredAvifPreservesAlphaInDocumentAndPreview() {
        val bytes = InstrumentationRegistry.getInstrumentation().context.assets
            .open("decoder/alpha-transformed.avif").use { it.readBytes() }
        val original = bytes.clone()
        val document = ImageImport.open(bytes, "portrait.avif")

        // The 64×48 quadrant chart has a 48×32 crop at (8,6), then a quarter-turn
        // counterclockwise and a horizontal mirror. The displayed boundaries are x=14 and y=24.
        assertEquals(32, document.stack.width)
        assertEquals(48, document.stack.height)
        assertFalse(document.metadataWarning)
        val pixels = document.stack.layers.single().pixels.toPixels()
        for (y in 0 until 48) for (x in 0 until 32) {
            val expected = expectedPixel(x, y)
            assertEquals("alpha at ($x,$y)", Color.alpha(expected), Color.alpha(pixels[y * 32 + x]))
        }

        val preview = ImageImport.firstFrame(bytes, maxDim = 24)
        try {
            assertEquals(32, preview.originalWidth)
            assertEquals(48, preview.originalHeight)
            assertEquals(16, preview.bitmap.width)
            assertEquals(24, preview.bitmap.height)
            for ((x, y) in listOf(4 to 4, 28 to 4, 4 to 38, 28 to 38)) {
                assertColor(expectedPixel(x, y), pixels[y * 32 + x])
                assertColor(expectedPixel(x, y), preview.bitmap.getPixel(x / 2, y / 2))
            }
        } finally {
            preview.bitmap.recycle()
        }
        assertArrayEquals(original, bytes)
    }

    // The supplied sRGB colors also match an independent avifdec reference to one RGB unit.
    private fun expectedPixel(x: Int, y: Int): Int = when {
        y < 24 && x < 14 -> Color.rgb(221, 188, 63)
        y < 24 -> Color.argb(96, 43, 170, 106)
        x < 14 -> Color.argb(192, 63, 89, 203)
        else -> Color.TRANSPARENT
    }

    private fun assertColor(expected: Int, actual: Int) {
        assertEquals(Color.alpha(expected), Color.alpha(actual))
        if (Color.alpha(expected) == 0) return
        for (shift in listOf(16, 8, 0)) {
            val delta = (expected ushr shift and 255) - (actual ushr shift and 255)
            assertTrue("expected %08x, got %08x".format(expected, actual), abs(delta) <= 4)
        }
    }
}
