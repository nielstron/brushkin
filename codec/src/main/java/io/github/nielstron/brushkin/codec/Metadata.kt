package io.github.nielstron.brushkin.codec

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.InflaterInputStream

/** Metadata that a file carries besides its pixels. [exif] is the TIFF structure, without the "Exif" preamble of JPEG and some WebP files. */
data class ImageMetadata(val exif: ByteArray? = null, val xmp: ByteArray? = null, val iptc: ByteArray? = null,
    val jpegHeader: ByteArray? = null, val comment: String = "", val resolution: Int = 72) {
    companion object {
        fun read(data: ByteArray): ImageMetadata = readForImport(data).metadata

        internal fun readForImport(data: ByteArray): ImportedMetadata = try {
            readChunks(data)
        } catch (_: Exception) {
            // A damaged optional chunk need not prevent the image decoder from recovering the pixels.
            ImportedMetadata(ImageMetadata(), warning = true)
        }

        private fun readChunks(data: ByteArray): ImportedMetadata {
            var exif:ByteArray?=null;var xmp:ByteArray?=null;var iptc:ByteArray?=null;var jpeg:ByteArray?=null;var comment="";var resolution=72
            var riffExifStart: Int? = null
            var isPng = false
            var legacyPngExif: ByteArray? = null
            if(data.size>=2 && data[0]==0xff.toByte() && data[1]==0xd8.toByte()) {
                var p=2
                while(p+2<=data.size) {
                    require(data[p]==0xff.toByte())
                    while(p<data.size && data[p]==0xff.toByte()) p++
                    if(p>=data.size) break
                    val marker=data[p].toInt() and 255
                    p++
                    if(marker==0xd9) break
                    if(marker==0x01 || marker in 0xd0..0xd8) continue
                    require(p+2<=data.size)
                    val n=((data[p].toInt() and 255) shl 8)+(data[p+1].toInt() and 255)
                    require(n>=2 && p+n<=data.size)
                    if(marker==0xda) {jpeg=data.copyOfRange(0,p+n);break}
                    if (marker == 0xe0 || marker == 0xe1 || marker == 0xed || marker == 0xfe) {
                        val b=data.copyOfRange(p+2,p+n)
                        if(marker==0xe0 && b.startsWithBytes(JFIF_HEADER) && b.size>=12) {
                            val density=((b[8].toInt() and 255) shl 8)+(b[9].toInt() and 255)
                            if(density>0)resolution=when(b[7].toInt()){1->density;2->(density*2.54).toInt();else->resolution}
                        }
                        if(marker==0xe1 && exif==null && b.startsWithBytes(EXIF_PREAMBLE))exif=b
                        if(marker==0xe1 && b.startsWithBytes(XMP_HEADER))xmp=b.copyOfRange(XMP_HEADER.size,b.size)
                        if(marker==0xed)iptc=b
                        if(marker==0xfe)comment=b.toString(Charsets.UTF_8)
                    }
                    p+=n
                }
            } else if(data.size>=8 && data[0]==137.toByte() && data.copyOfRange(1,4).toString(Charsets.US_ASCII)=="PNG") {
                isPng = true
                for((type,b) in pngChunks(data, PNG_METADATA_CHUNKS)) when(type) {
                    "eXIf" -> exif=b
                    "pHYs" -> if(b.size==9 && b[8]==1.toByte())resolution=(ByteBuffer.wrap(b,0,4).int*0.0254).toInt().coerceAtLeast(1)
                    "tEXt" -> {
                        val end = b.indexOf(0)
                        if (end < 0) continue
                        val key=String(b,0,end,Charsets.ISO_8859_1)
                        val text=b.copyOfRange(end+1,b.size).toString(Charsets.UTF_8)
                        if(key=="Raw profile type exif") legacyPngExif = readPngRawExif(text)
                        if(key=="Comment")comment=text
                        if(key=="Raw profile type iptc") {
                            val hex=text.trim().lines().drop(2).joinToString("").filterNot{it.isWhitespace()}
                            if(hex.length % 2 == 0) iptc=hex.hexToByteArray()
                        }
                    }
                    "zTXt" -> {
                        val end = b.indexOf(0)
                        if (end > 0 && String(b, 0, end, Charsets.ISO_8859_1) == "Raw profile type exif") {
                            require(end + 1 < b.size && b[end + 1] == 0.toByte())
                            val profile = InflaterInputStream(b.inputStream(end + 2, b.size - end - 2)).bufferedReader(Charsets.US_ASCII).use { it.readText() }
                            legacyPngExif = readPngRawExif(profile)
                        }
                    }
                    "iTXt" -> {
                        val end = b.indexOf(0)
                        if (end < 0 || end + 3 > b.size) continue
                        val name=String(b,0,end,Charsets.ISO_8859_1)
                        val start=end+1
                        if(name=="XML:com.adobe.xmp" || name=="Comment") {
                            val compressed=b[start].toInt()==1;var pos=start+2
                            repeat(2){while(pos<b.size && b[pos]!=0.toByte())pos++;pos++}
                            if(pos<=b.size) {
                                val payload=b.copyOfRange(pos,b.size)
                                val decoded=if(compressed) InflaterInputStream(payload.inputStream()).use{it.readBytes()} else payload
                                if(name=="XML:com.adobe.xmp") xmp=decoded else comment=decoded.toString(Charsets.UTF_8)
                            }
                        }
                    }
                }
            } else if(data.size>=12 && String(data,0,4,Charsets.US_ASCII)=="RIFF" && String(data,8,4,Charsets.US_ASCII)=="WEBP") {
                val riffSize = ByteBuffer.wrap(data, 4, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xffffffffL
                val riffEnd = minOf(data.size.toLong(), 8L + riffSize).toInt()
                var p=12
                while (p <= riffEnd - 8) {
                    val type = String(data, p, 4, Charsets.US_ASCII)
                    val size = ByteBuffer.wrap(data, p + 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
                    val start = p + 8
                    require(size in 0..(riffEnd - start))
                    val end = start + size
                    when (type) {
                        "EXIF" -> {
                            exif = data.copyOfRange(start, end)
                            riffExifStart = start
                        }
                        "XMP " -> xmp = data.copyOfRange(start, end)
                        "IPTC" -> iptc = data.copyOfRange(start, end)
                    }
                    p = end + (size and 1)
                }
            }
            // JPEG APP1 and some WebP encoders prefix the TIFF data. Its offsets start at the TIFF header.
            exif = exif ?: legacyPngExif
            val xmpOrientation = if (isPng) xmp?.let(::pngXmpOrientation) ?: 1 else 1
            val prefixed = exif?.startsWithBytes(EXIF_PREAMBLE) == true
            val tiff = exif?.let { if (prefixed) it.copyOfRange(EXIF_PREAMBLE.size, it.size) else it }
            val otherMetadata = ImageMetadata(xmp = xmp, iptc = iptc, jpegHeader = jpeg, comment = comment, resolution = resolution)
            if (tiff == null) return ImportedMetadata(otherMetadata, xmpOrientation, applyPngOrientation = isPng && xmpOrientation in 2..8)
            return try {
                val exifData = ExifTiff(tiff)
                val b = exifData.buffer
                var density: Double? = null
                var unit = 2
                var orientation = xmpOrientation
                exifData.visitEntries { primary, entry, tag, type ->
                    if (primary) when {
                        tag == 0x112 && type == 3 -> orientation = b.getShort(entry + 8).toInt() and 0xffff
                        tag == 0x128 && type == 3 -> unit = b.getShort(entry + 8).toInt() and 0xffff
                        tag == 0x11a && type == 5 -> {
                            val offset = b.getInt(entry + 8)
                            val numerator = b.getInt(offset).toLong() and 0xffffffffL
                            val denominator = b.getInt(offset + 4).toLong() and 0xffffffffL
                            if (denominator != 0L) density = numerator.toDouble() / denominator
                        }
                    }
                }
                val dpi = density?.let { (it * if (unit == 3) 2.54 else 1.0).toInt().coerceAtLeast(1) }
                val preamble = riffExifStart?.takeIf { prefixed }
                ImportedMetadata(otherMetadata.copy(exif = tiff, resolution = dpi ?: resolution), orientation, webpExifPreamble = preamble, applyPngOrientation = isPng && orientation in 2..8)
            } catch (_: IllegalArgumentException) {
                ImportedMetadata(otherMetadata, xmpOrientation, warning = true, applyPngOrientation = isPng && xmpOrientation in 2..8)
            }
        }
    }
}

internal data class ImportedMetadata(
    val metadata: ImageMetadata,
    val orientation: Int = 1,
    val warning: Boolean = false,
    private val webpExifPreamble: Int? = null,
    val applyPngOrientation: Boolean = false,
) {
    /** Decode unrotated PNG pixels consistently across platform versions. Color and animation
     * chunks remain intact. Brushkin has already read the EXIF and text into the document. */
    fun pngDecoderInput(data: ByteArray): ByteArray {
        val removed = pngChunkOffsets(data).filter { start ->
            String(data, start + 4, 4, Charsets.US_ASCII) in PNG_ORIENTATION_CHUNKS
        }.map { start -> start until (start + 12 + ByteBuffer.wrap(data, start, 4).int) }.toList()
        val result = ByteArray(data.size - removed.sumOf { it.last - it.first + 1 })
        var from = 0
        var to = 0
        for (range in removed) {
            data.copyInto(result, to, from, range.first)
            to += range.first - from
            from = range.last + 1
        }
        data.copyInto(result, to, from)
        return result
    }

    /** Android's WebP decoder expects the EXIF chunk to start at the TIFF header. */
    fun webpDecoderInput(data: ByteArray): ByteArray {
        val start = webpExifPreamble ?: return data
        if (orientation !in 2..8) return data
        val removed = EXIF_PREAMBLE.size
        val result = ByteArray(data.size - removed)
        data.copyInto(result, endIndex = start)
        data.copyInto(result, destinationOffset = start, startIndex = start + removed)
        val riff = ByteBuffer.wrap(result).order(ByteOrder.LITTLE_ENDIAN)
        riff.putInt(4, riff.getInt(4) - removed)
        riff.putInt(start - 4, riff.getInt(start - 4) - removed)
        return result
    }
}

/** The two TIFF directories that Brushkin reads and updates: the primary image and its optional EXIF IFD. */
class ExifTiff(bytes: ByteArray) {
    val buffer: ByteBuffer = ByteBuffer.wrap(bytes)

    init {
        require(bytes.size >= 8)
        buffer.order(when (buffer.getShort(0).toInt()) {
            0x4949 -> ByteOrder.LITTLE_ENDIAN
            0x4d4d -> ByteOrder.BIG_ENDIAN
            else -> throw IllegalArgumentException("Invalid TIFF byte order")
        })
        require(buffer.getShort(2).toInt() == 42)
    }

    /** Returns the position of the primary directory's next-IFD pointer, used to replace its thumbnail. */
    fun visitEntries(visit: (primary: Boolean, entry: Int, tag: Int, type: Int) -> Unit): Int {
        var exifDirectory: Int? = null
        fun directory(offset: Int, primary: Boolean): Int {
            require(offset in 8..buffer.limit() - 6)
            val count = buffer.getShort(offset).toInt() and 0xffff
            require(count <= (buffer.limit() - offset - 6) / 12)
            repeat(count) { i ->
                val entry = offset + 2 + 12 * i
                val tag = buffer.getShort(entry).toInt() and 0xffff
                val type = buffer.getShort(entry + 2).toInt() and 0xffff
                if ((tag == 0x11a || tag == 0x11b) && type == 5) {
                    require(buffer.getInt(entry + 8) in 8..buffer.limit() - 8)
                }
                if (tag == 0x8769) {
                    require(primary && exifDirectory == null && type == 4 && buffer.getInt(entry + 4) == 1)
                    exifDirectory = buffer.getInt(entry + 8)
                }
                visit(primary, entry, tag, type)
            }
            return offset + 2 + 12 * count
        }
        val next = directory(buffer.getInt(4), true)
        exifDirectory?.let { directory(it, false) }
        return next
    }
}
val EXIF_PREAMBLE = "Exif\u0000\u0000".toByteArray(Charsets.US_ASCII)
val XMP_HEADER="http://ns.adobe.com/xap/1.0/\u0000".toByteArray()
private val JFIF_HEADER = "JFIF\u0000".toByteArray(Charsets.US_ASCII)
private fun ByteArray.startsWithBytes(prefix:ByteArray)=size>=prefix.size && prefix.indices.all{this[it]==prefix[it]}
private val PNG_ORIENTATION_CHUNKS = setOf("eXIf", "tEXt", "zTXt", "iTXt")
private val PNG_METADATA_CHUNKS = PNG_ORIENTATION_CHUNKS + "pHYs"
private fun pngChunkOffsets(data: ByteArray): Sequence<Int> = sequence {
    var p = 8
    while (p <= data.size - 12) {
        val size = ByteBuffer.wrap(data, p, 4).int
        require(size in 0..data.size - p - 12)
        yield(p)
        if (data[p + 4] == 'I'.code.toByte() && data[p + 5] == 'E'.code.toByte() &&
            data[p + 6] == 'N'.code.toByte() && data[p + 7] == 'D'.code.toByte()) break
        p += size + 12
    }
}
/** The chunks of a PNG file (all, or those in [include]) as type and payload. */
fun pngChunks(data: ByteArray, include: Set<String>? = null): Sequence<Pair<String, ByteArray>> =
    pngChunkOffsets(data).mapNotNull { p ->
        val type = String(data, p + 4, 4, Charsets.US_ASCII)
        if (include != null && type !in include) null
        else type to data.copyOfRange(p + 8, p + 8 + ByteBuffer.wrap(data, p, 4).int)
    }
