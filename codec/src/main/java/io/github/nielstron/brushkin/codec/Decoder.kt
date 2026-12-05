package io.github.nielstron.brushkin.codec

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.graphics.Matrix
import org.aomedia.avif.android.AvifDecoder
import java.nio.ByteBuffer
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Converts premultiplied pixels in place from an embedded RGB ICC profile to sRGB. False if it cannot. */
fun interface ProfileConverter {
    fun toSrgb(profile: ByteArray, bitmap: Bitmap): Boolean
}

/**
 * Decodes image files to upright, mutable sRGB ARGB_8888 bitmaps. Static images retain Android's
 * format and color support; native decoders add animation frames and the files Android rejects
 * or decodes inaccurately.
 */
object Decoder {
    const val MAX_DIMENSION = 8192
    const val MAX_PIXELS = 40_000_000L

    /** [originalWidth] and [originalHeight] are the upright size before shrinking to the limits. */
    data class Image(val bitmap: Bitmap, val originalWidth: Int, val originalHeight: Int, val metadata: ImageMetadata, val metadataWarning: Boolean = false)

    /** One frame of an [Animation], shown for [delay] milliseconds. */
    class Frame internal constructor(val delay: Int, private val pixels: IntArray, private val width: Int, private val height: Int, private val orientation: Int) {
        /** The upright frame. Frames are converted one at a time to limit memory use. */
        fun bitmap(): Bitmap = orient(mutableBitmap(pixels, 1, width, height), orientation)
    }

    /** Every frame of a GIF or animated WebP. [loops] is 0 for forever. */
    class Animation internal constructor(val loops: Int, val frames: List<Frame>, val metadata: ImageMetadata, val metadataWarning: Boolean)

    private fun gif(data: ByteArray) = data.size >= 6 && data.copyOfRange(0,6).toString(Charsets.US_ASCII) in listOf("GIF87a","GIF89a")
    private fun webp(data: ByteArray) = data.size >= 12 && data.copyOfRange(0,4).toString(Charsets.US_ASCII)=="RIFF" && data.copyOfRange(8,12).toString(Charsets.US_ASCII)=="WEBP"
    private fun jpeg(data: ByteArray) = data.size>=2 && data[0]==0xff.toByte() && data[1]==0xd8.toByte()

    /**
     * The frames of a GIF (even a single one) or an animated WebP; null for other files.
     * Frames keep their full size.
     */
    fun animation(data: ByteArray): Animation? {
        val raw = when {
            gif(data) -> NativeDecode.gif(data)
            webp(data) && data.size>=21 && data.copyOfRange(12,16).toString(Charsets.US_ASCII)=="VP8X" && (data[20].toInt() and 2)!=0 -> NativeDecode.webp(data)
            else -> return null
        }
        if (raw.size <= 1) return null
        val imported = ImageMetadata.readForImport(data)
        val (width, height, loops) = raw[0]
        val frames = raw.drop(1).map { Frame(it[0], it, width, height, imported.orientation) }
        return Animation(loops, frames, imported.metadata, imported.warning)
    }

    /**
     * The first frame or page, shrunk to fit [maxDimension] and [maxPixels]. Without [profiles],
     * an AVIF's embedded ICC profile is ignored and reported as a metadata warning.
     */
    fun decode(data: ByteArray, maxDimension: Int = MAX_DIMENSION, maxPixels: Long = MAX_PIXELS, profiles: ProfileConverter? = null): Image {
        val imported = ImageMetadata.readForImport(data)
        return decodeRaster(data, imported, maxDimension, maxPixels, profiles)
    }

    private fun scaleFactor(width: Int, height: Int, maxDim: Int, maxPixels: Long) =
        maxOf(maxOf(width, height).toFloat() / maxDim, sqrt(width.toDouble() * height / maxPixels).toFloat(), 1f)

    /** Skia loses grayscale precision and applies alpha to palette entries before converting their color. */
    private fun decodeColorPng(data: ByteArray, metadata: ImportedMetadata, maxDim: Int, maxPixels: Long): Image? {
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
        return Image(orient(bitmap, metadata.orientation), if (rotated) height else width,
            if (rotated) width else height, metadata.metadata, metadata.warning)
    }

    private fun decodeRaster(data: ByteArray, metadata: ImportedMetadata, maxDim: Int, maxPixels: Long, profiles: ProfileConverter?): Image {
        BmpImport.decoderInput(data)?.let { return decodeRaster(it, ImageMetadata.readForImport(it), maxDim, maxPixels, profiles) }
        if (isAvif(data)) decodeAvif(data, metadata, maxDim, maxPixels, profiles)?.let { return it }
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
                val decoded = mutableBitmap(frames[1], 1, width, height)
                val factor = scaleFactor(width, height, maxDim, maxPixels)
                val scaled = if (factor > 1f) {
                    val targetWidth = (width / factor).toInt().coerceAtLeast(1)
                    val targetHeight = (height / factor).toInt().coerceAtLeast(1)
                    ensureMutable(Bitmap.createScaledBitmap(decoded, targetWidth, targetHeight, true).also {
                        if (it !== decoded) decoded.recycle()
                    })
                } else decoded
                return Image(scaled, width, height, metadata.metadata, metadata.warning)
            }
            if(!jpeg(data))throw e
            val pixels=NativeDecode.jpeg(data,maxDim,maxPixels)
            val decoded=mutableBitmap(pixels,4,pixels[0],pixels[1])
            val swapsAxes = metadata.orientation in 5..8
            val origW = if (swapsAxes) pixels[3] else pixels[2]
            val origH = if (swapsAxes) pixels[2] else pixels[3]
            return Image(orient(decoded, metadata.orientation), origW, origH, metadata.metadata, metadata.warning)
        }
        if (metadata.applyPngOrientation) {
            val swapsAxes = metadata.orientation in 5..8
            return Image(orient(bitmap, metadata.orientation), if (swapsAxes) height else width,
                if (swapsAxes) width else height, metadata.metadata, metadata.warning)
        }
        return Image(bitmap,if(width>0)width else bitmap.width,if(height>0)height else bitmap.height,metadata.metadata,metadata.warning)
    }

    /** The HEIF-backed platform decoder discards auxiliary alpha and can subsample AVIF chroma. */
    private fun decodeAvif(data: ByteArray, metadata: ImportedMetadata, maxDim: Int, maxPixels: Long, profiles: ProfileConverter?): Image? {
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
        val ignoredProfile = icc != null && profiles?.toSrgb(icc, decoded) != true
        val image = if (space.isSrgb) decoded else try {
            Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { Canvas(it).drawBitmap(decoded, 0f, 0f, null) }
        } finally { decoded.recycle() }
        // The JNI decoder applies clean aperture, but leaves rotation and mirroring to the caller.
        val swapsAxes = orientation in 5..8
        return Image(orient(image, orientation), if (swapsAxes) info.height else info.width,
            if (swapsAxes) info.width else info.height, metadata.metadata, metadata.warning || ignoredProfile)
    }

    private fun mutableBitmap(pixels: IntArray, offset: Int, width: Int, height: Int): Bitmap =
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { setPixels(pixels, offset, width, 0, 0, width, height) }

    private fun ensureMutable(bitmap: Bitmap): Bitmap =
        if (bitmap.isMutable && bitmap.config == Bitmap.Config.ARGB_8888) bitmap
        else bitmap.copy(Bitmap.Config.ARGB_8888, true).also { bitmap.recycle() }

    private fun orient(source: Bitmap, orientation: Int): Bitmap {
        val values=when(orientation) {
            2->floatArrayOf(-1f,0f,0f,0f,1f,0f,0f,0f,1f)
            3->floatArrayOf(-1f,0f,0f,0f,-1f,0f,0f,0f,1f)
            4->floatArrayOf(1f,0f,0f,0f,-1f,0f,0f,0f,1f)
            5->floatArrayOf(0f,1f,0f,1f,0f,0f,0f,0f,1f)
            6->floatArrayOf(0f,-1f,0f,1f,0f,0f,0f,0f,1f)
            7->floatArrayOf(0f,-1f,0f,-1f,0f,0f,0f,0f,1f)
            8->floatArrayOf(0f,1f,0f,-1f,0f,0f,0f,0f,1f)
            else->return ensureMutable(source)
        }
        return ensureMutable(Bitmap.createBitmap(source,0,0,source.width,source.height,Matrix().apply{setValues(values)},true).also{if(it!==source)source.recycle()})
    }
}
