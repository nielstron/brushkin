package io.github.nielstron.brushkin

import android.app.Application
import android.content.Context
import android.graphics.Color
import android.graphics.Rect
import android.graphics.RectF
import android.os.SystemClock
import android.view.MotionEvent
import androidx.lifecycle.ViewModelStore
import androidx.test.platform.app.InstrumentationRegistry
import io.github.nielstron.brushkin.engine.SelectMode
import io.github.nielstron.brushkin.ui.CanvasView
import io.github.nielstron.brushkin.ui.EditorViewModel
import io.github.nielstron.brushkin.ui.Tool
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * A rectangle or ellipse selection stays editable after drawing (like GIMP): its handles resize it
 * and a drag inside moves it, all in the one undo step of the shape, until the next edit.
 */
class LiveSelectionShapeTest {
    private class TestApp(context: Context) : Application() {
        init { attachBaseContext(context) }
        override fun getSharedPreferences(name: String, mode: Int) =
            super.getSharedPreferences("live-selection-test-$name", mode)
    }

    /** Drags from doc ([x], [y]) to doc ([endX], [endY]) on the canvas. */
    private fun CanvasView.drag(x: Float, y: Float, endX: Float, endY: Float) {
        val start = SystemClock.uptimeMillis()
        fun send(action: Int, time: Long, docX: Float, docY: Float) {
            val p = floatArrayOf(docX, docY)
            viewMatrix.mapPoints(p)
            val event = MotionEvent.obtain(start, time, action, p[0], p[1], 0)
            try { onTouchEvent(event) } finally { event.recycle() }
        }
        send(MotionEvent.ACTION_DOWN, start, x, y)
        send(MotionEvent.ACTION_MOVE, start + 30, (x + endX) / 2, (y + endY) / 2)
        send(MotionEvent.ACTION_MOVE, start + 60, endX, endY)
        send(MotionEvent.ACTION_UP, start + 90, endX, endY)
    }

    private suspend fun until(check: () -> Boolean) = withTimeout(10_000) { while (!check()) delay(20) }

    private fun withEditor(test: suspend (EditorViewModel, CanvasView) -> Unit) = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        withContext(Dispatchers.Main) {
            val store = ViewModelStore()
            val vm = EditorViewModel(TestApp(context)).also { store.put("test", it) }
            try {
                vm.engine.newDocument(200, 160, Color.WHITE).join()
                vm.selectMode = SelectMode.REPLACE; vm.fromCenter = false; vm.cornerRadius = 0f; vm.feather = 0f
                val view = CanvasView(context, vm).apply {
                    layout(0, 0, 800, 640)
                    contentBounds = RectF(0f, 0f, 800f, 640f)
                    fit()
                }
                test(vm, view)
            } finally {
                store.clear()
            }
        }
    }

    private fun EditorViewModel.bounds(): Rect? = engine.stack.selection?.bounds

    @Test fun cornerEdgeAndInsideDragsEditTheRectangleInOneUndoStep() = withEditor { vm, view ->
        vm.selectTool(Tool.RECT_SELECT)
        val before = vm.engine.info.value.undoNames.size
        view.drag(20f, 20f, 80f, 60f)
        until { vm.currentLiveShape() != null }
        assertEquals(Rect(20, 20, 80, 60), vm.bounds())

        // Corner: the opposite corner stays.
        view.drag(80f, 60f, 120f, 100f)
        until { vm.bounds() == Rect(20, 20, 120, 100) }
        // Edge midpoint (west): only that side moves.
        view.drag(20f, 60f, 40f, 60f)
        until { vm.bounds() == Rect(40, 20, 120, 100) }
        // Inside: the shape moves.
        view.drag(80f, 60f, 90f, 70f)
        until { vm.bounds() == Rect(50, 30, 130, 110) }

        val undo = vm.engine.info.value.undoNames
        assertEquals("One step for the shape", before + 1, undo.size)
        assertEquals("Rectangle Select", undo.last())
        vm.engine.undo().join()
        assertNull(vm.engine.stack.selection)
    }

    @Test fun anotherEditEndsTheLiveShape() = withEditor { vm, view ->
        vm.selectTool(Tool.ELLIPSE_SELECT)
        view.drag(20f, 20f, 100f, 100f)
        until { vm.currentLiveShape() != null }
        vm.engine.addLayer().join()
        assertNull("A later edit fixes the shape", vm.currentLiveShape())
        // Dragging its corner now draws a new ellipse instead of resizing the old one.
        view.drag(100f, 100f, 140f, 140f)
        until { vm.bounds() == Rect(100, 100, 140, 140) }
    }

    @Test fun addModeKeepsTheEarlierSelectionWhileResizing() = withEditor { vm, view ->
        vm.selectTool(Tool.RECT_SELECT)
        view.drag(10f, 10f, 40f, 40f)
        until { vm.currentLiveShape() != null }
        vm.selectMode = SelectMode.ADD
        view.drag(100f, 100f, 140f, 140f)
        until { vm.bounds() == Rect(10, 10, 140, 140) }
        view.drag(140f, 140f, 180f, 150f)
        until { vm.bounds() == Rect(10, 10, 180, 150) }
        val sel = vm.engine.stack.selection!!
        assertEquals("The first rectangle is still selected", 255, sel.bytes()[20 * 200 + 20].toInt() and 0xFF)
    }

    @Test fun switchingToolsEndsTheLiveShape() = withEditor { vm, view ->
        vm.selectTool(Tool.RECT_SELECT)
        view.drag(20f, 20f, 80f, 60f)
        until { vm.currentLiveShape() != null }
        vm.selectTool(Tool.BRUSH)
        vm.selectTool(Tool.RECT_SELECT)
        assertNull(vm.currentLiveShape())
    }
}
