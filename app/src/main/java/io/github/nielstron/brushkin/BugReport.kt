package io.github.nielstron.brushkin

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.TimeUnit

internal object BugReport {
    const val EMAIL = "hr.muendler@gmail.com"
    data class Attachment(val uri: Uri, val mimeType: String)

    /** Keep the bytes readable by the mail app even after the original share grant expires. */
    fun original(context: Context, source: Uri, name: String): Attachment {
        require(source.scheme == ContentResolver.SCHEME_CONTENT) { "The original file cannot be attached" }
        val types = MimeTypeMap.getSingleton()
        val displayName = name.substringAfterLast('/').substringAfterLast('\\').ifBlank { "attachment" }
        val mimeType = context.contentResolver.getType(source)
            ?: types.getMimeTypeFromExtension(displayName.substringAfterLast('.', "").lowercase())
            ?: "application/octet-stream"
        return attachment(context, displayName, mimeType) { out ->
            val input = try {
                context.contentResolver.openInputStream(source) ?: throw FileNotFoundException(displayName)
            } catch (e: FileNotFoundException) {
                context.contentResolver.openTypedAssetFileDescriptor(source, "image/*", null)?.createInputStream() ?: throw e
            }
            input.use { it.copyTo(out) }
        }
    }

    fun canvas(context: Context, bitmap: Bitmap): Attachment =
        attachment(context, "Brushkin-canvas.png", "image/png") { out ->
            if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) throw IOException("Couldn’t encode the canvas")
        }

    /** A crash report as a zip: report.txt, and the system's trace (tombstone or ANR) when there is one. */
    fun crash(context: Context, report: CrashLog.Report): Attachment =
        attachment(context, "Brushkin-crash-report.zip", "application/zip") { out ->
            java.util.zip.ZipOutputStream(out).use { zip ->
                zip.putNextEntry(java.util.zip.ZipEntry("report.txt")); zip.write(report.details.toByteArray()); zip.closeEntry()
                if (report.trace != null) { zip.putNextEntry(java.util.zip.ZipEntry(report.traceName!!)); zip.write(report.trace); zip.closeEntry() }
            }
        }

    private fun attachment(context: Context, name: String, mimeType: String, write: (OutputStream) -> Unit): Attachment {
        val dir = File(context.cacheDir, "share/bug-reports").apply { mkdirs() }
        // Mail apps may reopen an attachment from a saved draft.
        val cutoff = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(30)
        dir.listFiles()?.filter { it.lastModified() < cutoff }?.forEach { it.delete() }
        val extension = MimeTypeMap.getSingleton().getExtensionFromMimeType(mimeType) ?: "bin"
        val file = File.createTempFile("report-", ".$extension", dir)
        try {
            file.outputStream().use(write)
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file, name)
            return Attachment(uri, mimeType)
        } catch (e: Exception) {
            file.delete()
            throw e
        }
    }

    internal fun draft(subject: String, attachment: Attachment?): Intent {
        if (attachment == null) {
            val mailto = Uri.parse("mailto:$EMAIL?subject=${Uri.encode(subject)}")
            return Intent(Intent.ACTION_SENDTO, mailto).putExtra(Intent.EXTRA_SUBJECT, subject)
        }
        return Intent(Intent.ACTION_SEND).apply {
            type = attachment.mimeType
            putExtra(Intent.EXTRA_EMAIL, arrayOf(EMAIL))
            putExtra(Intent.EXTRA_SUBJECT, subject)
            putExtra(Intent.EXTRA_STREAM, attachment.uri)
            clipData = ClipData.newRawUri("Bug report attachment", attachment.uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    /** Opens a draft for the user to review and send. Returns false if no mail app can handle it. */
    fun compose(context: Context, subject: String, attachment: Attachment? = null): Boolean {
        val draft = draft(subject, attachment)
        val intent = if (attachment == null) draft else {
            val manager = context.packageManager
            val mailto = Intent(Intent.ACTION_SENDTO, Uri.fromParts("mailto", EMAIL, null))
            val mailApps = manager.queryIntentActivities(mailto, PackageManager.MATCH_DEFAULT_ONLY)
                .map { it.activityInfo.packageName }.distinct()
            val targets = mailApps.map { Intent(draft).setPackage(it) }
                .filter { it.resolveActivity(manager) != null }
            if (targets.isEmpty()) return false
            if (targets.size == 1) targets.single() else {
                Intent.createChooser(targets.first(), "Email bug report").apply {
                    putExtra(Intent.EXTRA_ALTERNATE_INTENTS, targets.drop(1).toTypedArray())
                }
            }
        }
        return try {
            context.startActivity(intent)
            true
        } catch (_: ActivityNotFoundException) {
            false
        }
    }
}
