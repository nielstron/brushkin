package io.github.nielstron.brushkin

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import androidx.lifecycle.ViewModelStore
import androidx.test.platform.app.InstrumentationRegistry
import io.github.nielstron.brushkin.engine.Layer
import io.github.nielstron.brushkin.engine.Stack
import io.github.nielstron.brushkin.engine.TiledBitmap
import io.github.nielstron.brushkin.ui.EditorViewModel
import io.github.nielstron.brushkin.ui.Tool
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Switching layers while a transform tool holds a layer: as in GIMP the tool follows the active
 * layer, and the pending transform is applied to the layer it was made on.
 */
class LayerSwitchTransformTest {
    private class TestApp(context: Context) : Application() {
        init { attachBaseContext(context) }
        override fun getSharedPreferences(name: String, mode: Int) =
            super.getSharedPreferences("layer-switch-test-$name", mode)
    }

    private val w = 200; private val h = 160

    private fun square(name: String, x: Int, y: Int, c: Int): Layer {
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        for (yy in y until y + 40) for (xx in x until x + 40) b.setPixel(xx, yy, c)
        return Layer(name = name, pixels = TiledBitmap.fromBitmap(b)).also { b.recycle() }
    }

    /** Move and Scale draw their handles from the active layer: the canvas must redraw when it changes. */
    @Test fun switchingLayersRedrawsTheCanvas() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        withContext(Dispatchers.Main) {
            val store = ViewModelStore()
            val vm = EditorViewModel(TestApp(context)).also { store.put("test", it) }
            val engine = vm.engine
            try {
                val bottom = square("Bottom", 120, 100, Color.BLUE)
                val top = square("Top", 20, 20, Color.RED)
                engine.openStack(Stack(w, h, listOf(bottom, top), top.id), "Layers").join()
                vm.selectTool(Tool.SCALE)
                engine.post {}.join()
                var redraws = 0
                engine.onInvalidate = { redraws++ }
                vm.selectLayer(bottom.id)
                engine.post {}.join()
                assertEquals(bottom.id, engine.stack.activeId)
                assertTrue("The canvas wasn't asked to redraw", redraws > 0)
            } finally {
                engine.onInvalidate = null
                store.clear()
            }
        }
    }

    @Test fun switchingLayersAppliesThePendingTransformAndMovesTheHandles() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        withContext(Dispatchers.Main) {
            val store = ViewModelStore()
            val vm = EditorViewModel(TestApp(context)).also { store.put("test", it) }
            val engine = vm.engine
            fun alpha(id: Long, x: Int, y: Int) = Color.alpha(engine.stack.find(id)!!.pixels.toPixels()[y * w + x])
            try {
                vm.selectTool(Tool.BRUSH)
                vm.changeTransformTarget(false)
                val bottom = square("Bottom", 120, 100, Color.BLUE)
                val top = square("Top", 20, 20, Color.RED)
                engine.openStack(Stack(w, h, listOf(bottom, top), top.id), "Layers").join()
                vm.selectTool(Tool.PERSPECTIVE)
                engine.post {}.join()
                assertEquals(top.id, engine.floating!!.targetLayerId)

                // Move the lifted top layer 50 px right (not applied yet), then pick the other layer.
                engine.floating!!.matrix.postTranslate(50f, 0f)
                vm.selectLayer(bottom.id)
                engine.post {}.join()

                assertEquals(bottom.id, engine.stack.activeId)
                assertEquals("The handles follow the active layer", bottom.id, engine.floating?.targetLayerId)
                // The move went into the top layer: its square left x 20..59 and now covers 70..109.
                assertEquals(0, alpha(top.id, 30, 30))
                assertEquals(255, alpha(top.id, 90, 30))
                assertEquals("Perspective", engine.info.value.undoNames.last())

                // Switching back with nothing changed adds no undo step and leaves the bottom layer alone.
                val undo = engine.info.value.undoNames
                vm.selectLayer(top.id)
                engine.post {}.join()
                assertEquals(top.id, engine.floating?.targetLayerId)
                assertEquals(undo, engine.info.value.undoNames)
                assertEquals(255, alpha(bottom.id, 130, 110))
            } finally {
                engine.cancelFloating().join()
                store.clear()
            }
        }
    }
}
