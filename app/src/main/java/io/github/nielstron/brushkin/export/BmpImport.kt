package io.github.nielstron.brushkin.export

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Normalize BMP header variants that Android either rejects or decodes without their alpha mask. */
internal object BmpImport {
    private const val FILE_HEADER = 14
    private const val CORE_HEADER = 12
    private const val INFO_HEADER = 40
    private const val V3_HEADER = 56
    private const val V4_HEADER = 108
    private const val V5_HEADER = 124
    private const val BITFIELDS = 3
    private const val JPEG = 4
    private const val PNG = 5
    private const val ALPHABITFIELDS = 6

    fun decoderInput(data: ByteArray): ByteArray? {
        if (data.size < CORE_HEADER) return null
        val header = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        if (data[0] != 'B'.code.toByte() || data[1] != 'M'.code.toByte()) return wrapPackedDib(data, header)
        if (data.size < FILE_HEADER + CORE_HEADER) return null
        val dibSize = header.getInt(FILE_HEADER)
        if (dibSize !in CORE_HEADER..data.size - FILE_HEADER) return null
        val start = header.getInt(10)
        if (start !in FILE_HEADER + dibSize..data.size) return null
        if (dibSize == CORE_HEADER) {
            // Some OS/2 images omit the unused entries at the end of a 3-byte palette.
            val depth = header.getShort(24).toInt()
            if (depth !in setOf(1, 4, 8)) return null
            val tableStart = FILE_HEADER + CORE_HEADER
            val paletteBytes = start - tableStart
            val missing = (1 shl depth) * 3 - paletteBytes
            if (missing <= 0 || paletteBytes == 0 || paletteBytes % 3 != 0) return null
            return insertGap(data, start, start, missing).array()
        }
        if (dibSize < INFO_HEADER || dibSize == 64) return null // OS/2 uses different compression codes.
        val compression = header.getInt(30)
        if (compression == 0 && start == FILE_HEADER + dibSize) {
            restoreIndexedOffset(data, header, start)?.let { return it }
        }
        if (compression == PNG || compression == JPEG) return embeddedImage(data, header, start, compression)
        val explicitAlpha = (dibSize == V3_HEADER && compression == BITFIELDS) ||
            (dibSize == INFO_HEADER && compression == ALPHABITFIELDS)
        if (explicitAlpha && start >= FILE_HEADER + V3_HEADER && header.getInt(FILE_HEADER + 52) != 0) {
            // The four masks occupy identical offsets in CE, V3 and V4. Android reads alpha in V4.
            val result = insertGap(data, start, FILE_HEADER + V3_HEADER, V4_HEADER - V3_HEADER)
            result.putInt(FILE_HEADER, V4_HEADER)
            result.putInt(30, BITFIELDS)
            result.putInt(FILE_HEADER + V3_HEADER, 0x73524742) // LCS_sRGB
            return result.array()
        }
        return null
    }

    /** A packed scanline image can declare the start of its palette as the start of its pixels. */
    private fun restoreIndexedOffset(data: ByteArray, header: ByteBuffer, tableStart: Int): ByteArray? {
        val depth = header.getShort(28).toInt()
        if (depth !in setOf(1, 2, 4, 8)) return null
        val tableEntries = header.getInt(46).takeUnless { it == 0 } ?: (1 shl depth)
        if (tableEntries !in 1..(1 shl depth)) return null
        val start = tableStart + 4L * tableEntries
        val width = header.getInt(18)
        val height = kotlin.math.abs(header.getInt(22).toLong())
        if (width <= 0 || height == 0L) return null
        val rowBytes = (width.toLong() * depth + 7) / 8
        val stride = (rowBytes + 3) and -4L
        if (height > Int.MAX_VALUE / stride) return null
        val end = start + height * stride
        // Preserve every pixel. At most the alignment padding of the final row may be absent.
        if (end > Int.MAX_VALUE || data.size.toLong() !in end - (stride - rowBytes)..end) return null
        val result = ByteBuffer.wrap(data.copyOf(end.toInt())).order(ByteOrder.LITTLE_ENDIAN)
        result.putInt(2, result.capacity())
        result.putInt(10, start.toInt())
        return result.array()
    }

    private fun embeddedImage(data: ByteArray, header: ByteBuffer, start: Int, compression: Int): ByteArray {
        val size = header.getInt(34)
        require(size in 8..data.size - start) { "Incomplete compressed BMP image" }
        val matches = if (compression == JPEG) {
            data[start] == 0xff.toByte() && data[start + 1] == 0xd8.toByte()
        } else {
            header.getLong(start) == 0x0A1A0A0D474E5089L
        }
        require(matches) { "Invalid compressed BMP image" }
        return data.copyOfRange(start, start + size)
    }

    private fun insertGap(data: ByteArray, pixelOffset: Int, at: Int, count: Int): ByteBuffer {
        val result = ByteBuffer.allocate(Math.addExact(data.size, count)).order(ByteOrder.LITTLE_ENDIAN)
        data.copyInto(result.array(), endIndex = at)
        data.copyInto(result.array(), destinationOffset = at + count, startIndex = at)
        result.putInt(2, result.capacity())
        result.putInt(10, pixelOffset + count)
        return result
    }

    /** Clipboard DIBs start at the bitmap info header. Reconstruct bfOffBits from its masks and table. */
    private fun wrapPackedDib(data: ByteArray, header: ByteBuffer): ByteArray? {
        val dibSize = header.getInt(0)
        if (dibSize != INFO_HEADER && dibSize != 52 && dibSize != V3_HEADER &&
            dibSize != V4_HEADER && dibSize != V5_HEADER) return null
        if (dibSize > data.size || header.getInt(4) <= 0 || header.getInt(8) == 0 || header.getShort(12).toInt() != 1) return null
        val depth = header.getShort(14).toInt()
        val compression = header.getInt(16)
        if (depth !in setOf(0, 1, 2, 4, 8, 16, 24, 32) || compression !in 0..ALPHABITFIELDS) return null
        if (depth == 0 && compression != JPEG && compression != PNG) return null
        val maskBytes = if (dibSize != INFO_HEADER) 0 else when (compression) {
            BITFIELDS -> 12
            ALPHABITFIELDS -> 16
            else -> 0
        }
        val colorsUsed = header.getInt(32).toLong() and 0xffffffffL
        val palette = if (colorsUsed == 0L && depth in 1..8) 1L shl depth else colorsUsed
        val pixelOffset = dibSize.toLong() + maskBytes + palette * 4
        if (pixelOffset >= data.size) return null
        val result = insertGap(data, pixelOffset.toInt(), 0, FILE_HEADER)
        result.putShort(0, 0x4d42)
        return result.array()
    }
}
