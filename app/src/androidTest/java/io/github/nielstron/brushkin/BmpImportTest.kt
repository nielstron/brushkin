package io.github.nielstron.brushkin

import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.nielstron.brushkin.export.ImageImport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

@RunWith(AndroidJUnit4::class)
class BmpImportTest {
    @Test fun windowsExplicitAlphaIsAppliedInFileAndClipboardBitmaps() {
        for ((dibSize, compression) in listOf(40 to 6, 56 to 3)) {
            val data = ByteArray(14 + 56 + 8)
            val header = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
            header.putShort(0, 0x4d42)
            header.putInt(2, data.size)
            header.putInt(10, 70)
            header.putInt(14, dibSize)
            header.putInt(18, 2)
            header.putInt(22, 1)
            header.putShort(26, 1)
            header.putShort(28, 32)
            header.putInt(30, compression)
            header.putInt(54, 0xff0000)
            header.putInt(58, 0xff00)
            header.putInt(62, 0xff)
            header.putInt(66, 0xff000000.toInt())
            header.putInt(70, 0x80ff0000.toInt())
            header.putInt(74, 0x000000ff)
            for (bytes in listOf(data, data.copyOfRange(14, data.size))) {
                val image = ImageImport.open(bytes, "layers").stack.layers.single().pixels.toBitmap()
                try {
                    assertEquals(0x80ff0000.toInt(), image.getPixel(0, 0))
                    assertEquals(0, Color.alpha(image.getPixel(1, 0)))
                } finally {
                    image.recycle()
                }
            }
        }
    }

    @Test fun embeddedJpegAndPngMatchOpeningTheOriginalStream() {
        val image = Bitmap.createBitmap(16, 12, Bitmap.Config.ARGB_8888)
        image.eraseColor(Color.BLUE)
        for (y in 0 until 6) for (x in 0 until 8) image.setPixel(x, y, Color.YELLOW)
        try {
            for ((compression, format) in listOf(4 to Bitmap.CompressFormat.JPEG, 5 to Bitmap.CompressFormat.PNG)) {
                val stream = ByteArrayOutputStream().use { out ->
                    assertTrue(image.compress(format, 95, out))
                    out.toByteArray()
                }
                val bmp = ByteArray(54 + stream.size)
                val header = ByteBuffer.wrap(bmp).order(ByteOrder.LITTLE_ENDIAN)
                header.putShort(0, 0x4d42)
                header.putInt(2, bmp.size)
                header.putInt(10, 54)
                header.putInt(14, 40)
                header.putInt(18, image.width)
                header.putInt(22, image.height)
                header.putShort(26, 1)
                header.putInt(30, compression)
                header.putInt(34, stream.size)
                stream.copyInto(bmp, 54)

                val expected = ImageImport.firstFrame(stream, maxDim = 8)
                val actual = ImageImport.firstFrame(bmp, maxDim = 8)
                try {
                    assertEquals(image.width, actual.originalWidth)
                    assertEquals(image.height, actual.originalHeight)
                    assertEquals(8, actual.bitmap.width)
                    assertTrue(actual.bitmap.sameAs(expected.bitmap))
                } finally {
                    expected.bitmap.recycle()
                    actual.bitmap.recycle()
                }
            }
        } finally {
            image.recycle()
        }
    }
}
