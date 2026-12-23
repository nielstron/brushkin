package io.github.nielstron.brushkin.engine

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToInt

/** How lines sit in the text box (GIMP's "Justify"). FILL stretches wrapped lines to the box width. */
enum class Justify { LEFT, CENTER, RIGHT, FILL }

/** Units a text size can be shown and typed in; physical ones go through the image's resolution. */
enum class SizeUnit(val label: String, val perInch: Float?) {
    PX("px", null), PT("pt", 72f), MM("mm", 25.4f), CM("cm", 2.54f), IN("in", 1f);

    fun fromPx(px: Float, ppi: Float) = perInch?.let { px / ppi * it } ?: px
    fun toPx(value: Float, ppi: Float) = perInch?.let { value / it * ppi } ?: value
}

/**
 * What an editable text layer is made of. Its pixels are always re-rendered from this, so the text
 * stays crisp and editable through moves, scales and rotations (like GIMP text layers).
 */
data class TextSpec(
    val text: String,
    val size: Float,
    /** Font family name as understood by Typeface.create ("sans-serif", "serif", "cursive", …), a bundled font, or an imported one ("file:…"). */
    val family: String = "sans-serif",
    val bold: Boolean = false,
    val italic: Boolean = false,
    val color: Int = 0xFF000000.toInt(),
    val outline: Boolean = false,
    /** Text box → doc transform. */
    val matrix: FloatArray = Matrix().let { FloatArray(9).also { v -> it.getValues(v) } },
    /** Text on a path: Bézier anchors as (x, y, inX, inY, outX, outY)*, in doc coordinates. */
    val path: FloatArray? = null,
    val pathClosed: Boolean = false,
    /** Fixed text box width (px): lines wrap inside it. Null = the box grows with the text. */
    val boxWidth: Float? = null,
    val justify: Justify = Justify.LEFT,
    val outlineColor: Int = 0xFFFFFFFF.toInt(),
    /** Transforms applied after attaching the path, whose anchors start in document coordinates. */
    val pathMatrix: FloatArray? = null,
    /** First-line indent of every paragraph (px); negative hangs the other lines instead. */
    val indent: Float = 0f,
    /** Extra space between lines (px, may be negative). */
    val lineSpacing: Float = 0f,
    /** Extra space between letters (px, may be negative). */
    val letterSpacing: Float = 0f,
    /** The font's own kerning (pair adjustments). */
    val kerning: Boolean = true,
    val antialias: Boolean = true,
    /** The unit the size is shown in; [size] itself is always px. */
    val unit: SizeUnit = SizeUnit.PX,
) {
    val typeface: Typeface get() {
        val style = when {
            bold && italic -> Typeface.BOLD_ITALIC
            bold -> Typeface.BOLD
            italic -> Typeface.ITALIC
            else -> Typeface.NORMAL
        }
        return (bundledFonts[family] ?: userFonts[family])?.let { Typeface.create(it, style) } ?: Typeface.create(family, style)
    }

    /** What's drawn: meme text is shown in capitals (stored as typed, so editing works normally). */
    val shown: String get() = if (family == MEME_FONT) String(text.map { it.uppercaseChar() }.toCharArray()) else text

    fun paint() = Paint(if (antialias) Paint.ANTI_ALIAS_FLAG else 0).apply {
        typeface = this@TextSpec.typeface; textSize = size; color = this@TextSpec.color
        letterSpacing = this@TextSpec.letterSpacing / size
        if (!kerning) fontFeatureSettings = "'kern' 0"
    }

    /** The settings that carry over to the next new text, like GIMP's text tool options. */
    fun withOptionsOf(o: TextSpec) = copy(justify = o.justify, indent = o.indent, lineSpacing = o.lineSpacing, letterSpacing = o.letterSpacing,
        kerning = o.kerning, antialias = o.antialias, unit = o.unit)

    /** Scales everything measured in px (pinching the text box). */
    fun scaled(k: Float) = copy(size = size * k, boxWidth = boxWidth?.let { it * k }, indent = indent * k, lineSpacing = lineSpacing * k, letterSpacing = letterSpacing * k)

    /**
     * The lines laid out inside the box's padding: wrapped to a fixed box, else as wide as the widest
     * paragraph. Indents apply to each paragraph, as in GIMP (and the on-canvas editor).
     */
    private fun layout(p: Paint): android.text.StaticLayout {
        val tp = android.text.TextPaint(p)
        val first = maxOf(indent, 0f).roundToInt(); val rest = maxOf(-indent, 0f).roundToInt()
        val text = android.text.SpannableString(shown)
        if (first != 0 || rest != 0) text.setSpan(android.text.style.LeadingMarginSpan.Standard(first, rest), 0, text.length, android.text.Spanned.SPAN_INCLUSIVE_INCLUSIVE)
        val pad = size * 0.15f
        val inner = boxWidth?.let { (it - pad * 2).toInt() }
            ?: (shown.split('\n').maxOf { kotlin.math.ceil(android.text.Layout.getDesiredWidth(it, tp)).toInt() } + first + 1)
        val align = when (justify) {
            Justify.CENTER -> android.text.Layout.Alignment.ALIGN_CENTER
            Justify.RIGHT -> android.text.Layout.Alignment.ALIGN_OPPOSITE
            else -> android.text.Layout.Alignment.ALIGN_NORMAL
        }
        return android.text.StaticLayout.Builder.obtain(text, 0, text.length, tp, inner.coerceAtLeast(1)).setAlignment(align).setIncludePad(false)
            .setLineSpacing(lineSpacing, 1f)
            .setJustificationMode(if (justify == Justify.FILL) android.text.Layout.JUSTIFICATION_MODE_INTER_WORD else android.text.Layout.JUSTIFICATION_MODE_NONE)
            .build()
    }

    fun matrix() = Matrix().apply { setValues(matrix) }

    fun withMatrix(m: Matrix) = copy(matrix = FloatArray(9).also { m.getValues(it) })

    fun transformedBy(transform: Matrix): TextSpec {
        val positioned = withMatrix(matrix().apply { postConcat(transform) })
        if (path == null) return positioned
        val m = Matrix().apply { pathMatrix?.let { setValues(it) }; postConcat(transform) }
        return positioned.copy(pathMatrix = FloatArray(9).also { m.getValues(it) })
    }

    /**
     * The box's width (px): fixed, or as wide as the widest paragraph, plus padding. A fixed box
     * grows outward by any padding beyond the usual 0.15 em (see [pad]); its lines wrap as before.
     */
    fun outerWidth(): Float {
        val p = paint(); val layout = layout(p); val pad = pad(p, layout)
        return boxWidth?.let { it + 2 * (pad - size * 0.15f) } ?: (layout.width + pad * 2)
    }

    /** The padding (px) around the lines on each side; see [pad]. */
    fun pad(): Float { val p = paint(); return pad(p, layout(p)) }

    /**
     * 0.15 em, or more where the glyphs draw outside the lines' box: many display fonts have caps
     * taller than their ascent or negative side bearings, and the box would otherwise cut them off.
     * The same on every side, so the box's origin and the on-canvas editor stay simple.
     */
    private fun pad(p: Paint, layout: android.text.StaticLayout): Float {
        val base = size * 0.15f
        val stroke = if (outline) outlinePaint(p).strokeWidth / 2 else 0f
        val ink = android.graphics.Rect()
        var over = 0f
        for (i in 0 until layout.lineCount) {
            val start = layout.getLineStart(i)
            var end = layout.getLineEnd(i)
            while (end > start && shown[end - 1].isWhitespace()) end--
            if (end <= start) continue
            p.getTextBounds(shown, start, end, ink)
            val baseline = layout.getLineBaseline(i).toFloat()
            val left = layout.getLineLeft(i) + ink.left
            val right = layout.getLineRight(i) + (ink.right - p.measureText(shown, start, end))
            over = maxOf(over, -left, -(baseline + ink.top), right - layout.width, baseline + ink.bottom - layout.height)
        }
        return if (over + stroke <= base) base else kotlin.math.ceil(over + stroke) + 1f
    }

    /** The text rendered unpositioned (for placing as a floating layer). */
    fun renderBox(): Bitmap {
        val (w, h, draw) = prepareBox(linearText = false)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        draw(Canvas(bmp))
        return bmp
    }

    /** The box's size and how to draw it at its origin; [linearText] for drawing under a scaling transform. */
    private fun prepareBox(linearText: Boolean): Triple<Int, Int, (Canvas) -> Unit> {
        val p = paint().apply { if (linearText) flags = flags or Paint.LINEAR_TEXT_FLAG or Paint.SUBPIXEL_TEXT_FLAG }
        val layout = layout(p)
        val outLayout = if (outline) layout(outlinePaint(p)) else null
        val pad = pad(p, layout)
        val w = (boxWidth?.let { it + 2 * (pad - size * 0.15f) }?.toInt() ?: (layout.width + pad * 2).toInt()).coerceAtLeast(1)
        val h = (layout.height + pad * 2).toInt().coerceAtLeast(1)
        return Triple(w, h) { c ->
            c.save()
            c.translate(pad, pad)
            outLayout?.draw(c)
            layout.draw(c)
            c.restore()
        }
    }

    private fun outlinePaint(p: Paint) = Paint(p).apply { style = Paint.Style.STROKE; strokeWidth = size * 0.08f; color = outlineColor; strokeJoin = Paint.Join.ROUND }

    fun bezierPath(): Path? {
        val a = path ?: return null
        val n = a.size / 6
        if (n < 2) return null
        val p = Path()
        p.moveTo(a[0], a[1])
        fun seg(i: Int, j: Int) = p.cubicTo(a[i * 6 + 4], a[i * 6 + 5], a[j * 6 + 2], a[j * 6 + 3], a[j * 6], a[j * 6 + 1])
        for (i in 1 until n) seg(i - 1, i)
        if (pathClosed && n > 2) { seg(n - 1, 0); p.close() }
        return p
    }

    /** Render into a full-canvas layer. */
    fun renderLayer(w: Int, h: Int): TiledBitmap {
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        try {
            val c = Canvas(out)
            val bp = bezierPath()
            if (bp != null) {
                pathMatrix?.let { values -> c.concat(Matrix().apply { setValues(values) }) }
                val p = paint()
                val line = shown.replace('\n', ' ')
                if (outline) c.drawTextOnPath(line, bp, 0f, 0f, outlinePaint(p))
                c.drawTextOnPath(line, bp, 0f, 0f, p)
            } else {
                val m = matrix()
                val sx = kotlin.math.hypot(matrix[0], matrix[3])
                val sy = kotlin.math.hypot(matrix[1], matrix[4])
                if (maxOf(sx, sy) > 1.01f && matrix[6] == 0f && matrix[7] == 0f) {
                    val (bw, bh, draw) = prepareBox(linearText = true)
                    c.save()
                    c.concat(m)
                    c.clipRect(0, 0, bw, bh)
                    draw(c)
                    c.restore()
                } else {
                    val box = renderBox()
                    try {
                        c.drawBitmap(box, m, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
                    } finally {
                        box.recycle()
                    }
                }
            }
            return TiledBitmap.fromBitmap(out)
        } finally {
            out.recycle()
        }
    }

    fun toJson(): String = JSONObject().apply {
        put("text", text); put("size", size.toDouble()); put("family", family); put("bold", bold); put("italic", italic)
        put("color", color); put("outline", outline); put("matrix", JSONArray(matrix.map { it.toDouble() }))
        path?.let { put("path", JSONArray(it.map { v -> v.toDouble() })) }; put("pathClosed", pathClosed)
        pathMatrix?.let { put("pathMatrix", JSONArray(it.map { v -> v.toDouble() })) }
        boxWidth?.let { put("boxWidth", it.toDouble()) }
        if (justify != Justify.LEFT) put("justify", justify.name)
        if (indent != 0f) put("indent", indent.toDouble())
        if (lineSpacing != 0f) put("lineSpacing", lineSpacing.toDouble())
        if (letterSpacing != 0f) put("letterSpacing", letterSpacing.toDouble())
        if (!kerning) put("kerning", false)
        if (!antialias) put("antialias", false)
        if (unit != SizeUnit.PX) put("unit", unit.name)
        if (outlineColor != 0xFFFFFFFF.toInt()) put("outlineColor", outlineColor)
    }.toString()

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is TextSpec) return false
        return text == other.text &&
            sameFloat(size, other.size) &&
            family == other.family &&
            bold == other.bold &&
            italic == other.italic &&
            color == other.color &&
            outline == other.outline &&
            sameFloats(matrix, other.matrix) &&
            sameFloats(path, other.path) &&
            pathClosed == other.pathClosed &&
            sameNullableFloat(boxWidth, other.boxWidth) &&
            justify == other.justify &&
            outlineColor == other.outlineColor &&
            sameFloats(pathMatrix, other.pathMatrix) &&
            sameFloat(indent, other.indent) &&
            sameFloat(lineSpacing, other.lineSpacing) &&
            sameFloat(letterSpacing, other.letterSpacing) &&
            kerning == other.kerning &&
            antialias == other.antialias &&
            unit == other.unit
    }

    override fun hashCode(): Int {
        var h = text.hashCode()
        h = 31 * h + normFloatHash(size)
        h = 31 * h + family.hashCode()
        h = 31 * h + bold.hashCode()
        h = 31 * h + italic.hashCode()
        h = 31 * h + color
        h = 31 * h + outline.hashCode()
        h = 31 * h + floatsHash(matrix)
        h = 31 * h + floatsHash(path)
        h = 31 * h + pathClosed.hashCode()
        h = 31 * h + (boxWidth?.let(::normFloatHash) ?: 0)
        h = 31 * h + justify.hashCode()
        h = 31 * h + outlineColor
        h = 31 * h + floatsHash(pathMatrix)
        h = 31 * h + normFloatHash(indent)
        h = 31 * h + normFloatHash(lineSpacing)
        h = 31 * h + normFloatHash(letterSpacing)
        h = 31 * h + kerning.hashCode()
        h = 31 * h + antialias.hashCode()
        h = 31 * h + unit.hashCode()
        return h
    }

    private fun sameFloat(a: Float, b: Float) = a == b || (a.isNaN() && b.isNaN())
    private fun sameNullableFloat(a: Float?, b: Float?) = if (a == null || b == null) a == null && b == null else sameFloat(a, b)
    private fun normFloatHash(v: Float) = (if (v == 0f) 0f else v).hashCode()
    private fun sameFloats(a: FloatArray?, b: FloatArray?): Boolean {
        if (a === b) return true
        if (a == null || b == null || a.size != b.size) return false
        for (i in a.indices) if (!sameFloat(a[i], b[i])) return false
        return true
    }
    private fun floatsHash(a: FloatArray?): Int {
        if (a == null) return 0
        var h = 1
        for (v in a) h = 31 * h + normFloatHash(v)
        return h
    }

    companion object {
        /** Fonts shipped with the app (assets/fonts), by family name; set at startup. */
        @Volatile var bundledFonts: Map<String, Typeface> = emptyMap()

        /** Imported fonts (see [FontRes]), by family; kept up to date by the [ResourceStore]. */
        @Volatile var userFonts: Map<String, Typeface> = emptyMap()

        /** Meme text: Anton (SIL OFL), a free Impact-style face. */
        const val MEME_FONT = "anton"

        fun fromJson(s: String): TextSpec? = runCatching {
            val o = JSONObject(s)
            fun floats(a: JSONArray) = FloatArray(a.length()) { a.getDouble(it).toFloat() }
            TextSpec(
                o.getString("text"), o.getDouble("size").toFloat(), o.optString("family", "sans-serif"), o.optBoolean("bold"), o.optBoolean("italic"),
                o.optInt("color", 0xFF000000.toInt()), o.optBoolean("outline"), floats(o.getJSONArray("matrix")),
                o.optJSONArray("path")?.let { floats(it) }, o.optBoolean("pathClosed"),
                if (o.has("boxWidth")) o.getDouble("boxWidth").toFloat() else null,
                // Before "justify", lines could only be centered.
                justify = if (o.has("justify")) Justify.valueOf(o.getString("justify")) else if (o.optBoolean("center")) Justify.CENTER else Justify.LEFT,
                outlineColor = o.optInt("outlineColor", 0xFFFFFFFF.toInt()),
                pathMatrix = o.optJSONArray("pathMatrix")?.let { floats(it) },
                indent = o.optDouble("indent", 0.0).toFloat(), lineSpacing = o.optDouble("lineSpacing", 0.0).toFloat(),
                letterSpacing = o.optDouble("letterSpacing", 0.0).toFloat(), kerning = o.optBoolean("kerning", true),
                antialias = o.optBoolean("antialias", true), unit = if (o.has("unit")) SizeUnit.valueOf(o.getString("unit")) else SizeUnit.PX,
            )
        }.getOrNull()
    }
}
