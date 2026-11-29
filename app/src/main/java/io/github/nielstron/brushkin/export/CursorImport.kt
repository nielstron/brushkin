package io.github.nielstron.brushkin.export

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Android bounds each CUR image by its directory length. Some writers store only the bitmap
 * length there, omitting the DIB header, palette, or row padding from their count. */
internal fun cursorDecoderInput(data: ByteArray): ByteArray {
    if (data.size < 22 || data[0] != 0.toByte() || data[1] != 0.toByte() ||
        data[2] != 2.toByte() || data[3] != 0.toByte()) return data
    val bytes = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
    val count = bytes.getShort(4).toInt() and 0xffff
    val directoryEnd = 6 + 16 * count
    if (count == 0 || directoryEnd > data.size) return data

    val offsets = IntArray(count) { bytes.getInt(6 + it * 16 + 12) }
    offsets.sort()
    var repaired: ByteBuffer? = null
    for (i in 0 until count) {
        val entry = 6 + i * 16
        val start = bytes.getInt(entry + 12)
        if (start !in directoryEnd..data.size - 40) continue
        // Only recover an uncompressed Windows DIB with a full color plane and 1-bit AND mask.
        val header = bytes.getInt(start)
        if (header !in intArrayOf(40, 52, 56, 108, 124) || header > data.size - start) continue
        fun dimension(index: Int) = (bytes.get(index).toInt() and 0xff).let { if (it == 0) 256 else it }
        val width = dimension(entry)
        val height = dimension(entry + 1)
        if (bytes.getInt(start + 4) != width || bytes.getInt(start + 8) != height * 2 ||
            bytes.getShort(start + 12).toInt() != 1 || bytes.getInt(start + 16) != 0) continue
        val depth = bytes.getShort(start + 14).toInt()
        if (depth !in intArrayOf(1, 2, 4, 8, 16, 24, 32)) continue
        val colorsUsed = bytes.getInt(start + 32).toLong() and 0xffffffffL
        val colors = if (colorsUsed == 0L && depth <= 8) 1L shl depth else colorsUsed
        fun rowBytes(bits: Int) = (width * bits + 31) / 32 * 4
        val required = header + colors * 4 + height * (rowBytes(depth) + rowBytes(1))
        val declared = bytes.getInt(entry + 8).toLong() and 0xffffffffL
        if (declared >= required) continue
        // Find the first strictly later resource even when multiple entries share an offset.
        val after = offsets.binarySearch(start + 1)
        val next = offsets.getOrNull(if (after >= 0) after else -after - 1) ?: data.size
        if (required > minOf(next, data.size) - start) continue
        val output = repaired ?: ByteBuffer.wrap(data.copyOf()).order(ByteOrder.LITTLE_ENDIAN).also { repaired = it }
        output.putInt(entry + 8, required.toInt())
    }
    return repaired?.array() ?: data
}
