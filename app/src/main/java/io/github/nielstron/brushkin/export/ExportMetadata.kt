package io.github.nielstron.brushkin.export

import android.graphics.Bitmap
import android.util.Base64
import io.github.nielstron.brushkin.engine.Ora
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.LocalDateTime
import java.util.zip.CRC32
import java.util.zip.DeflaterOutputStream
import java.util.zip.InflaterInputStream

/** Original metadata is kept with the document, independently of image pixels. */
data class ExportMetadata(val exif: ByteArray? = null, val xmp: ByteArray? = null, val iptc: ByteArray? = null,
    val jpegHeader: ByteArray? = null, val comment: String = "", val resolution: Int = 72, val animationLoops: Int? = null) {
    fun toJson() = JSONObject().apply {
        for ((name, value) in listOf("exif" to exif,"xmp" to xmp,"iptc" to iptc,"jpeg" to jpegHeader))
            value?.let { put(name, Base64.encodeToString(it, Base64.NO_WRAP)) }
        put("comment", comment); put("resolution", resolution); animationLoops?.let { put("animationLoops",it) }
    }.toString()
    companion object {
        fun fromJson(text: String): ExportMetadata {
            val j=JSONObject(text)
            fun read(k:String)=if(j.has(k)) Base64.decode(j.getString(k),Base64.NO_WRAP) else null
            return ExportMetadata(read("exif"),read("xmp"),read("iptc"),read("jpeg"),j.optString("comment"), j.optInt("resolution",72), if(j.has("animationLoops")) j.getInt("animationLoops") else null)
        }
        fun read(data: ByteArray): ExportMetadata = readForImport(data).metadata

        internal fun readForImport(data: ByteArray): ImportedMetadata = try {
            readChunks(data)
        } catch (_: Exception) {
            // A damaged optional chunk need not prevent the image decoder from recovering the pixels.
            ImportedMetadata(ExportMetadata(), warning = true)
        }

        private fun readChunks(data: ByteArray): ImportedMetadata {
            var exif:ByteArray?=null;var xmp:ByteArray?=null;var iptc:ByteArray?=null;var jpeg:ByteArray?=null;var comment="";var resolution=72
            var riffExifStart: Int? = null
            var isPng = false
            var legacyPngExif: ByteArray? = null
            if(data.size>=2 && data[0]==0xff.toByte() && data[1]==0xd8.toByte()) {
                var p=2
                while(p+4<=data.size) {
                    require(data[p]==0xff.toByte());val marker=data[p+1].toInt() and 255
                    if(marker==0xd9)break
                    val n=((data[p+2].toInt() and 255) shl 8)+(data[p+3].toInt() and 255)
                    if(marker==0xda) {jpeg=data.copyOfRange(0,p+2+n);break}
                    val b=data.copyOfRange(p+4,p+2+n)
                    if(marker==0xe0 && b.startsWithBytes("JFIF\u0000".toByteArray()) && b.size>=12) {
                        val density=((b[8].toInt() and 255) shl 8)+(b[9].toInt() and 255)
                        if(density>0)resolution=when(b[7].toInt()){1->density;2->(density*2.54).toInt();else->resolution}
                    }
                    if(marker==0xe1 && b.startsWithBytes(EXIF_PREAMBLE))exif=b
                    if(marker==0xe1 && b.startsWithBytes(XMP_HEADER))xmp=b.copyOfRange(XMP_HEADER.size,b.size)
                    if(marker==0xed)iptc=b
                    if(marker==0xfe)comment=b.toString(Charsets.UTF_8)
                    p+=2+n
                }
            } else if(data.size>=8 && data[0]==137.toByte() && data.copyOfRange(1,4).toString(Charsets.US_ASCII)=="PNG") {
                isPng = true
                for((type,b) in pngChunks(data, PNG_METADATA_CHUNKS)) when(type) {
                    "eXIf" -> exif=b
                    "pHYs" -> if(b.size==9 && b[8]==1.toByte())resolution=(ByteBuffer.wrap(b,0,4).int*0.0254).toInt().coerceAtLeast(1)
                    "tEXt" -> {
                        val key=b.takeWhile{it!=0.toByte()}.toByteArray().toString(Charsets.UTF_8)
                        val text=b.copyOfRange(key.toByteArray().size+1,b.size).toString(Charsets.UTF_8)
                        if(key=="Raw profile type exif") legacyPngExif = readPngRawExif(text)
                        if(key=="Comment")comment=text
                        if(key=="Raw profile type iptc") {val hex=text.trim().lines().drop(2).joinToString("").filterNot{it.isWhitespace()};iptc=hex.chunked(2).map{it.toInt(16).toByte()}.toByteArray()}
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
                        val name=b.takeWhile{it!=0.toByte()}.toByteArray().toString(Charsets.UTF_8)
                        val start=name.toByteArray().size+1
                        if(name=="XML:com.adobe.xmp") {
                            val compressed=b[start].toInt()==1;var pos=start+2
                            repeat(2){while(b[pos]!=0.toByte())pos++;pos++}
                            val payload=b.copyOfRange(pos,b.size);xmp=if(compressed)payload.inputStream().let{InflaterInputStream(it).readBytes()}else payload
                        }
                        if(name=="Comment") {var pos=start+2;repeat(2){while(b[pos]!=0.toByte())pos++;pos++};comment=b.copyOfRange(pos,b.size).toString(Charsets.UTF_8)}
                    }
                }
            } else if(data.size>=12 && data.copyOfRange(0,4).toString(Charsets.US_ASCII)=="RIFF") {
                var p=12
                while (p <= data.size - 8) {
                    val type = String(data, p, 4, Charsets.US_ASCII)
                    val size = ByteBuffer.wrap(data, p + 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
                    val start = p + 8
                    require(size >= 0 && size <= data.size - start - (size and 1))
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
            val otherMetadata = ExportMetadata(xmp = xmp, iptc = iptc, jpegHeader = jpeg, comment = comment, resolution = resolution)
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
    val metadata: ExportMetadata,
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
private class ExifTiff(bytes: ByteArray) {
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
private val EXIF_PREAMBLE = "Exif\u0000\u0000".toByteArray(Charsets.US_ASCII)
private val XMP_HEADER="http://ns.adobe.com/xap/1.0/\u0000".toByteArray()
private fun ByteArray.startsWithBytes(prefix:ByteArray)=size>=prefix.size && prefix.indices.all{this[it]==prefix[it]}
private val PNG_ORIENTATION_CHUNKS = setOf("eXIf", "tEXt", "zTXt", "iTXt")
private val PNG_METADATA_CHUNKS = PNG_ORIENTATION_CHUNKS + "pHYs"
private fun pngChunkOffsets(data: ByteArray): Sequence<Int> = sequence {
    var p = 8
    while (p <= data.size - 12) {
        val size = ByteBuffer.wrap(data, p, 4).int
        require(size in 0..data.size - p - 12)
        yield(p)
        p += size + 12
    }
}
private fun pngChunks(data: ByteArray, include: Set<String>? = null): Sequence<Pair<String, ByteArray>> =
    pngChunkOffsets(data).mapNotNull { p ->
        val type = String(data, p + 4, 4, Charsets.US_ASCII)
        if (include != null && type !in include) null
        else type to data.copyOfRange(p + 8, p + 8 + ByteBuffer.wrap(data, p, 4).int)
    }
private fun pngChunk(type:String,payload:ByteArray):ByteArray {
    val out=ByteArrayOutputStream();val d=DataOutputStream(out);d.writeInt(payload.size);d.writeBytes(type);d.write(payload)
    d.writeInt(CRC32().apply{update(type.toByteArray());update(payload)}.value.toInt());return out.toByteArray()
}
private fun pngText(key:String,value:ByteArray)=key.toByteArray()+byteArrayOf(0,0,0,0,0)+value

/** Correct orientation/dimensions after editing; discard stale embedded thumbnails. */
private fun normalizedExif(original:ByteArray?,width:Int,height:Int,thumbnail:ByteArray?,resolution:Int,cmyk:Boolean):ByteArray? {
    if(original==null && thumbnail==null)return null
    val src=original?.copyOf() ?: byteArrayOf(73,73,42,0,8,0,0,0,0,0,0,0,0,0)
    val tiff = ExifTiff(original ?: src)
    val order = tiff.buffer.order()
    val b = ByteBuffer.wrap(src).order(order)
    val next = tiff.visitEntries { _, p, tag, type ->
        val value=when(tag){0x112->1;0x100,0xa002->width;0x101,0xa003->height;0x128->2;0xa001->if(cmyk)65535 else 1;else->null}
        if((tag==0x11a||tag==0x11b)&&type==5){val offset=tiff.buffer.getInt(p+8);b.putInt(offset,resolution);b.putInt(offset+4,1)}
        if(value!=null && tiff.buffer.getInt(p+4)==1){if(type==3)b.putShort(p+8,value.toShort())else if(type==4)b.putInt(p+8,value)}
    }
    b.putInt(next,if(thumbnail==null)0 else src.size)
    if(thumbnail==null)return src
    val dir=ByteBuffer.allocate(42).order(order);dir.putShort(3)
    fun entry(tag:Int,type:Int,value:Int){dir.putShort(tag.toShort());dir.putShort(type.toShort());dir.putInt(1);if(type==3){dir.putShort(value.toShort());dir.putShort(0)}else dir.putInt(value)}
    entry(0x103,3,6);entry(0x201,4,src.size+42);entry(0x202,4,thumbnail.size);dir.putInt(0)
    return src+dir.array()+thumbnail
}

fun addExportMetadata(encoded:ByteArray,source:Bitmap,options:ImageExportOptions,metadata:ExportMetadata,icc:ByteArray?,background:Int):ByteArray {
    val thumb=if(options.saveThumbnail){val factor=minOf(128f/source.width,128f/source.height,1f);val b=Bitmap.createScaledBitmap(source,maxOf(1,(source.width*factor).toInt()),maxOf(1,(source.height*factor).toInt()),true);try{Ora.encode(b,"jpg",75)}finally{if(b!==source)b.recycle()}}else null
    fun exportExif(original: ByteArray?) = normalizedExif(original, source.width, source.height, thumb, options.resolution, options.format == ImageFormat.JPEG && options.cmyk)
    val exif = try {
        exportExif(metadata.exif.takeIf { options.saveExif })
    } catch (_: IllegalArgumentException) {
        // Projects written by older versions can contain EXIF that was never validated.
        exportExif(null)
    }
    val xmp=metadata.xmp.takeIf{options.saveXmp}?.let(::normalizedXmpOrientation);val iptc=metadata.iptc.takeIf{options.saveIptc};val profile=icc.takeIf{options.saveProfile && !(options.format==ImageFormat.JPEG && options.cmyk)}
    val comment=options.comment.takeIf{options.saveComment && it.isNotEmpty()}
    return when(options.format) {
        ImageFormat.GIF -> encoded
        ImageFormat.JPEG -> {
            val out=ByteArrayOutputStream();out.write(encoded,0,2)
            fun marker(type:Int,b:ByteArray){require(b.size<=65533){"Metadata is too large for a JPEG marker"};out.write(255);out.write(type);out.write((b.size+2) shr 8);out.write((b.size+2) and 255);out.write(b)}
            exif?.let{marker(0xe1,EXIF_PREAMBLE+it)};xmp?.let{marker(0xe1,XMP_HEADER+it)};iptc?.let{marker(0xed,it)}
            profile?.asList()?.chunked(65519)?.let{parts->parts.forEachIndexed{i,v->marker(0xe2,"ICC_PROFILE\u0000".toByteArray()+byteArrayOf((i+1).toByte(),parts.size.toByte())+v.toByteArray())}}
            comment?.let{marker(0xfe,it.toByteArray())};out.write(encoded,2,encoded.size-2);out.toByteArray()
        }
        ImageFormat.PNG -> {
            val out=ByteArrayOutputStream();out.write(encoded,0,8)
            for((type,b) in pngChunks(encoded)) {
                out.write(pngChunk(type,b))
                if(type=="IHDR") {
                    exif?.let{out.write(pngChunk("eXIf",it))};xmp?.let{out.write(pngChunk("iTXt",pngText("XML:com.adobe.xmp",it)))}
                    profile?.let{val z=ByteArrayOutputStream();DeflaterOutputStream(z).use{stream->stream.write(it)};out.write(pngChunk("iCCP","sRGB".toByteArray()+byteArrayOf(0,0)+z.toByteArray()))}
                    if(options.saveBackground){val isGray=options.pngFormat.ordinal>=5;val depth=if(options.pngFormat in listOf(PngPixelFormat.RGB16,PngPixelFormat.RGBA16,PngPixelFormat.GRAY16,PngPixelFormat.GRAYA16))16 else 8
                        val r=(background shr 16)and 255;val g=(background shr 8)and 255;val bl=background and 255;val values=if(isGray)listOf((299*r+587*g+114*bl+500)/1000)else listOf(r,g,bl)
                        val z=ByteArrayOutputStream();DataOutputStream(z).use{d->values.forEach{d.writeShort(if(depth==16)it*257 else it)}};out.write(pngChunk("bKGD",z.toByteArray()))}
                    if(options.saveOffset)out.write(pngChunk("oFFs",ByteArray(9)))
                    if(options.saveResolution){val z=ByteBuffer.allocate(9).putInt((options.resolution/0.0254).toInt()).putInt((options.resolution/0.0254).toInt()).put(1).array();out.write(pngChunk("pHYs",z))}
                    if(options.saveCreationTime){val t=LocalDateTime.now(java.time.ZoneOffset.UTC);out.write(pngChunk("tIME",ByteBuffer.allocate(7).putShort(t.year.toShort()).put(t.monthValue.toByte()).put(t.dayOfMonth.toByte()).put(t.hour.toByte()).put(t.minute.toByte()).put(t.second.toByte()).array()))}
                    comment?.let{out.write(pngChunk("iTXt",pngText("Comment",it.toByteArray())))}
                    iptc?.let{val hex=it.joinToString(""){v->"%02x".format(v)};out.write(pngChunk("tEXt",("Raw profile type iptc\u0000\niptc\n${it.size}\n$hex\n").toByteArray()))}
                }
            };out.toByteArray()
        }
        ImageFormat.WEBP -> NativeExport.webpMetadata(encoded,exif,xmp,profile)
    }
}
