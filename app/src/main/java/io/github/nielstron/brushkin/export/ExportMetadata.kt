package io.github.nielstron.brushkin.export

import android.graphics.Bitmap
import android.util.Base64
import io.github.nielstron.brushkin.codec.EXIF_PREAMBLE
import io.github.nielstron.brushkin.codec.ExifTiff
import io.github.nielstron.brushkin.codec.ImageMetadata
import io.github.nielstron.brushkin.codec.NativeExport
import io.github.nielstron.brushkin.codec.XMP_HEADER
import io.github.nielstron.brushkin.codec.normalizedXmpOrientation
import io.github.nielstron.brushkin.codec.pngChunks
import io.github.nielstron.brushkin.engine.Ora
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.time.LocalDateTime
import java.util.zip.CRC32
import java.util.zip.DeflaterOutputStream
import org.json.JSONObject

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
        fun read(data: ByteArray): ExportMetadata = from(ImageMetadata.read(data))
        fun from(m: ImageMetadata, animationLoops: Int? = null) =
            ExportMetadata(m.exif, m.xmp, m.iptc, m.jpegHeader, m.comment, m.resolution, animationLoops)
    }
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
    val padded = if (thumbnail != null && src.size % 2 != 0) src + byteArrayOf(0) else src
    val b = ByteBuffer.wrap(padded).order(order)
    val next = tiff.visitEntries { _, p, tag, type ->
        val value=when(tag){0x112->1;0x100,0xa002->width;0x101,0xa003->height;0x128->2;0xa001->if(cmyk)65535 else 1;else->null}
        if((tag==0x11a||tag==0x11b)&&type==5){val offset=tiff.buffer.getInt(p+8);b.putInt(offset,resolution);b.putInt(offset+4,1)}
        if(value!=null && tiff.buffer.getInt(p+4)==1){if(type==3)b.putShort(p+8,value.toShort())else if(type==4)b.putInt(p+8,value)}
    }
    b.putInt(next,if(thumbnail==null)0 else padded.size)
    if(thumbnail==null)return padded
    val dir=ByteBuffer.allocate(42).order(order);dir.putShort(3)
    fun entry(tag:Int,type:Int,value:Int){dir.putShort(tag.toShort());dir.putShort(type.toShort());dir.putInt(1);if(type==3){dir.putShort(value.toShort());dir.putShort(0)}else dir.putInt(value)}
    entry(0x103,3,6);entry(0x201,4,padded.size+42);entry(0x202,4,thumbnail.size);dir.putInt(0)
    return padded+dir.array()+thumbnail
}

fun addExportMetadata(encoded:ByteArray,source:Bitmap,options:ImageExportOptions,metadata:ExportMetadata,icc:ByteArray?,background:Int):ByteArray {
    if (options.format == ImageFormat.GIF) return encoded
    val thumb=if(options.saveThumbnail){val factor=minOf(128f/source.width,128f/source.height,1f);val b=Bitmap.createScaledBitmap(source,maxOf(1,(source.width*factor).toInt()),maxOf(1,(source.height*factor).toInt()),true);try{Ora.encode(b,"jpg",75)}finally{if(b!==source)b.recycle()}}else null
    fun exportExif(original: ByteArray?, thumbnail: ByteArray? = thumb) = normalizedExif(original, source.width, source.height, thumbnail, options.resolution, options.format == ImageFormat.JPEG && options.cmyk)
    var exif = try {
        exportExif(metadata.exif.takeIf { options.saveExif })
    } catch (_: IllegalArgumentException) {
        // Projects written by older versions can contain EXIF that was never validated.
        exportExif(null)
    }
    if (options.format == ImageFormat.JPEG && exif != null && EXIF_PREAMBLE.size + exif.size > 65533) {
        // Original EXIF + new thumbnail can exceed JPEG's 65533-byte APP1 limit; drop the thumbnail first,
        // and if the original EXIF alone is still too large, fall back to a fresh minimal EXIF block.
        exif = try { exportExif(metadata.exif.takeIf { options.saveExif }, null) } catch (_: IllegalArgumentException) { null }
        if (exif != null && EXIF_PREAMBLE.size + exif.size > 65533) exif = exportExif(null)
    }
    val xmp=metadata.xmp.takeIf{options.saveXmp}?.let(::normalizedXmpOrientation);val iptc=metadata.iptc.takeIf{options.saveIptc};val profile=icc.takeIf{options.saveProfile && !(options.format==ImageFormat.JPEG && options.cmyk)}
    val comment=options.comment.takeIf{options.saveComment && it.isNotEmpty()}
    return when(options.format) {
        ImageFormat.GIF -> encoded
        ImageFormat.JPEG -> {
            val out=ByteArrayOutputStream(encoded.size + 1024);out.write(encoded,0,2)
            fun marker(type:Int,b:ByteArray){require(b.size<=65533){"Metadata is too large for a JPEG marker"};out.write(255);out.write(type);out.write((b.size+2) shr 8);out.write((b.size+2) and 255);out.write(b)}
            exif?.let{marker(0xe1,EXIF_PREAMBLE+it)}
            xmp?.let{val payload=XMP_HEADER+it; if(payload.size<=65533) marker(0xe1,payload)}
            iptc?.let{if(it.size<=65533) marker(0xed,it)}
            profile?.let { iccBytes ->
                val chunkMax = 65519
                val parts = (iccBytes.size + chunkMax - 1) / chunkMax
                if (parts in 1..255) {
                    val iccTag = "ICC_PROFILE\u0000".toByteArray(Charsets.US_ASCII)
                    for (i in 0 until parts) {
                        val from = i * chunkMax; val to = minOf(iccBytes.size, from + chunkMax)
                        val chunk = ByteArray(iccTag.size + 2 + (to - from))
                        iccTag.copyInto(chunk, 0)
                        chunk[iccTag.size] = (i + 1).toByte()
                        chunk[iccTag.size + 1] = parts.toByte()
                        iccBytes.copyInto(chunk, iccTag.size + 2, from, to)
                        marker(0xe2, chunk)
                    }
                }
            }
            comment?.toByteArray()?.takeIf{it.size<=65533}?.let{marker(0xfe,it)};out.write(encoded,2,encoded.size-2);out.toByteArray()
        }
        ImageFormat.PNG -> {
            fun writeMetaChunks(out: ByteArrayOutputStream) {
                exif?.let{out.write(pngChunk("eXIf",it))};xmp?.let{out.write(pngChunk("iTXt",pngText("XML:com.adobe.xmp",it)))}
                profile?.let{val z=ByteArrayOutputStream();DeflaterOutputStream(z).use{stream->stream.write(it)};out.write(pngChunk("iCCP","sRGB".toByteArray()+byteArrayOf(0,0)+z.toByteArray()))}
                if(options.saveBackground){val isGray=options.pngFormat.ordinal>=5;val depth=if(options.pngFormat in listOf(PngPixelFormat.RGB16,PngPixelFormat.RGBA16,PngPixelFormat.GRAY16,PngPixelFormat.GRAYA16))16 else 8
                    val r=(background shr 16)and 255;val g=(background shr 8)and 255;val bl=background and 255;val values=if(isGray)listOf((299*r+587*g+114*bl+500)/1000)else listOf(r,g,bl)
                    val z=ByteArrayOutputStream();DataOutputStream(z).use{d->values.forEach{d.writeShort(if(depth==16)it*257 else it)}};out.write(pngChunk("bKGD",z.toByteArray()))}
                if(options.saveOffset)out.write(pngChunk("oFFs",ByteArray(9)))
                if(options.saveResolution){val z=ByteBuffer.allocate(9).putInt((options.resolution/0.0254).toInt()).putInt((options.resolution/0.0254).toInt()).put(1).array();out.write(pngChunk("pHYs",z))}
                if(options.saveCreationTime){val t=LocalDateTime.now(java.time.ZoneOffset.UTC);out.write(pngChunk("tIME",ByteBuffer.allocate(7).putShort(t.year.toShort()).put(t.monthValue.toByte()).put(t.dayOfMonth.toByte()).put(t.hour.toByte()).put(t.minute.toByte()).put(t.second.toByte()).array()))}
                comment?.let{out.write(pngChunk("iTXt",pngText("Comment",it.toByteArray())))}
                iptc?.let{val hex=it.toHexString();out.write(pngChunk("tEXt",("Raw profile type iptc\u0000\niptc\n${it.size}\n$hex\n").toByteArray()))}
            }
            val out=ByteArrayOutputStream(encoded.size + 1024)
            // NativeExport.png always begins with the 8-byte PNG signature + 25-byte IHDR chunk:
            // splice metadata right after byte 33 without re-copying or recomputing CRC32 on IDATs.
            if (encoded.size >= 33 && ByteBuffer.wrap(encoded, 8, 4).int == 13 && String(encoded, 12, 4, Charsets.US_ASCII) == "IHDR") {
                out.write(encoded, 0, 33)
                writeMetaChunks(out)
                out.write(encoded, 33, encoded.size - 33)
            } else {
                out.write(encoded, 0, 8)
                for ((type, b) in pngChunks(encoded)) {
                    out.write(pngChunk(type, b))
                    if (type == "IHDR") writeMetaChunks(out)
                }
            }
            out.toByteArray()
        }
        ImageFormat.WEBP -> NativeExport.webpMetadata(encoded,exif,xmp,profile)
    }
}
