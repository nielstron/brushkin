package io.github.nielstron.brushkin

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.provider.OpenableColumns
import androidx.core.content.FileProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BugReportTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun originalAttachmentSurvivesSourceRemovalAndKeepsItsNameAndBytes() {
        val fixture = InstrumentationRegistry.getInstrumentation().context.assets
            .open("decoder/exif-prefixed.webp").use { it.readBytes() }
        val dir = File(context.cacheDir, "share").apply { mkdirs() }
        val source = File.createTempFile("incoming-", ".webp", dir)
        val attachment = try {
            source.writeBytes(fixture)
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", source)
            BugReport.original(context, uri, "poster.jpg")
        } finally {
            source.delete()
        }

        val draft = BugReport.draft("Image import", attachment)
        assertEquals(Intent.ACTION_SEND, draft.action)
        assertArrayEquals(arrayOf(BugReport.EMAIL), draft.getStringArrayExtra(Intent.EXTRA_EMAIL))
        assertEquals("Image import", draft.getStringExtra(Intent.EXTRA_SUBJECT))
        assertEquals("image/webp", draft.type)
        @Suppress("DEPRECATION")
        val stream = draft.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)!!
        assertEquals(stream, draft.clipData!!.getItemAt(0).uri)
        assertTrue(draft.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        try {
            val resolver = context.contentResolver
            assertArrayEquals(fixture, resolver.openInputStream(stream)!!.use { it.readBytes() })
            resolver.query(stream, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)!!.use {
                assertTrue(it.moveToFirst())
                assertEquals("poster.jpg", it.getString(0))
            }
        } finally {
            context.contentResolver.delete(stream, null, null)
        }
    }

    @Test fun currentCanvasCanBeAttachedAndReportCanAlsoBeSentWithoutOne() {
        val canvas = Bitmap.createBitmap(2, 1, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
        val attachment = try { BugReport.canvas(context, canvas) } finally { canvas.recycle() }
        try {
            assertEquals("image/png", attachment.mimeType)
            val bitmap = context.contentResolver.openInputStream(attachment.uri)!!.use { BitmapFactory.decodeStream(it) }
            try {
                assertEquals(2, bitmap.width)
                assertEquals(Color.RED, bitmap.getPixel(0, 0))
            } finally {
                bitmap.recycle()
            }
        } finally {
            context.contentResolver.delete(attachment.uri, null, null)
        }
        val draft = BugReport.draft("Brushkin bug report", null)
        assertEquals(Intent.ACTION_SENDTO, draft.action)
        assertEquals("mailto", draft.data!!.scheme)
        assertEquals(BugReport.EMAIL, draft.data!!.schemeSpecificPart.substringBefore('?'))
        assertNull(draft.clipData)
    }
}
