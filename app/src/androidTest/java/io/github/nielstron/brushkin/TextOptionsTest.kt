package io.github.nielstron.brushkin

import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.nielstron.brushkin.engine.Justify
import io.github.nielstron.brushkin.engine.SizeUnit
import io.github.nielstron.brushkin.engine.TextSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs

/** GIMP-style text options: justify, indent, line and letter spacing, kerning, antialiasing, units. */
@RunWith(AndroidJUnit4::class)
class TextOptionsTest {
    private val base = TextSpec("Wide line here\nshort", 40f, "sans-serif")

    /** Leftmost and rightmost inked columns of the rows [y0, y1). */
    private fun Bitmap.inkX(y0: Int, y1: Int): IntRange {
        var l = width; var r = -1
        for (y in y0 until minOf(y1, height)) for (x in 0 until width) if (Color.alpha(getPixel(x, y)) > 128) { l = minOf(l, x); r = maxOf(r, x) }
        return l..r
    }

    /** Rows of the second line: below the first line's height. */
    private fun secondLine(b: Bitmap) = b.inkX(b.height / 2 + 4, b.height)

    @Test fun justifyMovesShortLine() {
        val left = secondLine(base.renderBox())
        val center = secondLine(base.copy(justify = Justify.CENTER).renderBox())
        val right = secondLine(base.copy(justify = Justify.RIGHT).renderBox())
        assertTrue("$left $center $right", left.first < center.first && center.first < right.first)
        // Centered: the same margin on both sides of the widest line.
        val box = base.copy(justify = Justify.CENTER).renderBox()
        val wide = box.inkX(0, box.height / 2 - 4)
        assertTrue("$center vs $wide", abs((center.first - wide.first) - (wide.last - center.last)) <= 3)
    }

    @Test fun fillStretchesWrappedLines() {
        val boxed = TextSpec("aa bb cc dd ee ff gg hh ii jj kk ll", 40f, "sans-serif", boxWidth = 300f)
        val ragged = boxed.renderBox().inkX(0, 30)
        val filled = boxed.copy(justify = Justify.FILL).renderBox().inkX(0, 30)
        assertTrue("$ragged vs $filled", filled.last > ragged.last + 5)
    }

    @Test fun spacingAndIndent() {
        val plain = base.renderBox()
        val lines = base.copy(lineSpacing = 30f).renderBox()
        assertTrue("${plain.height} → ${lines.height}", lines.height - plain.height in 28..62)
        val letters = base.copy(letterSpacing = 10f).renderBox()
        // "Wide line here" has 14 characters.
        assertTrue("${plain.width} → ${letters.width}", letters.width - plain.width in 125..145)
        val indented = base.copy(indent = 50f).renderBox()
        assertEquals(plain.inkX(0, plain.height / 2 - 4).first + 50, indented.inkX(0, indented.height / 2 - 4).first)
        // Every paragraph's first line is indented, as in GIMP.
        assertEquals(secondLine(plain).first + 50, secondLine(indented).first)
        // Negative: a hanging indent for the lines after each paragraph's first.
        val hanging = TextSpec("aa bb cc dd ee ff gg hh", 40f, "sans-serif", boxWidth = 200f, indent = -30f).renderBox()
        val noHang = TextSpec("aa bb cc dd ee ff gg hh", 40f, "sans-serif", boxWidth = 200f).renderBox()
        assertEquals(noHang.inkX(55, 90).first + 30, hanging.inkX(55, 90).first)
    }

    @Test fun kerningAndAntialiasing() {
        val av = TextSpec("AVAVAVAV", 60f, "serif")
        assertNotEquals(av.renderBox().inkX(0, 80), av.copy(kerning = false).renderBox().inkX(0, 80))
        val hard = av.copy(antialias = false).renderBox()
        val alphas = (0 until hard.height).flatMap { y -> (0 until hard.width).map { x -> Color.alpha(hard.getPixel(x, y)) } }.toSet()
        assertEquals(setOf(0, 255), alphas)
        val soft = av.renderBox()
        assertTrue((0 until soft.height).any { y -> (0 until soft.width).any { x -> Color.alpha(soft.getPixel(x, y)) in 1..254 } })
    }

    @Test fun unitsConvertThroughResolution() {
        assertEquals(300f, SizeUnit.IN.toPx(1f, 300f), 1e-3f)
        assertEquals(25.4f, SizeUnit.MM.fromPx(300f, 300f), 1e-3f)
        assertEquals(72f, SizeUnit.PT.fromPx(300f, 300f), 1e-3f)
        assertEquals(42f, SizeUnit.PX.toPx(42f, 300f), 0f)
    }

    @Test fun jsonKeepsOptionsAndReadsOldCentered() {
        val s = base.copy(justify = Justify.FILL, indent = -12f, lineSpacing = 3.5f, letterSpacing = -1f, kerning = false, antialias = false, unit = SizeUnit.MM)
        assertEquals(s, TextSpec.fromJson(s.toJson()))
        // Files from before "justify" stored only whether lines were centered.
        val old = base.toJson().replace("}", ",\"center\":true}")
        assertEquals(Justify.CENTER, TextSpec.fromJson(old)!!.justify)
        assertFalse(base.toJson().contains("justify"))
    }
}
