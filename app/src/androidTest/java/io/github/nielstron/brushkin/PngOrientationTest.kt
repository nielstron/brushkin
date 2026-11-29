package io.github.nielstron.brushkin

import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.nielstron.brushkin.export.ImageExportOptions
import io.github.nielstron.brushkin.export.ImageImport
import io.github.nielstron.brushkin.export.addExportMetadata
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import java.util.zip.DeflaterOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PngOrientationTest {
    private val original = intArrayOf(Color.RED, Color.GREEN, Color.BLUE, Color.YELLOW, Color.CYAN, Color.MAGENTA)
    private val clockwise = intArrayOf(Color.YELLOW, Color.RED, Color.CYAN, Color.GREEN, Color.MAGENTA, Color.BLUE)

    private fun png(vararg metadata: Pair<String, ByteArray>): ByteArray {
        val bitmap = Bitmap.createBitmap(original, 3, 2, Bitmap.Config.ARGB_8888)
        val bytes = try {
            ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        } finally { bitmap.recycle() }
        // Insert each chunk after IHDR so the underlying pixel stream remains identical.
        val output = ByteArrayOutputStream()
        output.write(bytes, 0, 33)
        for ((name, payload) in metadata) {
            val content = name.toByteArray(Charsets.US_ASCII) + payload
            output.write(ByteBuffer.allocate(4).putInt(payload.size).array())
            output.write(content)
            output.write(ByteBuffer.allocate(4).putInt(CRC32().apply { update(content) }.value.toInt()).array())
        }
        output.write(bytes, 33, bytes.size - 33)
        return output.toByteArray()
    }

    private fun tiff(orientation: Int): ByteArray = ByteBuffer.allocate(26).order(ByteOrder.LITTLE_ENDIAN).apply {
        putShort(0x4949); putShort(42); putInt(8); putShort(1)
        putShort(0x112); putShort(3); putInt(1); putShort(orientation.toShort()); putShort(0); putInt(0)
    }.array()

    private fun xmp(orientation: Int, attribute: Boolean, includeReferencedImage: Boolean = false): Pair<String, ByteArray> {
        val property = if (attribute) "m:Orientation='$orientation'>" else "><m:Orientation>$orientation</m:Orientation>"
        val referenced = if (includeReferencedImage)
            "<rdf:Description rdf:about='urn:another-image' xmlns:m='http://ns.adobe.com/tiff/1.0/' m:Orientation='8'/>"
        else ""
        val xml = "<rdf:RDF xmlns:rdf='http://www.w3.org/1999/02/22-rdf-syntax-ns#'>" + referenced +
            "<rdf:Description rdf:about='' xmlns:m='http://ns.adobe.com/tiff/1.0/' $property" +
            "<m:Artist>Brushkin test</m:Artist></rdf:Description></rdf:RDF>"
        return "iTXt" to ("XML:com.adobe.xmp" + "\u0000".repeat(5) + xml).toByteArray()
    }

    @Test fun pngOpenAndInsertApplyStandardAndLegacyExifExactlyOnce() {
        val profile = "Exif\u0000\u0000".toByteArray() + tiff(6)
        val text = "\nexif\n${profile.size}\n${profile.toHexString()}\n".toByteArray()
        val compressed = ByteArrayOutputStream().also { out -> DeflaterOutputStream(out).use { it.write(text) } }.toByteArray()
        val key = "Raw profile type exif\u0000".toByteArray()
        for (meta in listOf("eXIf" to tiff(6), "tEXt" to (key + text), "zTXt" to (key + byteArrayOf(0) + compressed))) {
            // A conflicting XMP tag also verifies that the EXIF tag has precedence.
            val data = png(xmp(3, true), meta)
            val document = ImageImport.open(data, "oriented.png")
            assertEquals(meta.first, 2, document.originalWidth)
            assertEquals(meta.first, 3, document.originalHeight)
            assertArrayEquals(meta.first, clockwise, document.stack.active!!.pixels.toPixels())
            val preview = ImageImport.firstFrame(data, maxDim = 2)
            try {
                assertEquals(2, preview.originalWidth); assertEquals(3, preview.originalHeight)
                assertEquals(1, preview.bitmap.width); assertEquals(2, preview.bitmap.height)
            } finally { preview.bitmap.recycle() }
        }
    }

    @Test fun pngXmpElementsAndAttributesSurviveExportInDisplayedOrientation() {
        for (attribute in listOf(false, true)) {
            val document = ImageImport.open(png(xmp(6, attribute, includeReferencedImage = true)), "xmp.png")
            assertArrayEquals(clockwise, document.stack.active!!.pixels.toPixels())
            val bitmap = document.stack.active!!.pixels.toBitmap()
            val options = ImageExportOptions()
            val metadata = document.stack.exportMetadata
            val encoded = try {
                addExportMetadata(options.encode(bitmap, metadata), bitmap, options, metadata, null, Color.WHITE)
            } finally { bitmap.recycle() }
            val reopened = ImageImport.open(encoded, "saved.png")
            assertEquals(2, reopened.originalWidth); assertEquals(3, reopened.originalHeight)
            assertArrayEquals(clockwise, reopened.stack.active!!.pixels.toPixels())
            val packet = requireNotNull(reopened.stack.exportMetadata.xmp) { "The PNG did not retain XMP" }
            val xml = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
                .newDocumentBuilder().parse(packet.inputStream())
            val descriptions = xml.getElementsByTagNameNS("http://www.w3.org/1999/02/22-rdf-syntax-ns#", "Description")
            val referenced = descriptions.item(0) as org.w3c.dom.Element
            assertEquals("8", referenced.getAttributeNS("http://ns.adobe.com/tiff/1.0/", "Orientation"))
            assertTrue(packet.toString(Charsets.UTF_8).contains("Brushkin test"))
        }
    }
}
