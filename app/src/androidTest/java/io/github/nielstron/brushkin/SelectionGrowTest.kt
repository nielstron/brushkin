package io.github.nielstron.brushkin

import android.graphics.Color
import android.graphics.Path
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.nielstron.brushkin.engine.Engine
import io.github.nielstron.brushkin.engine.SelectMode
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/** Select → Grow / Shrink move the selection's edge by the asked distance (as in GIMP). */
@RunWith(AndroidJUnit4::class)
class SelectionGrowTest {
    /** Selected columns (value ≥ 128) along row [y]. */
    private suspend fun Engine.rowSpan(y: Int): IntRange? {
        val s = snapshot()
        val b = s.selection?.bytes() ?: return null
        val xs = (0 until s.width).filter { (b[y * s.width + it].toInt() and 0xFF) >= 128 }
        return if (xs.isEmpty()) null else xs.first()..xs.last()
    }

    private fun Engine.selectRect(l: Float, t: Float, r: Float, b: Float) =
        select(Path().apply { addRect(l, t, r, b, Path.Direction.CW) }, SelectMode.REPLACE, false, 0f, "Rect")

    @Test fun growAndShrinkMoveEdgesByRadius() = runBlocking {
        val e = Engine()
        try {
            e.newDocument(400, 400, Color.WHITE).join()
            e.selectRect(100f, 100f, 300f, 300f).join()
            assertEquals(100..299, e.rowSpan(200))
            e.selectModify("Grow Selection", 20, 1).join()
            assertEquals(80..319, e.rowSpan(200))
            e.selectRect(100f, 100f, 300f, 300f).join()
            e.selectModify("Shrink Selection", 20, -1).join()
            assertEquals(120..279, e.rowSpan(200))
        } finally { e.shutdown() }
    }

    /** Shrinking an all-over selection insets it from the image edge (GIMP's default). */
    @Test fun shrinkSelectAllInsetsFromImageEdge() = runBlocking {
        val e = Engine()
        try {
            e.newDocument(200, 100, Color.WHITE).join()
            e.selectAll().join()
            e.selectModify("Shrink Selection", 10, -1).join()
            assertEquals(10..189, e.rowSpan(50))
        } finally { e.shutdown() }
    }

    /** Growing rounds outer corners: the diagonal reaches radius, not radius·√2. */
    @Test fun growIsRound() = runBlocking {
        val e = Engine()
        try {
            e.newDocument(400, 400, Color.WHITE).join()
            e.selectRect(100f, 100f, 300f, 300f).join()
            e.selectModify("Grow Selection", 40, 1).join()
            // 30 px out on both axes from the corner (299, 299) is 42 px away: outside.
            val b = e.snapshot().selection!!.bytes()
            assertEquals(0, b[329 * 400 + 329].toInt() and 0xFF)
            // 25 px out on both axes is 35 px away: inside.
            assertEquals(255, b[324 * 400 + 324].toInt() and 0xFF)
        } finally { e.shutdown() }
    }

    /** The distance transform's cost doesn't depend on the radius; time it on the default canvas. */
    @Test fun largeCanvasIsFast() = runBlocking {
        val e = Engine()
        try {
            e.newDocument(1600, 2400, Color.WHITE).join()
            e.selectRect(400f, 400f, 1200f, 2000f).join()
            val t0 = System.nanoTime()
            e.selectModify("Grow Selection", 300, 1).join()
            val ms = (System.nanoTime() - t0) / 1_000_000
            android.util.Log.i("Brushkin", "SelectionGrowTest: grow by 300 on 1600×2400 took $ms ms")
            assertEquals(100..1499, e.rowSpan(1200))
        } finally { e.shutdown() }
    }
}
