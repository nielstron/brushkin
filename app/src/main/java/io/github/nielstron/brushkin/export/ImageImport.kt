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
        var chosenIndex = 0
        PageImport.render(source,o.copy(pages=o.pages.take(1),asImages=false),maxDim,maxPixels) { i, b -> chosenIndex=i; bitmap=b }
        val b=bitmap!!
        val p=source.pages[chosenIndex]
        val origW=if(source.kind==PageImport.Kind.TIFF) kotlin.math.round(p.width).toInt().coerceAtLeast(b.width)
            else kotlin.math.round(p.width * (o.width / source.width)).toInt().coerceAtLeast(b.width)
        val origH=if(source.kind==PageImport.Kind.TIFF) kotlin.math.round(p.height).toInt().coerceAtLeast(b.height)
            else kotlin.math.round(p.height * (o.height / source.height)).toInt().coerceAtLeast(b.height)
        return Raster(b,origW,origH)
    }

    /**
     * The chosen pages as layers of one image (the first page on top and the only one visible, or
     * the last with [PageImport.Options.reverse]), or as an image each. A single page takes the file's name.
     */
    fun openPages(source: PageImport.Source, o: PageImport.Options, name: String): List<Document> {
        val base=name.substringBeforeLast('.')
        val chosenCount=o.pages.filter { it in source.pages.indices }.distinct().take(PageImport.MAX_PAGES).size.coerceAtLeast(1)
        val pages=ArrayList<Pair<Int,Bitmap>>()
        val docs=ArrayList<Pair<Int,Document>>()
        fun layer(i: Int, b: Bitmap, w: Int=b.width, h: Int=b.height, visible: Boolean=true) =
            try { Layer(name=if(chosenCount==1) name else "Page ${i+1}",pixels=TiledBitmap.fromBitmap(b,w,h),visible=visible) } finally { b.recycle() }
        val metadata=ExportMetadata(resolution=o.resolution)
        try {
            val result=PageImport.render(source,o) { i, b ->
                if(!o.asImages) pages+=i to b
                else {
                    val p=source.pages[i]
                    val origW=if(source.kind==PageImport.Kind.TIFF) kotlin.math.round(p.width).toInt().coerceAtLeast(b.width) else b.width
                    val origH=if(source.kind==PageImport.Kind.TIFF) kotlin.math.round(p.height).toInt().coerceAtLeast(b.height) else b.height
                    val l=layer(i,b)
                    docs+=i to Document(Stack(l.pixels.width,l.pixels.height,listOf(l),l.id,exportMetadata=metadata),origW,origH)
                }
            }
            val dpi=if(result.dpi!=o.resolution) metadata.copy(resolution=result.dpi) else metadata
            val sizeNote=if(result.scaledDown) when(source.kind) {
                PageImport.Kind.TIFF -> "Shrunk to fit in memory"
                else -> "Drawn at ${result.dpi} ppi to fit in memory"
            } else null
            if(o.asImages) {
                val ordered=if(o.reverse) docs.asReversed() else docs
                return ordered.mapIndexed { n, (pageIdx, d) ->
                    d.copy(stack=d.stack.copy(exportMetadata=dpi),name="$base-${pageIdx + 1}.png",note=if(n==0) sizeNote else null)
                }
            }
            val w=pages.maxOf { it.second.width }; val h=pages.maxOf { it.second.height }
            val origW=if(source.kind==PageImport.Kind.TIFF) pages.maxOf { kotlin.math.round(source.pages[it.first].width).toInt() }.coerceAtLeast(w) else w
            val origH=if(source.kind==PageImport.Kind.TIFF) pages.maxOf { kotlin.math.round(source.pages[it.first].height).toInt() }.coerceAtLeast(h) else h
            // Bottom-most first: the top layer is the first page (or the last, reversed).
            val top=if(o.reverse) pages.last().first else pages.first().first
            val layers=ArrayList<Layer>(pages.size)
            while (pages.isNotEmpty()) {
                val (i, b) = pages.removeAt(0)
                layers.add(layer(i, b, w, h, visible = i == top))
            }
            val orderedLayers = if (o.reverse) layers else layers.asReversed()
            return listOf(Document(Stack(w,h,orderedLayers,orderedLayers.last().id,exportMetadata=dpi),origW,origH,sizeNote,name))
        } finally {
            pages.forEach { if (!it.second.isRecycled) it.second.recycle() }
        }
    }
}
