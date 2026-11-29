package io.github.nielstron.brushkin.export

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.graphics.Matrix
import io.github.nielstron.brushkin.engine.Layer
import io.github.nielstron.brushkin.engine.Stack
import io.github.nielstron.brushkin.engine.TiledBitmap
import org.aomedia.avif.android.AvifDecoder
import java.nio.ByteBuffer
import kotlin.math.sqrt

/** Static images retain Android's format/color support; native decoders add editable animation and JPEG compatibility. */
object ImageImport {
    private const val MAX_DIMENSION = 8192
    private const val MAX_PIXELS = 40_000_000L
    data class Raster(val bitmap: Bitmap, val originalWidth: Int, val originalHeight: Int, val metadataWarning: Boolean = false)
    data class Document(val stack: Stack, val originalWidth: Int, val originalHeight: Int, /** Shown to the user after opening. */ val note: String? = null, /** The tab name, when the file makes several. */ val name: String? = null, val metadataWarning: Boolean = false)
    private fun gif(data: ByteArray) = data.size >= 6 && data.copyOfRange(0,6).toString(Charsets.US_ASCII) in listOf("GIF87a","GIF89a")
    private fun webp(data: ByteArray) = data.size >= 12 && data.copyOfRange(0,4).toString(Charsets.US_ASCII)=="RIFF" && data.copyOfRange(8,12).toString(Charsets.US_ASCII)=="WEBP"
    private fun jpeg(data: ByteArray) = data.size>=2 && data[0]==0xff.toByte() && data[1]==0xd8.toByte()

    /** [vectorSize]: SVGs smaller than this (longest side) are rendered larger. SVG, PDF and TIFF give their first page. */
    fun firstFrame(data: ByteArray, maxDim: Int=MAX_DIMENSION, maxPixels: Long=MAX_PIXELS, vectorSize: Int=PageImport.MIN_SVG_SIZE): Raster {
        PageImport.probe(data)?.let { return page(it,PageImport.defaults(it,insert=true,minDim=vectorSize),maxDim,maxPixels) }
        return decodeRaster(data, ExportMetadata.readForImport(data), maxDim, maxPixels)
    }

    private fun scaleFactor(width: Int, height: Int, maxDim: Int, maxPixels: Long) =
        maxOf(maxOf(width, height).toFloat() / maxDim, sqrt(width.toDouble() * height / maxPixels).toFloat(), 1f)

    /** Skia loses grayscale precision and applies alpha to palette entries before converting their color. */
    private fun decodeColorPng(data: ByteArray, metadata: ImportedMetadata, maxDim: Int, maxPixels: Long): Raster? {
        if (data.size < 33) return null
        val colorType = data[25].toInt()
        val gray16 = data[24].toInt() == 16 && (colorType == 0 || colorType == 4)
        if (colorType != 3 && !gray16) return null
        val header = ByteBuffer.wrap(data)
        if (header.getLong(0) != 0x89504E470D0A1A0AuL.toLong() || header.getInt(8) != 13 || header.getInt(12) != 0x49484452) return null
        val width = header.getInt(16)
        val height = header.getInt(20)
        if (width < 1 || height < 1) return null
        val factor = scaleFactor(width, height, maxDim, maxPixels)
        val bitmap = NativeDecode.colorPng(data, maxOf(1, (width / factor).toInt()), maxOf(1, (height / factor).toInt())) ?: return null
        val rotated = metadata.orientation in 5..8
        return Raster(orient(bitmap, metadata.orientation), if (rotated) height else width,
            if (rotated) width else height, metadata.warning)
    }

    private fun decodeRaster(data: ByteArray, metadata: ImportedMetadata, maxDim: Int, maxPixels: Long): Raster {
        BmpImport.decoderInput(data)?.let { return decodeRaster(it, ExportMetadata.readForImport(it), maxDim, maxPixels) }
        if (isAvif(data)) decodeAvif(data, metadata, maxDim, maxPixels)?.let { return it }
        decodeColorPng(data, metadata, maxDim, maxPixels)?.let { return it }
        var width=0; var height=0
        val bitmap = try {
            val input = when {
                metadata.applyPngOrientation -> metadata.pngDecoderInput(data)
                webp(data) -> metadata.webpDecoderInput(data)
                else -> cursorDecoderInput(data)
            }
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(input))) { decoder, info, _ ->
                width=info.size.width; height=info.size.height
                decoder.allocator=ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.isMutableRequired=true
                decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
                val factor=scaleFactor(width, height, maxDim, maxPixels)
                if(factor>1f)decoder.setTargetSize(maxOf(1,(width/factor).toInt()),maxOf(1,(height/factor).toInt()))
            }.let { if(it.config==Bitmap.Config.ARGB_8888)it else it.copy(Bitmap.Config.ARGB_8888,true).also { _ -> it.recycle() } }
        } catch (e: ImageDecoder.DecodeException) {
            if (gif(data)) {
                val frames = NativeDecode.gifStill(data) ?: throw e
                width = frames[0][0]
                height = frames[0][1]
                val decoded = Bitmap.createBitmap(frames[1], 1, width, width, height, Bitmap.Config.ARGB_8888)
                val factor = scaleFactor(width, height, maxDim, maxPixels)
                val scaled = if (factor > 1f) {
                    val targetWidth = (width / factor).toInt().coerceAtLeast(1)
                    val targetHeight = (height / factor).toInt().coerceAtLeast(1)
                    Bitmap.createScaledBitmap(decoded, targetWidth, targetHeight, true).also {
                        if (it !== decoded) decoded.recycle()
                    }
                } else decoded
                return Raster(scaled, width, height, metadata.warning)
            }
            if(!jpeg(data))throw e
            val pixels=NativeDecode.jpeg(data,maxDim,maxPixels)
            val decoded=Bitmap.createBitmap(pixels,2,pixels[0],pixels[0],pixels[1],Bitmap.Config.ARGB_8888)
            orient(decoded, metadata.orientation)
        }
        if (metadata.applyPngOrientation) {
            val swapsAxes = metadata.orientation in 5..8
            return Raster(orient(bitmap, metadata.orientation), if (swapsAxes) height else width,
                if (swapsAxes) width else height, metadata.warning)
        }
        return Raster(bitmap,if(width>0)width else bitmap.width,if(height>0)height else bitmap.height,metadata.warning)
    }

    /** The HEIF-backed platform decoder discards auxiliary alpha and can subsample AVIF chroma. */
    private fun decodeAvif(data: ByteArray, metadata: ImportedMetadata, maxDim: Int, maxPixels: Long): Raster? {
        val input = ByteBuffer.allocateDirect(data.size).apply { put(data); rewind() }
        val info = AvifDecoder.Info()
        if (!AvifDecoder.getInfo(input, data.size, info)) return null
        val properties = avifProperties(data)
        val orientation = properties.orientation

        val scale = scaleFactor(info.width, info.height, maxDim, maxPixels)
        val width = (info.width / scale).toInt().coerceAtLeast(1)
        val height = (info.height / scale).toInt().coerceAtLeast(1)
        val srgb = ColorSpace.get(ColorSpace.Named.SRGB)
        val icc = properties.icc
        val space = if (icc != null) srgb else {
            val colorInfo = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(data, 0, data.size, colorInfo)
            colorInfo.outColorSpace ?: srgb
        }
        val config = if (space.isSrgb) Bitmap.Config.ARGB_8888 else Bitmap.Config.RGBA_F16
        val decoded = Bitmap.createBitmap(width, height, config, true, space)
        if (!AvifDecoder.decode(input, data.size, decoded, 1)) {
            decoded.recycle()
            return null // A newer system decoder may support a codec feature this version cannot decode.
        }
        // libavif converts YUV to source RGB. The HEIF platform decoder can ignore an embedded ICC.
        val ignoredProfile = icc != null && !NativeDecode.applyRgbProfile(icc, decoded)
        val image = if (space.isSrgb) decoded else try {
            Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { Canvas(it).drawBitmap(decoded, 0f, 0f, null) }
        } finally { decoded.recycle() }
        // The JNI decoder applies clean aperture, but leaves rotation and mirroring to the caller.
        val swapsAxes = orientation in 5..8
        return Raster(orient(image, orientation), if (swapsAxes) info.height else info.width,
            if (swapsAxes) info.width else info.height, metadata.warning || ignoredProfile)
    }

    fun open(data: ByteArray, name: String): Document {
        PageImport.probe(data)?.let { return openPages(it,PageImport.defaults(it,insert=false),name).single() }
        val imported = ExportMetadata.readForImport(data)
        val metadata = imported.metadata
        val animation=when { gif(data)->NativeDecode.gif(data);webp(data) && data.size>=21 && data.copyOfRange(12,16).toString(Charsets.US_ASCII)=="VP8X" && (data[20].toInt() and 2)!=0 ->NativeDecode.webp(data);else->null }
        if(animation!=null && animation.size>1) {
            val info=animation[0];val w=info[0];val h=info[1]
            val layers=animation.drop(1).mapIndexed { index,pixels ->
                val frame = Bitmap.createBitmap(pixels, 1, w, w, h, Bitmap.Config.ARGB_8888)
                val image = orient(frame, imported.orientation)
                try { Layer(name=if(animation.size>2)"Frame ${index+1} (${pixels[0]}ms) (replace)" else name,pixels=TiledBitmap.fromBitmap(image)) }
                finally {image.recycle()}
            }
            val firstFrame = layers.first().pixels
            val stack = Stack(firstFrame.width, firstFrame.height, layers, layers.last().id, exportMetadata = metadata.copy(animationLoops = info[2]))
            return Document(stack, stack.width, stack.height, metadataWarning = imported.warning)
        }
        val decoded = decodeRaster(data, imported, MAX_DIMENSION, MAX_PIXELS)
        val image=decoded.bitmap
        val layer=try {Layer(name=name,pixels=TiledBitmap.fromBitmap(image))}finally{image.recycle()}
        return Document(Stack(layer.pixels.width,layer.pixels.height,listOf(layer),layer.id,exportMetadata=metadata),decoded.originalWidth,decoded.originalHeight, metadataWarning = decoded.metadataWarning)
    }

    /** The first chosen page of an SVG, PDF or TIFF. */
    fun page(source: PageImport.Source, o: PageImport.Options, maxDim: Int=MAX_DIMENSION, maxPixels: Long=MAX_PIXELS): Raster {
        var bitmap: Bitmap?=null
        PageImport.render(source,o.copy(pages=o.pages.take(1),asImages=false),maxDim,maxPixels) { _, b -> bitmap=b }
        val b=bitmap!!
        return Raster(b,b.width,b.height)
    }

    /**
     * The chosen pages as layers of one image (the first page on top and the only one visible, or
     * the last with [PageImport.Options.reverse]), or as an image each. A single page takes the file's name.
     */
    fun openPages(source: PageImport.Source, o: PageImport.Options, name: String): List<Document> {
        val base=name.substringBeforeLast('.')
        val pages=ArrayList<Pair<Int,Bitmap>>()
        val docs=ArrayList<Document>()
        fun layer(i: Int, b: Bitmap, w: Int=b.width, h: Int=b.height, visible: Boolean=true) =
            try { Layer(name=if(o.pages.size==1) name else "Page ${i+1}",pixels=TiledBitmap.fromBitmap(b,w,h),visible=visible) } finally { b.recycle() }
        val metadata=ExportMetadata(resolution=o.resolution)
        val result=PageImport.render(source,o) { i, b ->
            if(!o.asImages) pages+=i to b
            else { val l=layer(i,b); docs+=Document(Stack(l.pixels.width,l.pixels.height,listOf(l),l.id,exportMetadata=metadata),l.pixels.width,l.pixels.height) }
        }
        val dpi=if(result.dpi!=o.resolution) metadata.copy(resolution=result.dpi) else metadata
        val sizeNote=if(result.scaledDown) when(source.kind) {
            PageImport.Kind.TIFF -> "Shrunk to fit in memory"
            else -> "Drawn at ${result.dpi} ppi to fit in memory"
        } else null
        if(o.asImages) {
            val ordered=if(o.reverse) docs.asReversed() else docs
            return ordered.mapIndexed { n, d ->
                val page=(if(o.reverse) o.pages.asReversed() else o.pages).getOrNull(n)?.plus(1)
                d.copy(stack=d.stack.copy(exportMetadata=dpi),name="$base-$page.png",note=if(n==0) sizeNote else null)
            }
        }
        val w=pages.maxOf { it.second.width }; val h=pages.maxOf { it.second.height }
        // Bottom-most first: the top layer is the first page (or the last, reversed).
        val top=if(o.reverse) pages.last().first else pages.first().first
        val layers=pages.map { (i,b) -> layer(i,b,w,h,visible=i==top) }.let { if(o.reverse) it else it.asReversed() }
        return listOf(Document(Stack(w,h,layers,layers.last().id,exportMetadata=dpi),w,h,sizeNote,name))
    }

    private fun orient(source: Bitmap, orientation: Int): Bitmap {
        val values=when(orientation) {
            2->floatArrayOf(-1f,0f,0f,0f,1f,0f,0f,0f,1f)
            3->floatArrayOf(-1f,0f,0f,0f,-1f,0f,0f,0f,1f)
            4->floatArrayOf(1f,0f,0f,0f,-1f,0f,0f,0f,1f)
            5->floatArrayOf(0f,1f,0f,1f,0f,0f,0f,0f,1f)
            6->floatArrayOf(0f,-1f,0f,1f,0f,0f,0f,0f,1f)
            7->floatArrayOf(0f,-1f,0f,-1f,0f,0f,0f,0f,1f)
            8->floatArrayOf(0f,1f,0f,-1f,0f,0f,0f,0f,1f)
            else->return source
        }
        return Bitmap.createBitmap(source,0,0,source.width,source.height,Matrix().apply{setValues(values)},true).also{if(it!==source)source.recycle()}
    }
}
