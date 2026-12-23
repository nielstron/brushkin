package io.github.nielstron.brushkin

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.nielstron.brushkin.engine.TextSpec
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Display fonts often draw far outside their declared line box (caps taller than the ascent,
 * negative side bearings). The text box must still hold every glyph instead of cutting it off.
 * overhang-test.ttf: upm 1000, ascent 800, descent 200, but "A" inks x -300..1300 (advance 1000), y -400..1800.
 */
@RunWith(AndroidJUnit4::class)
class TextInkBoundsTest {
    private fun overhangFont(): Typeface {
        val ctx = InstrumentationRegistry.getInstrumentation()
        val file = File(ctx.targetContext.cacheDir, "overhang-test.ttf")
        ctx.context.assets.open("overhang-test.ttf").use { input -> file.outputStream().use { input.copyTo(it) } }
        return Typeface.Builder(file).build()!!
    }

    /** Ink (alpha > 0) bounds of [b] as left, top, right, bottom (inclusive). */
    private fun ink(b: Bitmap): IntArray {
        val px = IntArray(b.width * b.height).also { b.getPixels(it, 0, b.width, 0, 0, b.width, b.height) }
        var l = b.width; var t = b.height; var r = -1; var bt = -1
        for (y in 0 until b.height) for (x in 0 until b.width) if (Color.alpha(px[y * b.width + x]) > 0) {
            l = minOf(l, x); t = minOf(t, y); r = maxOf(r, x); bt = maxOf(bt, y)
        }
        return intArrayOf(l, t, r, bt)
    }

    private fun assertWholeGlyphInside(spec: TextSpec, letters: Int) {
        val box = spec.renderBox()
        try {
            val (l, t, r, b) = ink(box).toList()
            val where = "box ${box.width}x${box.height}, ink $l,$t..$r,$b"
            assertTrue("ink touches the left edge: $where", l > 0)
            assertTrue("ink touches the top edge: $where", t > 0)
            assertTrue("ink touches the right edge: $where", r < box.width - 1)
            assertTrue("ink touches the bottom edge: $where", b < box.height - 1)
            // One "A" is 1.6 em wide and 2.2 em tall; each further letter adds its 1 em advance.
            assertEquals(where, spec.size * (1.6f + (letters - 1)), (r - l + 1).toFloat(), 3f)
            assertEquals(where, spec.size * 2.2f, (b - t + 1).toFloat(), 3f)
            // The on-canvas editor sizes its field from the same box.
            assertEquals(box.width.toFloat(), spec.outerWidth(), 1.5f)
        } finally {
            box.recycle()
        }
    }

    @Test fun glyphsDrawnOutsideTheLineBoxAreNotClipped() {
        TextSpec.userFonts = mapOf("file:overhang" to overhangFont())
        try {
            assertWholeGlyphInside(TextSpec("AA", 40f, "file:overhang", color = Color.BLACK), 2)
            // A fixed-width box grows outward too, without changing where its lines wrap.
            assertWholeGlyphInside(TextSpec("A", 40f, "file:overhang", color = Color.BLACK, boxWidth = 60f), 1)
        } finally {
            TextSpec.userFonts = emptyMap()
        }
    }

    @Test fun ordinaryFontsKeepTheirUsualPadding() {
        val spec = TextSpec("Hello", 40f, "sans-serif", color = Color.BLACK)
        assertEquals(40f * 0.15f, spec.pad(), 0.01f)
    }
}
