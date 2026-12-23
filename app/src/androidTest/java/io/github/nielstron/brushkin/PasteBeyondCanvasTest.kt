package io.github.nielstron.brushkin

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Rect
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.nielstron.brushkin.engine.Engine
import io.github.nielstron.brushkin.engine.LayerExtent
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/** A pasted image placed partly off the canvas keeps the off-canvas part (layers can be larger than the image). */
@RunWith(AndroidJUnit4::class)
class PasteBeyondCanvasTest {
    @Test fun placedImageKeepsWhatLiesBeyondTheCanvas() = runBlocking {
        val engine = Engine()
        try {
            engine.newDocument(100, 80, Color.WHITE).join()
            val image = Bitmap.createBitmap(200, 50, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
            val at = Matrix().apply { setTranslate(-50f, 10f) }
            engine.placeFloating(image, "Pasted Layer", matrix = at).join()
            engine.commitFloating(Matrix(at), "Paste").join()

            val layer = engine.stack.active!!
            assertEquals("Pasted Layer", layer.name)
            assertEquals(Rect(-50, 10, 150, 60), LayerExtent.bounds(layer))
            // Moving it back shows the part that was off the canvas.
            val (px, _) = LayerExtent.transform(layer, Matrix().apply { setTranslate(50f, 0f) }, 100, 80)
            assertEquals(Color.RED, px.toPixels()[30 * 100 + 10])
        } finally {
            engine.shutdown()
        }
    }
}
