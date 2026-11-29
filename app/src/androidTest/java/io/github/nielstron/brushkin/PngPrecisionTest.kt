package io.github.nielstron.brushkin

import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.nielstron.brushkin.export.ImageImport
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PngPrecisionTest {
    // Four equal-width linear grayscale bands: 254, 255 (the tRNS key), 511, 4096.
    // The first two have the same high byte but only the second is transparent.
    private fun chart() = InstrumentationRegistry.getInstrumentation().context.assets
        .open("decoder/linear-gray16-trns.png").use { it.readBytes() }

    private fun checkBands(bitmap: Bitmap) {
        val bandWidth = bitmap.width / 4
        for ((index, gray) in listOf(13, null, 22, 71).withIndex()) {
            val pixel = bitmap.getPixel(index * bandWidth + bandWidth / 2, bitmap.height / 2)
            if (gray == null) {
                assertEquals("transparent band", 0, Color.alpha(pixel))
            } else {
                assertEquals("band $index alpha", 255, Color.alpha(pixel))
                assertEquals("band $index intensity", gray.toDouble(), Color.red(pixel).toDouble(), 1.0)
                assertEquals("band $index green", Color.red(pixel), Color.green(pixel))
                assertEquals("band $index blue", Color.red(pixel), Color.blue(pixel))
            }
        }
    }

    @Test fun openAppliesGammaBeforeQuantizingAndMatchesTransparencyAtSourcePrecision() {
        val document = ImageImport.open(chart(), "gray.png")
        val pixels = document.stack.layers.single().pixels.toBitmap()
        try {
            assertEquals(16, pixels.width)
            assertEquals(4, pixels.height)
            checkBands(pixels)
        } finally {
            pixels.recycle()
        }
    }

    @Test fun paletteIsConvertedToSrgbBeforeApplyingPartialTransparency() {
        val data = InstrumentationRegistry.getInstrumentation().context.assets
            .open("decoder/linear-palette.png").use { it.readBytes() }
        val bitmap = ImageImport.firstFrame(data).bitmap
        try {
            val translucent = bitmap.getPixel(0, 0)
            val opaque = bitmap.getPixel(1, 0)
            // Both palette entries encode linear RGB (12, 12, 3) at different alpha levels.
            assertEquals(116, Color.alpha(translucent))
            assertEquals(255, Color.alpha(opaque))
            for (pixel in listOf(translucent, opaque)) {
                assertEquals(61.0, Color.red(pixel).toDouble(), 2.0)
                assertEquals(61.0, Color.green(pixel).toDouble(), 2.0)
                assertEquals(28.0, Color.blue(pixel).toDouble(), 2.0)
            }
            assertEquals(0, Color.alpha(bitmap.getPixel(2, 0)))
            assertEquals(192, Color.alpha(bitmap.getPixel(3, 0)))
        } finally {
            bitmap.recycle()
        }
    }

    @Test fun boundedInsertRetainsShadowsAndSourceDimensions() {
        val preview = ImageImport.firstFrame(chart(), maxDim = 16, maxPixels = 16)
        try {
            assertEquals(16, preview.originalWidth)
            assertEquals(4, preview.originalHeight)
            assertEquals(8, preview.bitmap.width)
            assertEquals(2, preview.bitmap.height)
            checkBands(preview.bitmap)
        } finally {
            preview.bitmap.recycle()
        }
    }
}
