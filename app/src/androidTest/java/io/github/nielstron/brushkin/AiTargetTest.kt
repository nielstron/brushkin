package io.github.nielstron.brushkin

import android.graphics.Color
import android.graphics.Path
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.nielstron.brushkin.engine.Engine
import io.github.nielstron.brushkin.engine.Layer
import io.github.nielstron.brushkin.engine.SelectMode
import io.github.nielstron.brushkin.engine.Stack
import io.github.nielstron.brushkin.engine.TiledBitmap
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/** What the AI tools are shown: the active layer by itself, or the whole image. */
@RunWith(AndroidJUnit4::class)
class AiTargetTest {
    /** Red everywhere under a half-transparent layer that is blue on its left half; the blue layer is active. */
    private suspend fun twoLayers() = Engine().also { e ->
        val red = Layer(name = "Red", pixels = TiledBitmap.fromPixels(IntArray(64 * 32) { Color.RED }, 64, 32))
        val blue = Layer(name = "Blue", opacity = 0.5f, pixels = TiledBitmap.fromPixels(IntArray(64 * 32) { if (it % 64 < 32) Color.BLUE else 0 }, 64, 32))
        e.openStack(Stack(64, 32, listOf(red, blue), blue.id), "test").join()
    }

    @Test fun layerImageLeavesOutOtherLayersAndOpacity() = runBlocking {
        val e = twoLayers()
        try {
            val layer = e.layerImage(Color.WHITE)
            assertEquals(Color.BLUE, layer.getPixel(10, 10))
            assertEquals(Color.WHITE, layer.getPixel(50, 10))
            assertEquals(Color.RED, e.flattened(Color.WHITE).getPixel(50, 10))
        } finally { e.shutdown() }
    }

    @Test fun cutoutComesFromTheSameSource() = runBlocking {
        val e = twoLayers()
        try {
            e.select(Path().apply { addRect(16f, 8f, 48f, 24f, Path.Direction.CW) }, SelectMode.REPLACE, false, 0f, "Rect").join()
            val layer = e.selectionCutout(1024, layerOnly = true)!!.first
            assertEquals(Color.BLUE, layer.getPixel(4, 8))
            assertEquals(0, layer.getPixel(28, 8))
            assertEquals(Color.RED, e.selectionCutout(1024)!!.first.getPixel(28, 8))
        } finally { e.shutdown() }
    }
}
