package io.github.nielstron.brushkin.engine

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import java.nio.ByteBuffer

enum class SelectMode { REPLACE, ADD, SUBTRACT, INTERSECT }

/**
 * An immutable selection mask (0–255 per pixel, so feathered selections work like in GIMP),
 * plus precomputed [bounds] and an [outline] path for drawing marching ants.
 */
class Selection private constructor(
    val width: Int,
    val height: Int,
    val mask: Bitmap,
    val bounds: Rect,
    val outline: Path,
) {
    fun bytes(): ByteArray = maskBytes(mask, width, height)

    fun isEmpty() = bounds.isEmpty

    companion object {
        fun fromMask(mask: Bitmap): Selection? {
            val w = mask.width; val h = mask.height
            val bytes = maskBytes(mask, w, h)
            val bounds = boundsOf(bytes, w, h) ?: return null
            return Selection(w, h, mask, bounds, outlineOf(bytes, w, h, bounds))
        }

        fun fromBytes(bytes: ByteArray, w: Int, h: Int): Selection? {
            val bounds = boundsOf(bytes, w, h) ?: return null
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ALPHA_8)
            writeMaskBytes(bmp, bytes, w, h)
            return Selection(w, h, bmp, bounds, outlineOf(bytes, w, h, bounds))
        }

        fun all(w: Int, h: Int): Selection {
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ALPHA_8)
            bmp.eraseColor(0xFF000000.toInt())
            val p = Path().apply { addRect(0f, 0f, w.toFloat(), h.toFloat(), Path.Direction.CW) }
            return Selection(w, h, bmp, Rect(0, 0, w, h), p)
        }

        /** Combine a new shape [path] with [old] according to [mode]. */
        fun combine(old: Selection?, path: Path, w: Int, h: Int, mode: SelectMode, antialias: Boolean, feather: Float): Selection? {
            val shape = Bitmap.createBitmap(w, h, Bitmap.Config.ALPHA_8)
            Canvas(shape).drawPath(path, Paint().apply { isAntiAlias = antialias; color = 0xFF000000.toInt() })
            var shapeMask = shape
            if (feather > 0.5f) {
                val b = blurBytes(maskBytes(shape, w, h), w, h, feather.toInt())
                shape.recycle()
                shapeMask = Bitmap.createBitmap(w, h, Bitmap.Config.ALPHA_8).also { writeMaskBytes(it, b, w, h) }
            }
            return combineMask(old, shapeMask, mode).also { if (it?.mask !== shapeMask) shapeMask.recycle() }
        }

        fun combineMask(old: Selection?, shapeMask: Bitmap, mode: SelectMode): Selection? {
            if (mode == SelectMode.REPLACE) return fromMask(shapeMask)
            if (old == null) return if (mode == SelectMode.ADD) fromMask(shapeMask) else null
            val out = old.mask.copy(Bitmap.Config.ALPHA_8, true)
            val c = Canvas(out)
            when (mode) {
                SelectMode.ADD -> c.drawBitmap(shapeMask, 0f, 0f, Paint())
                SelectMode.SUBTRACT -> MaskOps.apply(c, shapeMask, 0f, 0f, PorterDuff.Mode.DST_OUT)
                SelectMode.INTERSECT -> MaskOps.apply(c, shapeMask, 0f, 0f, PorterDuff.Mode.DST_IN)
                SelectMode.REPLACE -> {}
            }
            return fromMask(out).also { if (it == null) out.recycle() }
        }

        fun maskBytes(mask: Bitmap, w: Int, h: Int): ByteArray {
            val rb = mask.rowBytes
            val buf = ByteBuffer.allocate(rb * h)
            mask.copyPixelsToBuffer(buf)
            val raw = buf.array()
            if (rb == w) return raw
            val out = ByteArray(w * h)
            for (y in 0 until h) System.arraycopy(raw, y * rb, out, y * w, w)
            return out
        }

        /** Extracts an [x], [y], [w]×[h] slice of [mask] (clamped to its bounds, 0 outside) without leaking crop bitmaps. */
        fun maskBytesRegion(mask: Bitmap, x: Int, y: Int, w: Int, h: Int): ByteArray {
            if (x == 0 && y == 0 && w == mask.width && h == mask.height) return maskBytes(mask, w, h)
            val out = ByteArray(w * h)
            val x0 = maxOf(0, x); val y0 = maxOf(0, y)
            val x1 = minOf(mask.width, x + w); val y1 = minOf(mask.height, y + h)
            val cw = x1 - x0; val ch = y1 - y0
            if (cw <= 0 || ch <= 0) return out
            val slice = if (x0 == 0 && y0 == 0 && cw == mask.width && ch == mask.height) maskBytes(mask, cw, ch) else {
                val crop = Bitmap.createBitmap(mask, x0, y0, cw, ch)
                try { maskBytes(crop, cw, ch) } finally { if (crop !== mask) crop.recycle() }
            }
            if (cw == w && ch == h) return slice
            val dx = x0 - x; val dy = y0 - y
            for (r in 0 until ch) System.arraycopy(slice, r * cw, out, (dy + r) * w + dx, cw)
            return out
        }

        fun writeMaskBytes(mask: Bitmap, bytes: ByteArray, w: Int, h: Int) {
            val rb = mask.rowBytes
            val src = if (rb == w) bytes else ByteArray(rb * h).also { for (y in 0 until h) System.arraycopy(bytes, y * w, it, y * rb, w) }
            mask.copyPixelsFromBuffer(ByteBuffer.wrap(src))
        }

        private fun boundsOf(b: ByteArray, w: Int, h: Int): Rect? {
            var l = w; var t = h; var r = -1; var btm = -1
            for (y in 0 until h) {
                val row = y * w
                var rowAny = false
                for (x in 0 until w) if (b[row + x].toInt() != 0) {
                    rowAny = true
                    if (x < l) l = x
                    break
                }
                if (!rowAny) continue
                for (x in w - 1 downTo 0) if (b[row + x].toInt() != 0) { if (x > r) r = x; break }
                if (y < t) t = y
                btm = y
            }
            return if (r < 0) null else Rect(l, t, r + 1, btm + 1)
        }

        /**
         * Trace the 50% boundary of the mask as closed axis-aligned contours so stroke joins and
         * marching-ants dash phases stay continuous around corners. Large masks are traced on a
         * downsampled grid so the path stays cheap to stroke every frame.
         */
        private fun outlineOf(b: ByteArray, w: Int, h: Int, bounds: Rect): Path {
            val f = maxOf(1, (maxOf(bounds.width(), bounds.height()) + 1023) / 1024)
            val gw = (w + f - 1) / f; val gh = (h + f - 1) / f
            val gx0 = maxOf(0, bounds.left / f)
            val gx1 = minOf(gw, (bounds.right + f - 1) / f + 1)
            val gy0 = maxOf(0, bounds.top / f)
            val gy1 = minOf(gh, (bounds.bottom + f - 1) / f + 1)
            val cw = gx1 - gx0; val ch = gy1 - gy0
            val p = Path()
            if (cw <= 0 || ch <= 0) return p
            val state = ByteArray(cw * ch)
            for (cy in 0 until ch) {
                val y = minOf(h - 1, (gy0 + cy) * f + f / 2) * w
                val row = cy * cw
                for (cx in 0 until cw) {
                    val x = minOf(w - 1, (gx0 + cx) * f + f / 2)
                    if ((b[y + x].toInt() and 0xFF) >= 128) state[row + cx] = 0x10
                }
            }
            fun cellInside(cx: Int, cy: Int): Boolean =
                cx in 0 until cw && cy in 0 until ch && (state[cy * cw + cx].toInt() and 0x10) != 0
            for (cy in 0 until ch) for (cx in 0 until cw) {
                val idx = cy * cw + cx
                if ((state[idx].toInt() and 0x10) == 0) continue
                var edges = 0x10
                if (!cellInside(cx, cy - 1)) edges = edges or 1
                if (!cellInside(cx + 1, cy)) edges = edges or 2
                if (!cellInside(cx, cy + 1)) edges = edges or 4
                if (!cellInside(cx - 1, cy)) edges = edges or 8
                state[idx] = edges.toByte()
            }
            val dx = intArrayOf(1, 0, -1, 0)
            val dy = intArrayOf(0, 1, 0, -1)
            val vxOff = intArrayOf(0, 1, 1, 0)
            val vyOff = intArrayOf(0, 0, 1, 1)
            val ff = f.toFloat()
            for (sy in 0 until ch) for (sx in 0 until cw) {
                for (startDir in 0..3) {
                    val bit = 1 shl startDir
                    if ((state[sy * cw + sx].toInt() and bit) == 0) continue
                    var cx = sx; var cy = sy; var dir = startDir
                    p.moveTo((gx0 + cx + vxOff[dir]) * ff, (gy0 + cy + vyOff[dir]) * ff)
                    while (true) {
                        val idx = cy * cw + cx
                        val curBit = 1 shl dir
                        if ((state[idx].toInt() and curBit) == 0) break
                        state[idx] = (state[idx].toInt() and curBit.inv()).toByte()
                        val leftDir = (dir + 3) and 3
                        val fcx = cx + dx[dir]; val fcy = cy + dy[dir]
                        val dlx = fcx + dx[leftDir]; val dly = fcy + dy[leftDir]
                        val nextDir: Int
                        if (cellInside(dlx, dly)) {
                            cx = dlx; cy = dly; nextDir = leftDir
                        } else if (cellInside(fcx, fcy)) {
                            cx = fcx; cy = fcy; nextDir = dir
                        } else {
                            nextDir = (dir + 1) and 3
                        }
                        if (cx == sx && cy == sy && nextDir == startDir) break
                        if (nextDir != dir) {
                            dir = nextDir
                            p.lineTo((gx0 + cx + vxOff[dir]) * ff, (gy0 + cy + vyOff[dir]) * ff)
                        }
                    }
                    p.close()
                }
            }
            return p
        }

        /**
         * Exact Euclidean grow ([kind] > 0), shrink ([kind] < 0, including from canvas edges),
         * or border ([kind] == 0, [radius] px straddling the selection/canvas edge).
         */
        fun modifyBytes(src: ByteArray, w: Int, h: Int, radius: Int, kind: Int): ByteArray {
            if (radius < 1) return src.copyOf()
            val bounds = boundsOf(src, w, h) ?: return ByteArray(w * h)
            val pad = radius + 2
            val x0 = maxOf(0, bounds.left - pad); val y0 = maxOf(0, bounds.top - pad)
            val x1 = minOf(w, bounds.right + pad); val y1 = minOf(h, bounds.bottom + pad)
            val cw = x1 - x0; val ch = y1 - y0
            val out = ByteArray(w * h)
            val rSq = (radius + 0.5f) * (radius + 0.5f)
            val dIn = if (kind >= 0) Distance.squared(cw, ch) { i ->
                (src[(y0 + i / cw) * w + x0 + i % cw].toInt() and 0xFF) >= 128
            } else null
            val dOut = if (kind <= 0) Distance.squared(cw, ch) { i ->
                (src[(y0 + i / cw) * w + x0 + i % cw].toInt() and 0xFF) < 128
            }.also { d ->
                for (cy in 0 until ch) {
                    val gy = y0 + cy; val dyBorder = minOf(gy + 1, h - gy)
                    val row = cy * cw
                    for (cx in 0 until cw) {
                        val gx = x0 + cx
                        val bDist = minOf(dyBorder, minOf(gx + 1, w - gx)).toFloat()
                        val bSq = bDist * bDist
                        if (bSq < d[row + cx]) d[row + cx] = bSq
                    }
                }
            } else null
            for (cy in 0 until ch) {
                val srcRow = cy * cw; val dstRow = (y0 + cy) * w + x0
                for (cx in 0 until cw) {
                    val i = srcRow + cx
                    val selected = when {
                        kind > 0 -> dIn!![i] <= rSq
                        kind < 0 -> dOut!![i] > rSq
                        else -> dIn!![i] <= rSq && dOut!![i] <= rSq
                    }
                    if (selected) out[dstRow + cx] = -1
                }
            }
            return out
        }

        /** Three-pass box blur ≈ gaussian, on an 8-bit mask. */
        fun blurBytes(src: ByteArray, w: Int, h: Int, radius: Int): ByteArray {
            if (radius < 1 || w <= 0 || h <= 0) return src.copyOf()
            val bounds = boundsOf(src, w, h) ?: return ByteArray(w * h)
            val r = maxOf(1, radius / 2)
            val pad = 3 * r + 1
            val x0 = maxOf(0, bounds.left - pad); val y0 = maxOf(0, bounds.top - pad)
            val x1 = minOf(w, bounds.right + pad); val y1 = minOf(h, bounds.bottom + pad)
            val cw = x1 - x0; val ch = y1 - y0
            val a = IntArray(cw * ch)
            for (cy in 0 until ch) {
                val sRow = (y0 + cy) * w + x0; val dRow = cy * cw
                for (cx in 0 until cw) a[dRow + cx] = src[sRow + cx].toInt() and 0xFF
            }
            val tmp = IntArray(cw * ch)
            repeat(3) {
                boxH(a, tmp, cw, ch, r); boxV(tmp, a, cw, ch, r)
            }
            val out = ByteArray(w * h)
            for (cy in 0 until ch) {
                val sRow = cy * cw; val dRow = (y0 + cy) * w + x0
                for (cx in 0 until cw) out[dRow + cx] = a[sRow + cx].coerceIn(0, 255).toByte()
            }
            return out
        }

        fun boxH(src: IntArray, dst: IntArray, w: Int, h: Int, r: Int) {
            val div = 2 * r + 1
            fun rows(y0: Int, y1: Int) {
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
            if (w * h >= 16_384) parallelRows(h, ::rows) else rows(0, h)
        }

        fun boxV(src: IntArray, dst: IntArray, w: Int, h: Int, r: Int) {
            val div = 2 * r + 1
            fun cols(x0: Int, x1: Int) {
                val sums = IntArray(x1 - x0)
                for (i in -r..r) {
                    val row = i.coerceIn(0, h - 1) * w
                    for (x in x0 until x1) sums[x - x0] += src[row + x]
                }
                for (y in 0 until h) {
                    val outRow = y * w
                    val addRow = (y + r + 1).coerceAtMost(h - 1) * w
                    val subRow = (y - r).coerceAtLeast(0) * w
                    for (x in x0 until x1) {
                        val xi = x - x0
                        dst[outRow + x] = sums[xi] / div
                        sums[xi] += src[addRow + x] - src[subRow + x]
                    }
                }
            }
            if (w * h >= 16_384) parallelRows(w, ::cols) else cols(0, w)
        }
    }
}
