package io.github.nielstron.brushkin.export

import android.graphics.Bitmap
import io.github.nielstron.brushkin.codec.Decoder
import io.github.nielstron.brushkin.codec.ProfileConverter
import io.github.nielstron.brushkin.engine.Layer
import io.github.nielstron.brushkin.engine.Stack
import io.github.nielstron.brushkin.engine.TiledBitmap

/** Opens files as documents: animation frames become layers, and SVG, PDF and TIFF pages are chosen and drawn. */
object ImageImport {
    private const val MAX_DIMENSION = Decoder.MAX_DIMENSION
    private const val MAX_PIXELS = Decoder.MAX_PIXELS
    private val profiles = ProfileConverter(NativeIcc::applyRgbProfile)
    data class Raster(val bitmap: Bitmap, val originalWidth: Int, val originalHeight: Int, val metadataWarning: Boolean = false)
    data class Document(val stack: Stack, val originalWidth: Int, val originalHeight: Int, /** Shown to the user after opening. */ val note: String? = null, /** The tab name, when the file makes several. */ val name: String? = null, val metadataWarning: Boolean = false)

    /** [vectorSize]: SVGs smaller than this (longest side) are rendered larger. SVG, PDF and TIFF give their first page. */
    fun firstFrame(data: ByteArray, maxDim: Int=MAX_DIMENSION, maxPixels: Long=MAX_PIXELS, vectorSize: Int=PageImport.MIN_SVG_SIZE): Raster {
        PageImport.probe(data)?.let { return page(it,PageImport.defaults(it,insert=true,minDim=vectorSize),maxDim,maxPixels) }
        val image = Decoder.decode(data, maxDim, maxPixels, profiles)
        return Raster(image.bitmap, image.originalWidth, image.originalHeight, image.metadataWarning)
    }

    fun open(data: ByteArray, name: String): Document {
        PageImport.probe(data)?.let { return openPages(it,PageImport.defaults(it,insert=false),name).single() }
        Decoder.animation(data)?.let { animation ->
            val layers=animation.frames.mapIndexed { index,frame ->
                val image = frame.bitmap()
                try { Layer(name=if(animation.frames.size>1)"Frame ${index+1} (${frame.delay}ms) (replace)" else name,pixels=TiledBitmap.fromBitmap(image)) }
                finally {image.recycle()}
            }
            val firstFrame = layers.first().pixels
            val stack = Stack(firstFrame.width, firstFrame.height, layers, layers.last().id, exportMetadata = ExportMetadata.from(animation.metadata, animation.loops))
            return Document(stack, stack.width, stack.height, metadataWarning = animation.metadataWarning)
        }
        val decoded = Decoder.decode(data, profiles = profiles)
        val image=decoded.bitmap
        val layer=try {Layer(name=name,pixels=TiledBitmap.fromBitmap(image))}finally{image.recycle()}
        return Document(Stack(layer.pixels.width,layer.pixels.height,listOf(layer),layer.id,exportMetadata=ExportMetadata.from(decoded.metadata)),decoded.originalWidth,decoded.originalHeight, metadataWarning = decoded.metadataWarning)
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
}
