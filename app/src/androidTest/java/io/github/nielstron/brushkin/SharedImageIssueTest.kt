package io.github.nielstron.brushkin

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Color
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.core.content.FileProvider
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import io.github.nielstron.brushkin.export.NativeExport
import io.github.nielstron.brushkin.ui.EditorViewModel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File

class SharedImageIssueTest {
    @get:Rule val ui = editorComposeRule()

    @Test fun pasteLayerRecoversWebpPixelsAndReportsOriginalMetadata() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext
        val vm = ui.runOnUiThread { ViewModelProvider(ui.activity)[EditorViewModel::class.java] }
        ui.waitUntil(30_000) { !vm.startupLoading && ui.activity.hasWindowFocus() }
        val clipboard = app.getSystemService(ClipboardManager::class.java)
        val previousClip = ui.runOnIdle { clipboard.primaryClip }
        val directory = File(app.cacheDir, "share").apply { mkdirs() }
        val file = File.createTempFile("pasted-", ".webp", directory)
        val uri = FileProvider.getUriForFile(app, "${app.packageName}.files", file)
        try {
            val webp = instrumentation.context.assets.open("decoder/exif-tiff.webp").use { it.readBytes() }
            val badDirectoryOffset = byteArrayOf(73, 73, 42, 0, 100, 0, 0, 0)
            file.writeBytes(NativeExport.webpMetadata(webp, badDirectoryOffset, null, null))
            ui.runOnIdle {
                clipboard.setPrimaryClip(ClipData.newUri(app.contentResolver, file.name, uri))
                vm.paste()
            }
            ui.waitUntil(10_000) { vm.engine.floating?.name == "Pasted Layer" }
            val image = vm.engine.floating!!.bitmap
            assertEquals(3, image.width)
            assertEquals(2, image.height)
            assertEquals(Color.MAGENTA, image.getPixel(2, 1))
            val issue = ui.runOnIdle { vm.imageIssue }
            assertEquals("Recoverable pasted metadata keeps its report attachment", uri, issue?.uri)
            assertTrue(issue!!.message.contains("metadata", ignoreCase = true))
        } finally {
            vm.engine.cancelFloating().join()
            ui.runOnIdle {
                vm.imageIssue = null
                if (clipboard.primaryClip?.getItemAt(0)?.uri == uri) {
                    if (previousClip == null) clipboard.clearPrimaryClip() else clipboard.setPrimaryClip(previousClip)
                }
            }
            file.delete()
        }
    }

    @Test fun reportsOriginalForRecoveredMetadataAndForUnreadableImages() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val vm = ui.runOnUiThread { ViewModelProvider(ui.activity)[EditorViewModel::class.java] }
        ui.waitUntil(30_000) { !vm.startupLoading }
        val directory = File(app.cacheDir, "share").apply { mkdirs() }
        val recovered = File.createTempFile("recoverable-", ".webp", directory)
        val unreadable = File.createTempFile("unreadable-", ".webp", directory)

        fun share(file: File, bytes: ByteArray) {
            file.writeBytes(bytes)
            val uri = FileProvider.getUriForFile(app, "${app.packageName}.files", file)
            app.startActivity(Intent(app, MainActivity::class.java).apply {
                action = Intent.ACTION_SEND
                type = "image/webp"
                putExtra(Intent.EXTRA_STREAM, uri)
                clipData = ClipData.newUri(app.contentResolver, file.name, uri)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            })
            ui.waitUntil(30_000) { vm.importStatus == null && vm.imageIssue?.uri == uri }
            val issue = ui.runOnIdle { vm.imageIssue!! }
            assertEquals(file.name, issue.name)
            assertArrayEquals(bytes, app.contentResolver.openInputStream(issue.uri)!!.use { it.readBytes() })
            ui.onNodeWithText(issue.message, substring = true).assertIsDisplayed()
            ui.onNodeWithText("Report bug").assertIsDisplayed()
        }

        try {
            val assets = InstrumentationRegistry.getInstrumentation().context.assets
            val webp = assets.open("decoder/exif-tiff.webp").use { it.readBytes() }
            val badDirectoryOffset = byteArrayOf(73, 73, 42, 0, 100, 0, 0, 0)
            share(recovered, NativeExport.webpMetadata(webp, badDirectoryOffset, null, null))
            assertTrue(vm.imageIssue!!.message.contains("metadata", ignoreCase = true))
            assertEquals(recovered.name, vm.tabs.active.name)
            val bitmap = vm.engine.snapshot().layers.single().pixels.toBitmap()
            try {
                assertEquals(Color.MAGENTA, bitmap.getPixel(2, 1))
            } finally {
                bitmap.recycle()
            }

            share(unreadable, "Unreadable image data".toByteArray())
            assertTrue(vm.imageIssue!!.message.contains("Couldn't open"))
            assertEquals(recovered.name, vm.tabs.active.name)
        } finally {
            ui.runOnIdle { vm.imageIssue = null }
            if (vm.tabs.active.name == recovered.name) vm.tabs.close(vm.tabs.active).join()
            recovered.delete()
            unreadable.delete()
        }
    }
}
