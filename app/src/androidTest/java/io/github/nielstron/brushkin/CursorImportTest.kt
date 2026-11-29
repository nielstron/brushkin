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
class CursorImportTest {
    @Test fun abbreviatedImageLengthKeepsBothCursorMasks() {
        val data = InstrumentationRegistry.getInstrumentation().context.assets
            .open("decoder/short-resource-length.cur").use { it.readBytes() }
        val original = data.copyOf()
        val raster = ImageImport.firstFrame(data)
        try {
            assertEquals(2, raster.bitmap.width)
            assertEquals(2, raster.bitmap.height)
            val pixels = IntArray(4)
            raster.bitmap.getPixels(pixels, 0, 2, 0, 0, 2, 2)
            assertArrayEquals(intArrayOf(Color.rgb(64, 48, 32), Color.rgb(192, 176, 160), 0, 0), pixels)
            assertArrayEquals(original, data)
        } finally {
            raster.bitmap.recycle()
        }
    }
}
