package io.github.nielstron.brushkin

import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.nielstron.brushkin.codec.NativeDecode
import io.github.nielstron.brushkin.codec.NativeExport
import io.github.nielstron.brushkin.engine.*
import io.github.nielstron.brushkin.export.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ImageImportTest {
    private fun stack():Stack {
        fun layer(name:String,color:Int):Layer {
            val bitmap=Bitmap.createBitmap(24,16,Bitmap.Config.ARGB_8888).apply{eraseColor(color)}
            return try{Layer(name=name,pixels=TiledBitmap.fromBitmap(bitmap))}finally{bitmap.recycle()}
        }
        val first=layer("First (120ms)",Color.RED);val second=layer("Second (250ms)",Color.GREEN)
        return Stack(24,16,listOf(first,second),second.id)
    }
    @Test fun gifPlayOnceStaysPlayOnce() {
        val bytes=encodeGifAnimation(stack(),ImageExportOptions(format=ImageFormat.GIF,animation=true,loopForever=false,repeats=1,disposal=FrameDisposal.REPLACE))
        val imported=ImageImport.open(bytes,"animation.gif").stack
        assertEquals(1,imported.exportMetadata.animationLoops)
    }
    @Test fun animatedFilesImportAsTimedLayers() {
        for(format in listOf(ImageFormat.GIF,ImageFormat.WEBP)) {
            val options=ImageExportOptions(format=format,animation=true,lossless=true,disposal=FrameDisposal.REPLACE,loopForever=false,repeats=3)
            val data=if(format==ImageFormat.GIF)encodeGifAnimation(stack(),options)else encodeWebpAnimation(stack(),options)
            val imported=ImageImport.open(data,"animation.${format.extension}").stack
            assertEquals(2,imported.layers.size);assertEquals(3,imported.exportMetadata.animationLoops)
            assertTrue(imported.layers[0].name.contains("120ms"));assertTrue(imported.layers[1].name.contains("250ms"))
            val first=imported.layers[0].pixels.toBitmap();val last=imported.layers[1].pixels.toBitmap()
            assertEquals(Color.RED,first.getPixel(5,5));assertEquals(Color.GREEN,last.getPixel(5,5));first.recycle();last.recycle()
        }
    }
    @Test fun independentFixturesCompositeDisposalAndTransparency() {
        val assets=androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().context.assets
        for(format in listOf("gif","webp")) {
            val imported=ImageImport.open(assets.open("decoder/disposal.$format").use{it.readBytes()},"test.$format").stack
            assertEquals(4,imported.layers.size);assertEquals(3,imported.exportMetadata.animationLoops)
            imported.layers.forEachIndexed { i,layer ->
                val actual=layer.pixels.toBitmap();val expected=android.graphics.BitmapFactory.decodeStream(assets.open("decoder/$format-$i.png"))
                for(y in 0 until 24)for(x in 0 until 40)assertEquals("$format frame $i pixel $x,$y",expected.getPixel(x,y),actual.getPixel(x,y))
                actual.recycle();expected.recycle()
            }
        }
    }
    @Test fun gifImportsEmptyCommentsAndWideLzwCodes() {
        val assets = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().context.assets
        val animated = assets.open("decoder/empty-comment.gif").use { it.readBytes() }
        val layers = ImageImport.open(animated, "animation.gif").stack.layers
        assertEquals(2, layers.size)
        assertArrayEquals(intArrayOf(Color.RED, Color.GREEN), layers[0].pixels.readRows(0, 1))
        assertArrayEquals(intArrayOf(Color.GREEN, Color.RED), layers[1].pixels.readRows(0, 1))
        assertNull(NativeDecode.gifStill(animated))

        val camera = assets.open("decoder/wide-code.gif").use { it.readBytes() }
        val single = ImageImport.open(camera, "camera.gif").stack
        assertArrayEquals(intArrayOf(Color.RED, Color.GREEN), single.layers.single().pixels.readRows(0, 1))
        val first = ImageImport.firstFrame(camera, maxDim = 1)
        try {
            assertEquals(2, first.originalWidth)
            assertEquals(1, first.originalHeight)
            assertEquals(1, first.bitmap.width)
            assertEquals(1, first.bitmap.height)
        } finally {
            first.bitmap.recycle()
        }
    }

    @Test fun arithmeticJpegFallsBackAndStillObeysSizeLimit() {
        val bitmap=Bitmap.createBitmap(120,80,Bitmap.Config.ARGB_8888).apply{eraseColor(Color.RED)}
        val bytes=ImageExportOptions(format=ImageFormat.JPEG,arithmetic=true,quality=95).encode(bitmap)
        val imported=ImageImport.firstFrame(bytes,maxDim=60,maxPixels=10000).bitmap
        assertTrue(imported.width<=60);assertTrue(imported.height<=60)
        assertTrue(Color.red(imported.getPixel(2,2))>240);bitmap.recycle();imported.recycle()
    }
    @Test fun staticImagesRemainSrgbAndPreserveDimensions() {
        val image=Bitmap.createBitmap(32,16,Bitmap.Config.ARGB_8888).apply{eraseColor(Color.BLUE)}
        for(format in listOf(ImageFormat.PNG,ImageFormat.JPEG,ImageFormat.WEBP)) {
            val data=ImageExportOptions(format=format).encode(image);val imported=ImageImport.open(data,"test.${format.extension}").stack
            assertEquals(32,imported.width);assertEquals(16,imported.height);assertEquals(1,imported.layers.size)
        };image.recycle()
    }

    @Test fun webpWithExifPreambleOpensLikeBareTiff() {
        val assets = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().context.assets
        fun open(fixture: String): Stack = assets.open("decoder/$fixture.webp").use {
            ImageImport.open(it.readBytes(), "shared.jpg").stack
        }

        val bare = open("exif-tiff")
        val prefixed = open("exif-prefixed")
        assertArrayEquals(bare.exportMetadata.exif, prefixed.exportMetadata.exif)
        assertEquals(300, prefixed.exportMetadata.resolution)
        assertEquals(3, prefixed.width)
        assertEquals(2, prefixed.height)
        val pixels = prefixed.layers.single().pixels.toBitmap()
        try {
            assertEquals(Color.RED, pixels.getPixel(0, 0))
            assertEquals(Color.MAGENTA, pixels.getPixel(2, 1))
        } finally {
            pixels.recycle()
        }
    }

    @Test fun malformedWebpExifKeepsPixelsAndOtherMetadata() {
        val assets = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().context.assets
        val webp = assets.open("decoder/exif-tiff.webp").use { it.readBytes() }
        val xmp = "<x:xmpmeta/>".toByteArray()
        // The first directory points outside the EXIF chunk, but the WebP pixels are intact.
        val brokenTiff = byteArrayOf(73, 73, 42, 0, 100, 0, 0, 0)
        val data = NativeExport.webpMetadata(webp, brokenTiff, xmp, null)
        val document = ImageImport.open(data, "broken-exif.webp")
        assertTrue(document.metadataWarning)
        val metadata = document.stack.exportMetadata
        assertNull(metadata.exif)
        assertArrayEquals(xmp, metadata.xmp)
        assertEquals(72, metadata.resolution)
        val pixels = document.stack.layers.single().pixels.toBitmap()
        try {
            assertEquals(Color.MAGENTA, pixels.getPixel(2, 1))
        } finally {
            pixels.recycle()
        }
    }

    @Test fun jpegFallbackDecodesPixelsWithUnreadableExif() {
        val source = Bitmap.createBitmap(12, 8, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
        val jpeg = try {
            ImageExportOptions(format = ImageFormat.JPEG, arithmetic = true).encode(source)
        } finally {
            source.recycle()
        }
        val decoded = ImageImport.firstFrame(jpegWithExif(jpeg, byteArrayOf(73, 73)))
        try {
            assertTrue(decoded.metadataWarning)
            assertEquals(12, decoded.bitmap.width)
            assertEquals(8, decoded.bitmap.height)
            assertTrue(Color.red(decoded.bitmap.getPixel(1, 1)) > 240)
        } finally {
            decoded.bitmap.recycle()
        }
    }

    private fun jpegWithExif(jpeg: ByteArray, tiff: ByteArray): ByteArray {
        val exif = "Exif\u0000\u0000".toByteArray() + tiff
        val out = java.io.ByteArrayOutputStream()
        java.io.DataOutputStream(out).use {
            it.write(jpeg, 0, 2)
            it.writeShort(0xffe1)
            it.writeShort(exif.size + 2)
            it.write(exif)
            it.write(jpeg, 2, jpeg.size - 2)
        }
        return out.toByteArray()
    }

    @Test fun jpegFallbackAppliesExifRotation() {
        val source=Bitmap.createBitmap(24,16,Bitmap.Config.ARGB_8888)
        for(y in 0 until 16)for(x in 0 until 24)source.setPixel(x,y,if(y<8){if(x<12)Color.RED else Color.GREEN}else{if(x<12)Color.BLUE else Color.WHITE})
        val jpeg=ImageExportOptions(format=ImageFormat.JPEG,arithmetic=true,quality=100,subsampling=JpegSampling.FULL).encode(source)
        val tiff=java.nio.ByteBuffer.allocate(26).order(java.nio.ByteOrder.LITTLE_ENDIAN).apply{put('I'.code.toByte());put('I'.code.toByte());putShort(42);putInt(8);putShort(1);putShort(0x112);putShort(3);putInt(1);putShort(6);putShort(0);putInt(0)}.array()
        val decoded=ImageImport.firstFrame(jpegWithExif(jpeg, tiff)).bitmap
        assertEquals(16,decoded.width);assertEquals(24,decoded.height)
        assertTrue(Color.blue(decoded.getPixel(3,3))>240);assertTrue(Color.red(decoded.getPixel(12,3))>240)
        assertTrue(Color.green(decoded.getPixel(12,20))>240);source.recycle();decoded.recycle()
    }
    @Test fun wideGamutStaticImagesConvertToDocumentSrgb() {
        val source=Bitmap.createBitmap(4,4,Bitmap.Config.ARGB_8888,true,android.graphics.ColorSpace.get(android.graphics.ColorSpace.Named.DISPLAY_P3)).apply{eraseColor(Color.RED)}
        val out=java.io.ByteArrayOutputStream();source.compress(Bitmap.CompressFormat.PNG,100,out)
        val decoded=ImageImport.firstFrame(out.toByteArray()).bitmap
        assertEquals(android.graphics.ColorSpace.get(android.graphics.ColorSpace.Named.SRGB),decoded.colorSpace)
        assertTrue(Color.red(decoded.getPixel(1,1))>250);assertTrue(Color.green(decoded.getPixel(1,1))<5);source.recycle();decoded.recycle()
    }
    @Test fun excessiveAnimationSizeIsRejectedBeforeAllocatingFrames() {
        val bytes=encodeGifAnimation(stack(),ImageExportOptions(format=ImageFormat.GIF,animation=true))
        bytes[6]=255.toByte();bytes[7]=255.toByte();bytes[8]=255.toByte();bytes[9]=255.toByte()
        val error=assertThrows(IllegalArgumentException::class.java){ImageImport.open(bytes,"huge.gif")}
        assertTrue(error.message.orEmpty().contains("too large"))
    }

}
