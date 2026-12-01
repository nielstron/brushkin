package io.github.nielstron.brushkin

import android.content.ClipboardManager
import android.graphics.Color
import android.graphics.Path
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import io.github.nielstron.brushkin.engine.Layer
import io.github.nielstron.brushkin.engine.SelectMode
import io.github.nielstron.brushkin.engine.Stack
import io.github.nielstron.brushkin.engine.TiledBitmap
import io.github.nielstron.brushkin.ui.DocumentTab
import io.github.nielstron.brushkin.ui.EditorViewModel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class PastePlacementTest {
    @get:Rule val ui = editorComposeRule()

    private fun stack(w: Int, h: Int): Stack {
        val layer = Layer(name = "L", pixels = TiledBitmap.fromPixels(IntArray(w * h) { Color.GREEN }, w, h))
        return Stack(w, h, listOf(layer), layer.id)
    }

    /** A copy goes back in place in an image of the size it came from; in any other it's centered. */
    @Test fun copyPastesInPlaceOnlyInImagesOfItsSize() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val vm = ui.runOnUiThread { ViewModelProvider(ui.activity)[EditorViewModel::class.java] }
        ui.waitUntil(30_000) { !vm.startupLoading && ui.activity.hasWindowFocus() }
        val clipboard = app.getSystemService(ClipboardManager::class.java)
        val previous = ui.runOnIdle { clipboard.primaryClip?.getItemAt(0)?.uri }
        val opened = mutableListOf<DocumentTab>()
        fun paste(): FloatArray {
            ui.runOnIdle { vm.paste() }
            ui.waitUntil(10_000) { vm.engine.floating?.name == "Pasted Layer" && vm.importStatus == null }
            return vm.engine.floating!!.corners()
        }
        try {
            vm.tabs.open(stack(1200, 900), "Copy source").join()
            opened += vm.tabs.active
            val corner = Path().apply { addRect(800f, 600f, 1100f, 850f, Path.Direction.CW) }
            vm.engine.select(corner, SelectMode.REPLACE, false, 0f, "Rectangle Select").join()
            ui.runOnIdle { vm.copy() }
            ui.waitUntil(10_000) { ui.runOnIdle { clipboard.primaryClip?.getItemAt(0)?.uri.let { it != null && it != previous } } }

            val same = paste()
            assertEquals("Same image: where it was copied", 800f, same[0], 0.5f)
            assertEquals(600f, same[1], 0.5f)
            vm.engine.cancelFloating().join()

            vm.tabs.open(stack(1200, 900), "Same size").join()
            opened += vm.tabs.active
            val sameSize = paste()
            assertEquals("Another image of the same size: also where it was copied", 800f, sameSize[0], 0.5f)
            assertEquals(600f, sameSize[1], 0.5f)
            vm.engine.cancelFloating().join()

            vm.tabs.open(stack(400, 300), "Other size").join()
            opened += vm.tabs.active
            val other = paste()
            assertEquals("Another size: centered, not at the copy's old place", 200f, (other[0] + other[4]) / 2, 0.5f)
            assertEquals(150f, (other[1] + other[5]) / 2, 0.5f)
        } finally {
            vm.engine.cancelFloating().join()
            for (tab in opened) vm.tabs.close(tab).join()
            ui.runOnIdle { clipboard.clearPrimaryClip() }
        }
    }
}
