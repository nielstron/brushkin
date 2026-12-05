package io.github.nielstron.brushkin.engine

import android.graphics.Color
import java.util.stream.IntStream
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.random.Random

/** Runs [block] over row ranges on all cores. */
inline fun parallelRows(h: Int, crossinline block: (y0: Int, y1: Int) -> Unit) {
    val chunks = min(h, Runtime.getRuntime().availableProcessors() * 4).coerceAtLeast(1)
    IntStream.range(0, chunks).parallel().forEach { c ->
        val y0 = h * c / chunks
        val y1 = h * (c + 1) / chunks
        if (y1 > y0) block(y0, y1)
    }
}

enum class Channel(val label: String) { VALUE("Value"), RED("Red"), GREEN("Green"), BLUE("Blue"), ALPHA("Alpha") }

/** A curve is a list of control points in 0..1, sorted by x. */
typealias Curve = List<Pair<Float, Float>>

val IDENTITY_CURVE: Curve = listOf(0f to 0f, 1f to 1f)

/** Monotone cubic (Fritsch–Carlson) interpolation, sampled to a 256-entry LUT. */
fun curveLut(points: Curve): IntArray {
    val p = points.sortedBy { it.first }
    val n = p.size
    val lut = IntArray(256)
    if (n < 2) { for (i in 0..255) lut[i] = i; return lut }
    val xs = FloatArray(n) { p[it].first }; val ys = FloatArray(n) { p[it].second }
    val d = FloatArray(n - 1) { (ys[it + 1] - ys[it]) / max(1e-6f, xs[it + 1] - xs[it]) }
    val m = FloatArray(n)
    m[0] = d[0]; m[n - 1] = d[n - 2]
    for (i in 1 until n - 1) m[i] = if (d[i - 1] * d[i] <= 0) 0f else (d[i - 1] + d[i]) / 2
    for (i in 0 until n - 1) {
        if (d[i] == 0f) { m[i] = 0f; m[i + 1] = 0f; continue }
        val a = m[i] / d[i]; val b = m[i + 1] / d[i]
        val s = a * a + b * b
        if (s > 9) { val t = 3 / kotlin.math.sqrt(s); m[i] = t * a * d[i]; m[i + 1] = t * b * d[i] }
    }
    for (i in 0..255) {
        val x = i / 255f
        val y = when {
            x <= xs[0] -> ys[0]
            x >= xs[n - 1] -> ys[n - 1]
            else -> {
                var k = 0
                while (k < n - 2 && x > xs[k + 1]) k++
                val h = xs[k + 1] - xs[k]
                val t = (x - xs[k]) / h
                val t2 = t * t; val t3 = t2 * t
                (2 * t3 - 3 * t2 + 1) * ys[k] + (t3 - 2 * t2 + t) * h * m[k] + (-2 * t3 + 3 * t2) * ys[k + 1] + (t3 - t2) * h * m[k + 1]
            }
        }
        lut[i] = (y * 255).roundToInt().coerceIn(0, 255)
    }
    return lut
}

sealed interface Filter {
    val name: String
    fun apply(src: IntArray, w: Int, h: Int): IntArray
    /** The same filter for an image scaled by [k] (previews run on a downscaled proxy). */
    fun scaled(k: Float): Filter = this
    /** How far (px) a result pixel reads from its source pixel; banded processing overlaps by this. */
    val margin: Int get() = 0
    /** Bands must start at multiples of this (block-based filters). */
    val bandAlign: Int get() = 1
    /** Needs the whole image at once (position-dependent or histogram-based filters). */
    val wholeImage: Boolean get() = false
    fun incremental(width: Int, height: Int): IncrementalFilter? = null
    /** The GEGL operation this filter renders, if it is one (delegating filters forward it). */
    val gegl: GeglFilter? get() = null
}

/** Per-channel LUT filter used by Curves, Brightness-Contrast, Invert, Threshold, Posterize. */
open class LutFilter(override val name: String, private val v: IntArray, private val r: IntArray, private val g: IntArray, private val b: IntArray, private val a: IntArray? = null) : Filter {
    /** Purely per-pixel, so live effects only recompute changed tiles. Final: subclasses may not be. */
    final override fun incremental(width: Int, height: Int): IncrementalFilter? = if (wholeImage) null else PointIncremental(this)
    override fun apply(src: IntArray, w: Int, h: Int): IntArray {
        val out = IntArray(src.size)
        parallelRows(h) { y0, y1 ->
            for (i in y0 * w until y1 * w) {
                val c = src[i]
                val al = c ushr 24
                val rr = v[r[(c shr 16) and 0xFF]]; val gg = v[g[(c shr 8) and 0xFF]]; val bb = v[b[c and 0xFF]]
                out[i] = ((a?.get(al) ?: al) shl 24) or (rr shl 16) or (gg shl 8) or bb
            }
        }
        return out
    }

    companion object {
        val ID = IntArray(256) { it }
        fun curves(curves: Map<Channel, Curve>) = LutFilter(
            "Curves",
            curveLut(curves[Channel.VALUE] ?: IDENTITY_CURVE), curveLut(curves[Channel.RED] ?: IDENTITY_CURVE),
            curveLut(curves[Channel.GREEN] ?: IDENTITY_CURVE), curveLut(curves[Channel.BLUE] ?: IDENTITY_CURVE),
            curves[Channel.ALPHA]?.let { curveLut(it) },
        )

        fun brightnessContrast(brightness: Float, contrast: Float): LutFilter {
            // GIMP semantics: both in -1..1.
            val slope = kotlin.math.tan((contrast.coerceIn(-0.99f, 0.99f) + 1) * Math.PI / 4).toFloat()
            val lut = IntArray(256) {
                var v = it / 255f
                v = if (brightness < 0) v * (1 + brightness) else v + (1 - v) * brightness
                v = (v - 0.5f) * slope + 0.5f
                (v * 255).roundToInt().coerceIn(0, 255)
            }
            return LutFilter("Brightness-Contrast", lut, ID, ID, ID)
        }

        /** GIMP Levels on the value channel: input range + gamma, then output range. */
        fun levels(inLow: Float, inHigh: Float, gamma: Float, outLow: Float, outHigh: Float): LutFilter {
            val lut = IntArray(256) {
                val v = ((it - inLow) / (inHigh - inLow).coerceAtLeast(1f)).coerceIn(0f, 1f)
                val g = Math.pow(v.toDouble(), 1.0 / gamma.coerceAtLeast(0.01f)).toFloat()
                (outLow + g * (outHigh - outLow)).roundToInt().coerceIn(0, 255)
            }
            return LutFilter("Levels", lut, ID, ID, ID)
        }

        fun invert() = IntArray(256) { 255 - it }.let { LutFilter("Invert", it, ID, ID, ID) }
        fun posterize(levels: Int): LutFilter {
            val n = levels.coerceIn(2, 256) - 1
            return IntArray(256) { ((it / 255f * n).roundToInt() * 255f / n).roundToInt().coerceIn(0, 255) }
                .let { LutFilter("Posterize", it, ID, ID, ID) }
        }
    }
}

class ThresholdFilter(private val low: Int, private val high: Int) : Filter {
    override val name = "Threshold"
    override fun incremental(width: Int, height: Int): IncrementalFilter = PointIncremental(this)
    override fun apply(src: IntArray, w: Int, h: Int) = IntArray(src.size).also { out ->
        parallelRows(h) { y0, y1 ->
            for (i in y0 * w until y1 * w) {
                val c = src[i]
                val l = luma(c)
                out[i] = (c and 0xFF000000.toInt()) or (if (l in low..high) 0xFFFFFF else 0)
            }
        }
    }
}

class DesaturateFilter : Filter {
    override val name = "Desaturate"
    override fun incremental(width: Int, height: Int): IncrementalFilter = PointIncremental(this)
    override fun apply(src: IntArray, w: Int, h: Int) = IntArray(src.size).also { out ->
        parallelRows(h) { y0, y1 ->
            for (i in y0 * w until y1 * w) {
                val c = src[i]; val l = luma(c)
                out[i] = (c and 0xFF000000.toInt()) or (l shl 16) or (l shl 8) or l
            }
        }
    }
}

class HueSaturationFilter(private val hue: Float, private val saturation: Float, private val lightness: Float) : Filter {
    override val name = "Hue-Saturation"
    override fun incremental(width: Int, height: Int): IncrementalFilter = PointIncremental(this)
    override fun apply(src: IntArray, w: Int, h: Int) = IntArray(src.size).also { out ->
        parallelRows(h) { y0, y1 ->
            val hsl = FloatArray(3)
            for (i in y0 * w until y1 * w) {
                val c = src[i]
                if (c ushr 24 == 0) { out[i] = c; continue }
                androidx.core.graphics.ColorUtils.colorToHSL(c, hsl)
                hsl[0] = ((hsl[0] + hue) % 360 + 360) % 360
                hsl[1] = (if (saturation > 0) hsl[1] + (1 - hsl[1]) * saturation else hsl[1] * (1 + saturation)).coerceIn(0f, 1f)
                hsl[2] = (if (lightness > 0) hsl[2] + (1 - hsl[2]) * lightness else hsl[2] * (1 + lightness)).coerceIn(0f, 1f)
                out[i] = (androidx.core.graphics.ColorUtils.HSLToColor(hsl) and 0xFFFFFF) or (c and 0xFF000000.toInt())
            }
        }
    }
}

class ColorBalanceFilter(private val cyanRed: Float, private val magentaGreen: Float, private val yellowBlue: Float) : Filter {
    override val name = "Color Balance"
    private val lut = LutFilter(
        name,
        LutFilter.ID,
        IntArray(256) { (it + cyanRed * 100).roundToInt().coerceIn(0, 255) },
        IntArray(256) { (it + magentaGreen * 100).roundToInt().coerceIn(0, 255) },
        IntArray(256) { (it + yellowBlue * 100).roundToInt().coerceIn(0, 255) }
    )
    override fun incremental(width: Int, height: Int): IncrementalFilter = PointIncremental(this)
    override fun apply(src: IntArray, w: Int, h: Int): IntArray = lut.apply(src, w, h)
}

class GaussianBlurFilter(radius: Float) : Filter by GeglFilter("Gaussian Blur", "gegl:gaussian-blur",
    mapOf("std-dev-x" to radius.toDouble(), "std-dev-y" to radius.toDouble()), setOf("std-dev-x", "std-dev-y"),
    mapOf("std-dev-x" to (0.0..1500.0), "std-dev-y" to (0.0..1500.0)))

class UnsharpMaskFilter(radius: Float, amount: Float) : Filter by GeglFilter("Unsharp Mask", "gegl:unsharp-mask",
    mapOf("std-dev" to radius.toDouble(), "scale" to amount.toDouble()), setOf("std-dev"),
    mapOf("std-dev" to (0.0..300.0)))

class PixelizeFilter(block: Int) : Filter by GeglFilter("Pixelize", "gegl:pixelize",
    mapOf("size-x" to block.toDouble(), "size-y" to block.toDouble()), setOf("size-x", "size-y"),
    mapOf("size-x" to (1.0..1e6), "size-y" to (1.0..1e6)), setOf("size-x", "size-y"))

class NoiseFilter(amount: Float, seed: Long = 42) : Filter by GeglFilter("RGB Noise", "gegl:noise-rgb",
    mapOf("red" to amount.toDouble(), "green" to amount.toDouble(), "blue" to amount.toDouble(), "seed" to seed.toDouble()))

fun luma(c: Int) = ((((c shr 16) and 0xFF) * 77 + ((c shr 8) and 0xFF) * 150 + (c and 0xFF) * 29) shr 8)

/**
 * Premultiplied 3-pass box blur on ARGB pixels. Channels are processed one after another with
 * reused buffers (each pass parallel over rows/columns) to keep peak memory at ~4 image-sized
 * arrays — large images would otherwise run out of heap.
 */
fun blurArgb(src: IntArray, w: Int, h: Int, radius: Int): IntArray {
    if (radius < 1) return src.copyOf()
    val r = max(1, radius / 2)
    val n = w * h
    val alpha = IntArray(n)
    val buf = IntArray(n)
    val tmp = IntArray(n)
    parallelRows(h) { y0, y1 -> for (i in y0 * w until y1 * w) alpha[i] = src[i] ushr 24 }
    repeat(3) { boxHPar(alpha, tmp, w, h, r); boxVPar(tmp, alpha, w, h, r) }
    val out = IntArray(n)
    parallelRows(h) { y0, y1 -> for (i in y0 * w until y1 * w) out[i] = alpha[i] shl 24 }
    for (sh in intArrayOf(16, 8, 0)) {
        parallelRows(h) { y0, y1 ->
            for (i in y0 * w until y1 * w) { val c = src[i]; buf[i] = ((c shr sh) and 0xFF) * (c ushr 24) / 255 }
        }
        repeat(3) { boxHPar(buf, tmp, w, h, r); boxVPar(tmp, buf, w, h, r) }
        parallelRows(h) { y0, y1 ->
            for (i in y0 * w until y1 * w) {
                val a = alpha[i]
                if (a != 0) out[i] = out[i] or (min(255, buf[i] * 255 / a) shl sh)
            }
        }
    }
    return out
}

fun blurAlpha(alpha: IntArray, w: Int, h: Int, radius: Int): IntArray {
    if (radius < 1) return alpha.copyOf()
    val r = max(1, radius / 2)
    val out = alpha.copyOf()
    val tmp = IntArray(w * h)
    repeat(3) { boxHPar(out, tmp, w, h, r); boxVPar(tmp, out, w, h, r) }
    return out
}

private fun boxHPar(src: IntArray, dst: IntArray, w: Int, h: Int, r: Int) {
    val div = 2 * r + 1
    parallelRows(h) { y0, y1 ->
        for (y in y0 until y1) {
            val row = y * w
            var sum = 0
            for (i in -r..r) sum += src[row + i.coerceIn(0, w - 1)]
            for (x in 0 until w) {
                dst[row + x] = sum / div
                sum += src[row + (x + r + 1).coerceAtMost(w - 1)] - src[row + (x - r).coerceAtLeast(0)]
            }
        }
    }
}

private fun boxVPar(src: IntArray, dst: IntArray, w: Int, h: Int, r: Int) {
    val div = 2 * r + 1
    parallelRows(w) { x0, x1 ->
        for (x in x0 until x1) {
            var sum = 0
            for (i in -r..r) sum += src[i.coerceIn(0, h - 1) * w + x]
            for (y in 0 until h) {
                dst[y * w + x] = sum / div
                sum += src[(y + r + 1).coerceAtMost(h - 1) * w + x] - src[(y - r).coerceAtLeast(0) * w + x]
            }
        }
    }
}

/** Blend [filtered] over [orig] by the selection mask (255 = fully filtered). */
fun maskBlend(orig: IntArray, filtered: IntArray, mask: ByteArray?, w: Int, h: Int): IntArray {
    if (mask == null) return filtered
    val out = IntArray(orig.size)
    parallelRows(h) { y0, y1 ->
        for (i in y0 * w until y1 * w) {
            val m = mask[i].toInt() and 0xFF
            out[i] = when (m) {
                0 -> orig[i]
                255 -> filtered[i]
                else -> lerpArgb(orig[i], filtered[i], m)
            }
        }
    }
    return out
}

fun lerpArgb(a: Int, b: Int, t255: Int): Int {
    val ia = 255 - t255
    val aA = a ushr 24; val bA = b ushr 24
    val wA = aA * ia; val wB = bA * t255
    val wSum = wA + wB
    val outA = (wSum + 127) / 255
    if (outA == 0 || wSum == 0) return 0
    fun ch(sh: Int) = ((((a shr sh) and 0xFF) * wA + ((b shr sh) and 0xFF) * wB + wSum / 2) / wSum).coerceIn(0, 255)
    return (outA shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
}

/**
 * Scanline flood fill. Returns a 0/255 mask of pixels connected to (sx, sy) whose color is within
 * [threshold] (max channel difference, alpha included) of the seed color.
 */
fun floodFill(px: IntArray, w: Int, h: Int, sx: Int, sy: Int, threshold: Int, contiguous: Boolean = true): ByteArray {
    val mask = ByteArray(w * h)
    if (sx !in 0 until w || sy !in 0 until h) return mask
    val seed = px[sy * w + sx]
    fun match(c: Int): Boolean {
        if (c == seed) return true
        return abs((c ushr 24) - (seed ushr 24)) <= threshold &&
            abs(((c shr 16) and 0xFF) - ((seed shr 16) and 0xFF)) <= threshold &&
            abs(((c shr 8) and 0xFF) - ((seed shr 8) and 0xFF)) <= threshold &&
            abs((c and 0xFF) - (seed and 0xFF)) <= threshold
    }
    if (!contiguous) {
        parallelRows(h) { y0, y1 -> for (i in y0 * w until y1 * w) if (match(px[i])) mask[i] = -1 }
        return mask
    }
    var stack = IntArray(1024)
    var sp = 0
    fun push(v: Int) { if (sp == stack.size) stack = stack.copyOf(sp * 2); stack[sp++] = v }
    push(sy * w + sx)
    while (sp > 0) {
        val idx = stack[--sp]
        val y = idx / w
        var x = idx % w
        if (mask[idx].toInt() != 0) continue
        while (x > 0 && mask[y * w + x - 1].toInt() == 0 && match(px[y * w + x - 1])) x--
        var spanUp = false; var spanDown = false
        while (x < w && mask[y * w + x].toInt() == 0 && match(px[y * w + x])) {
            mask[y * w + x] = -1
            if (y > 0) {
                val up = (y - 1) * w + x
                val m = mask[up].toInt() == 0 && match(px[up])
                if (m && !spanUp) { push(up); spanUp = true } else if (!m) spanUp = false
            }
            if (y < h - 1) {
                val dn = (y + 1) * w + x
                val m = mask[dn].toInt() == 0 && match(px[dn])
                if (m && !spanDown) { push(dn); spanDown = true } else if (!m) spanDown = false
            }
            x++
        }
    }
    return mask
}

/**
 * Apply [f] to [target] in horizontal bands that overlap by the filter's reach, so even very
 * large images need only a few band-sized arrays on the Java heap. [sel] limits the effect.
 * GEGL operations render tile by tile from a native buffer instead (see [LayerBuffers]); with
 * [persistent] that buffer is kept for [target], so the next filter only uploads changed tiles.
 */
fun applyFilterBanded(target: TiledBitmap, f: Filter, sel: android.graphics.Bitmap?, bandPixels: Int = 2_000_000, persistent: Boolean = false): TiledBitmap {
    f.gegl?.let { return LayerBuffers.apply(target, it, sel, persistent) }
    val w = target.width; val h = target.height
    val result = TiledBitmap(w, h, target.fill)
    val align = if (!f.wholeImage && f.bandAlign == 1) TILE else f.bandAlign
    val bandH = if (f.wholeImage) h else maxOf(align, ((bandPixels / w.coerceAtLeast(1)).coerceAtLeast(align) / align) * align)
    var y = 0
    while (y < h) {
        val y1 = minOf(h, y + bandH)
        val maskBand = sel?.let { Selection.maskBytesRegion(it, 0, y, w, y1 - y) }
        val tileAligned = y % TILE == 0 && (y1 == h || y1 % TILE == 0)
        if (!f.wholeImage && maskBand != null && maskBand.all { it.toInt() == 0 }) {
            if (tileAligned) {
                for (ty in (y / TILE) until ((y1 + TILE - 1) / TILE)) for (tx in 0 until result.cols) {
                    val idx = result.index(tx, ty)
                    result.tiles[idx] = target.tiles[idx]
                    result.versions.set(idx, target.versions.get(idx))
                }
            } else {
                result.writeRows(y, target.readRows(y, y1), y1 - y)
            }
            y = y1
            continue
        }
        val a0 = maxOf(0, y - f.margin); val a1 = minOf(h, y1 + f.margin)
        val src = target.readRows(a0, a1)
        val res = f.apply(src, w, a1 - a0)
        val from = (y - a0) * w; val to = (y1 - a0) * w
        // Without a margin the band is the whole result: no copy needed.
        val filtered = if (from == 0 && to == res.size) res else res.copyOfRange(from, to)
        val blended = if (maskBand == null) filtered else maskBlend(if (from == 0 && to == src.size) src else src.copyOfRange(from, to), filtered, maskBand, w, y1 - y)
        result.writeRows(y, blended, y1 - y)
        if (maskBand != null && tileAligned) {
            for (ty in (y / TILE) until ((y1 + TILE - 1) / TILE)) {
                val localY = ty * TILE - y
                val th = minOf(TILE, y1 - ty * TILE)
                for (tx in 0 until result.cols) {
                    val x0 = tx * TILE; val tw = minOf(TILE, w - x0)
                    var zero = true
                    for (ry in 0 until th) {
                        val row = (localY + ry) * w + x0
                        for (rx in 0 until tw) if (maskBand[row + rx].toInt() != 0) { zero = false; break }
                        if (!zero) break
                    }
                    if (zero) {
                        val idx = result.index(tx, ty)
                        result.tiles[idx]?.recycle()
                        result.tiles[idx] = target.tiles[idx]
                        result.versions.set(idx, target.versions.get(idx))
                    }
                }
            }
        }
        y = y1
    }
    val tmp = IntArray(TILE * TILE)
    for (i in result.tiles.indices) {
        val t = result.tiles[i] ?: continue
        if (t === target.tiles[i]) continue
        t.getPixels(tmp, 0, TILE, 0, 0, TILE, TILE)
        if (TiledBitmap.isFill(tmp, result.fill)) { t.recycle(); result.tiles[i] = null }
    }
    return result
}
