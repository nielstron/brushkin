package io.github.nielstron.brushkin

import android.content.ActivityNotFoundException
import android.content.ClipData
import io.github.nielstron.brushkin.export.*
import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewModelScope
import io.github.nielstron.brushkin.engine.NativeGegl
import io.github.nielstron.brushkin.engine.Ora
import io.github.nielstron.brushkin.store.StoreIntegration
import io.github.nielstron.brushkin.ui.BrushkinTheme
import io.github.nielstron.brushkin.ui.EditorScreen
import io.github.nielstron.brushkin.ui.EditorViewModel
import io.github.nielstron.brushkin.ui.FileActions
import io.github.nielstron.brushkin.ui.ImageIssue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainActivity : ComponentActivity(), FileActions {
    private val vm: EditorViewModel by viewModels()
    private lateinit var store: StoreIntegration

    private val pickLayer = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri -> uri?.let { insertImage(it) } }
    private val pickLayerFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let { insertImage(it) } }
    private val pickOpen = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri -> uri?.let { open(it) } }
    private val pickProject = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let { open(it) } }
    private val createProject = registerForActivityResult(ActivityResultContracts.CreateDocument("image/openraster")) { uri -> uri?.let { saveOra(it) } }
    private val pickResources = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        for (u in uris) lifecycleScope.launch {
            val bytes = withContext(Dispatchers.IO) { runCatching { contentResolver.openInputStream(u)?.use { it.readBytes() } }.getOrNull() } ?: return@launch
            vm.importResource(displayName(u), bytes)
        }
    }
    private val createXcf = registerForActivityResult(ActivityResultContracts.CreateDocument("image/x-xcf")) { uri -> uri?.let { saveXcf(it) } }

    /** False while the crash report screen is up: the editor, GEGL and the GPU haven't started. */
    private var editorStarted = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(statusBarStyle = SystemBarStyle.dark(getColor(R.color.ground)))
        // Brushkin crashed last time: offer the report before starting what may have crashed it.
        val report = CrashLog.startupReport
        if (report != null) {
            setContent {
                BrushkinTheme {
                    io.github.nielstron.brushkin.ui.CrashReportScreen(report.summary, report.details,
                        onSend = { sendCrashReport(report); continueAfterCrash(report, savedInstanceState) },
                        onContinue = { continueAfterCrash(report, savedInstanceState) })
                }
            }
            return
        }
        startEditor(savedInstanceState)
    }

    private fun sendCrashReport(report: CrashLog.Report) {
        val subject = "Brushkin crash report (${BuildConfig.VERSION_NAME}, ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL})"
        val attachment = BugReport.crash(this, report)
        // Without a mail app (common on phones without Google services), any app can take it.
        if (!BugReport.compose(this, subject, attachment))
            startActivity(Intent.createChooser(BugReport.draft(subject, attachment).putExtra(Intent.EXTRA_TEXT, report.details), "Send crash report"))
    }

    private fun continueAfterCrash(report: CrashLog.Report, savedInstanceState: Bundle?) {
        CrashLog.handled(this, report)
        NativeGegl.prepare(applicationContext)
        startEditor(savedInstanceState)
        // The lifecycle calls skipped while the report was shown.
        NativeGegl.restoreTileCache()
        store.resume()
    }

    private fun startEditor(savedInstanceState: Bundle?) {
        editorStarted = true
        store = StoreIntegration(this)
        store.start()
        setContent { BrushkinTheme { EditorScreen(vm, this, store) } }
        if (!vm.startupStarted) {
            vm.startupStarted = true
            // Android hands the intent that first started the activity to every later start of it: after
            // it ended the app in the background, or when it's reopened from Recents. A share that started
            // the app was opened then; opening it again would add a copy instead of restoring the tabs.
            val repeated = savedInstanceState != null || intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0
            val shared = if (repeated) null else incomingUri(intent)
            if (!repeated && intent.action == Intent.ACTION_MAIN) vm.offerFirstUseTour()
            if (shared != null) open(shared) else vm.restoreAtStartup()
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!editorStarted) return
        // Clipboard contents can only be inspected while focused.
        if (hasFocus) vm.refreshClipboard()
    }

    /** GIMP's keyboard shortcuts for hardware keyboards (text fields get keys first). */
    override fun onKeyDown(keyCode: Int, event: android.view.KeyEvent): Boolean {
        if (!editorStarted || vm.showGuidedTour) return super.onKeyDown(keyCode, event)
        val e = vm.engine
        val sel = e.info.value.hasSelection
        if (event.isCtrlPressed) {
            when (keyCode) {
                android.view.KeyEvent.KEYCODE_Z -> if (event.isShiftPressed) e.redo() else e.undo()
                android.view.KeyEvent.KEYCODE_Y -> e.redo()
                android.view.KeyEvent.KEYCODE_C -> vm.copy(merged = event.isShiftPressed)
                android.view.KeyEvent.KEYCODE_X -> vm.copy(cut = true)
                android.view.KeyEvent.KEYCODE_V -> vm.paste()
                android.view.KeyEvent.KEYCODE_A -> if (event.isShiftPressed) e.selectNone() else e.selectAll()
                android.view.KeyEvent.KEYCODE_I -> e.selectInvert()
                android.view.KeyEvent.KEYCODE_S -> saveProject()
                else -> return super.onKeyDown(keyCode, event)
            }
            return true
        }
        if (keyCode == android.view.KeyEvent.KEYCODE_Q && event.isShiftPressed) { e.quickMaskToggle(); return true }
        if ((keyCode == android.view.KeyEvent.KEYCODE_DEL || keyCode == android.view.KeyEvent.KEYCODE_FORWARD_DEL) && sel) {
            e.clearSelection(); return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // Opened again during the crash report: the editor takes this intent when it starts.
        if (!editorStarted) { setIntent(intent); return }
        when (intent.action) {
            Intent.ACTION_MAIN -> if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0) vm.offerFirstUseTour()
            Intent.ACTION_VIEW, Intent.ACTION_SEND -> {
                arriving = true
                vm.deferGuidedTour()
                incomingUri(intent)?.let { open(it) }
            }
        }
    }

    private fun incomingUri(i: Intent?): Uri? = when (i?.action) {
        Intent.ACTION_VIEW -> i.data
        Intent.ACTION_SEND -> @Suppress("DEPRECATION") (i.getParcelableExtra(Intent.EXTRA_STREAM) as? Uri)
        else -> null
    }

    private fun prefs() = getSharedPreferences("brushkin", MODE_PRIVATE)

    /** For the review prompt: this start is a visit, unless an image arrives with it ([arriving]). */
    private var visiting = false
    private var arriving = false

    override fun onStart() {
        super.onStart()
        if (!editorStarted) return
        // The UI is back: undo the tile-cache trim from onTrimMemory (UI_HIDDEN and up).
        NativeGegl.restoreTileCache()
        visiting = incomingUri(intent) == null
    }

    override fun onResume() {
        super.onResume()
        if (!editorStarted) return
        store.resume()
        // Here, after onNewIntent (and onStart, in whichever order): an image shared to the running
        // editor isn't a visit, and the review prompt shouldn't come up over it.
        if (visiting && !arriving) store.onVisit()
        visiting = false; arriving = false
    }

    override fun onDestroy() {
        if (editorStarted) store.close()
        super.onDestroy()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (!editorStarted) return
        // Background tabs are saved; only their undo history is lost by letting them go.
        @Suppress("DEPRECATION")
        if (level == TRIM_MEMORY_RUNNING_CRITICAL || level >= TRIM_MEMORY_MODERATE) vm.tabs.releaseBackgroundTabs()
    }

    override fun onPause() {
        super.onPause()
        if (!editorStarted) return
        // Opening Recents only pauses the app, and swiping it away from there ends it almost at once.
        vm.saveForBackground()
    }

    override fun onStop() {
        super.onStop()
        if (!editorStarted) return
        // Autosave off the main thread so leaving the app never stalls.
        vm.saveForBackground()
    }

    // ------------------------------------------------------------------ FileActions

    override fun pickImageLayer() = pickLayer.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
    override fun pickImageLayerFile() = pickLayerFile.launch(arrayOf("image/*", "application/pdf"))
    override fun openImage() = pickOpen.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
    override fun openProject() = pickProject.launch(arrayOf("image/openraster", "image/x-xcf", "application/zip", "application/octet-stream", "image/*", "application/pdf"))
    override fun importResources() = pickResources.launch(arrayOf("*/*"))
    override fun saveXcf() = createXcf.launch("${vm.engine.docName.substringBeforeLast('.')}.xcf")
    override fun saveProject() = createProject.launch("${vm.engine.docName.substringBeforeLast('.')}.ora")

    override fun reportBug() = prepareBugReport("Brushkin bug report") {
        val canvas = vm.engine.flattened()
        try { BugReport.canvas(this, canvas) } finally { canvas.recycle() }
    }

    override fun reportImageIssue(issue: ImageIssue) = prepareBugReport("Brushkin image import bug") {
        BugReport.original(this, issue.uri, issue.name)
    }

    private fun prepareBugReport(subject: String, attachment: suspend () -> BugReport.Attachment) {
        fun compose(file: BugReport.Attachment?) {
            if (!BugReport.compose(this, subject, file))
                vm.messages.tryEmit("No email app available. You can report this to ${BugReport.EMAIL}.")
        }
        lifecycleScope.launch {
            val file = try {
                withContext(Dispatchers.IO) { attachment() }
            } catch (e: CancellationException) { throw e }
              catch (_: Exception) { null }
              catch (_: OutOfMemoryError) { null }
            if (file != null) compose(file) else {
                android.app.AlertDialog.Builder(this@MainActivity)
                    .setMessage("Couldn’t attach the image. Open an email draft without it?")
                    .setPositiveButton("Open draft") { _, _ -> compose(null) }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        }
    }

    override suspend fun exportPreview(options: ImageExportOptions): Bitmap {
        val source = vm.engine.flattened()
        return try { withContext(Dispatchers.IO) {
            val factor = minOf(1f, 1024f / maxOf(source.width, source.height))
            val preview = if (factor == 1f) source else Bitmap.createScaledBitmap(source, maxOf(1,(source.width*factor).toInt()), maxOf(1,(source.height*factor).toInt()), true)
            try { val encoded = options.encode(preview, vm.engine.info.value.exportMetadata)
                android.graphics.BitmapFactory.decodeByteArray(encoded,0,encoded.size) ?: error("Preview unavailable for these settings")
            } finally { if (preview !== source) preview.recycle() }
        } } finally { source.recycle() }
    }

    override fun export(options: ImageExportOptions) {
        if (vm.exportStatus != null) return
        vm.exportedImage = null
        vm.exportStatus = "Preparing image"
        val format = options.format.extension
        lifecycleScope.launch {
            var pending: Uri? = null
            try {
                val snapshot = if (options.animation && options.format in listOf(ImageFormat.WEBP,ImageFormat.GIF)) vm.engine.snapshot() else null
                val metadata = vm.engine.info.value.exportMetadata
                val background = vm.bg
                val bmp = vm.engine.flattened()
                val name = "${vm.engine.docName.substringBeforeLast('.')}-${System.currentTimeMillis() / 1000}.$format"
                vm.exportStatus = "Encoding ${options.format.label}"
                val uri = withContext(Dispatchers.IO) {
                    val bytes = try {
                        val encoded = if (snapshot != null) {
                            if (options.format == ImageFormat.GIF) encodeGifAnimation(snapshot, options) else encodeWebpAnimation(snapshot, options)
                        } else options.encode(bmp, metadata)
                        addExportMetadata(encoded, bmp, options, metadata, assets.open("export/sRGB.icc").use { it.readBytes() }, background)
                    } finally { bmp.recycle() }
                    withContext(Dispatchers.Main) { vm.exportStatus = "Writing image" }
                    val values = ContentValues().apply {
                        put(MediaStore.Images.Media.DISPLAY_NAME, name)
                        put(MediaStore.Images.Media.MIME_TYPE, options.format.mime)
                        put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/Brushkin")
                        put(MediaStore.Images.Media.IS_PENDING, 1)
                    }
                    val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: error("Couldn't create file")
                    pending = uri
                    (contentResolver.openOutputStream(uri) ?: throw java.io.IOException("Couldn't open output stream")).use { it.write(bytes) }
                    contentResolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
                    uri
                }
                pending = null
                store.recordExport()
                vm.exportedImage = io.github.nielstron.brushkin.ui.ExportedImage(uri, options.format.mime)
            } catch (e: CancellationException) {
                pending?.let { withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) { contentResolver.delete(it, null, null) } }
                throw e
            } catch (t: Throwable) {
                pending?.let { withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) { contentResolver.delete(it, null, null) } }
                vm.messages.tryEmit("Export failed: ${t.message}")
            } finally { vm.exportStatus = null }
        }
    }

    override fun openExport(uri: Uri, mime: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (_: ActivityNotFoundException) { vm.messages.tryEmit("No app is installed to open this file") }
    }

    override fun share() {
        lifecycleScope.launch {
            try {
                val bmp = vm.engine.flattened()
                val file = try {
                    withContext(Dispatchers.IO) {
                        val dir = File(cacheDir, "share").apply { mkdirs() }
                        val safeName = vm.engine.docName.substringAfterLast('/').substringAfterLast('\\').substringBeforeLast('.').ifEmpty { "image" }
                        File(dir, "$safeName.png").also { f -> f.outputStream().use { it.write(Ora.encode(bmp, "png")) } }
                    }
                } finally { bmp.recycle() }
                val uri = FileProvider.getUriForFile(this@MainActivity, "$packageName.files", file)
                startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                    type = "image/png"; putExtra(Intent.EXTRA_STREAM, uri); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }, "Share image"))
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                vm.messages.tryEmit("Share failed: ${t.message}")
            }
        }
    }

    private val stickerStore by lazy { StickerStore(this) }

    override suspend fun stickerPacks() = withContext(Dispatchers.IO) { stickerStore.packs() }
    override suspend fun addSticker(packId: String?, name: String, emoji: String): StickerPack {
        val image = vm.engine.stickerImage()
        return try { withContext(Dispatchers.IO) { stickerStore.add(image, packId, name, emoji) } }
        finally { image.recycle() }
    }
    override suspend fun removeSticker(packId: String, file: String) = withContext(Dispatchers.IO) { stickerStore.remove(packId, file) }

    override fun importWhatsApp(packId: String) {
        lifecycleScope.launch {
            try {
                val pack = withContext(Dispatchers.IO) { stickerStore.pack(packId) }
                require(pack.stickers.size in WHATSAPP_MIN_STICKERS..WHATSAPP_MAX_STICKERS)
                val intent = Intent("com.whatsapp.intent.action.ENABLE_STICKER_PACK").apply {
                    putExtra("sticker_pack_id", pack.id)
                    putExtra("sticker_pack_authority", "$packageName.stickers")
                    putExtra("sticker_pack_name", pack.name)
                    setPackage("com.whatsapp")
                }
                if (intent.resolveActivity(packageManager) == null) intent.setPackage("com.whatsapp.w4b")
                startActivity(intent)
            } catch (_: ActivityNotFoundException) {
                vm.messages.tryEmit("Install WhatsApp or WhatsApp Business to import this pack. Your stickers are saved in Brushkin.")
            } catch (t: Exception) {
                vm.messages.tryEmit("Sticker import failed: ${t.message}")
            }
        }
    }

    override fun exportTelegram(emoji: String) {
        lifecycleScope.launch {
            try {
                val source = vm.engine.stickerImage()
                val file = try { withContext(Dispatchers.IO) {
                    val bitmap = stickerBitmap(source)
                    try {
                        val dir = File(cacheDir, "share").apply { mkdirs() }
                        File(dir, "sticker-${java.util.UUID.randomUUID()}.webp").also { it.writeBytes(encodeSticker(bitmap, 512_000)) }
                    } finally { bitmap.recycle() }
                } } finally { source.recycle() }
                val uri = FileProvider.getUriForFile(this@MainActivity, "$packageName.files", file)
                startActivity(Intent("org.telegram.messenger.CREATE_STICKER_PACK").apply {
                    type = "image/*"
                    putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(uri))
                    putStringArrayListExtra("STICKER_EMOJIS", arrayListOf(emoji))
                    putExtra("IMPORTER", packageName)
                    clipData = ClipData.newUri(contentResolver, "Sticker", uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                })
            } catch (_: ActivityNotFoundException) {
                vm.messages.tryEmit("Install Telegram to import your sticker")
            } catch (t: Exception) {
                vm.messages.tryEmit("Sticker export failed: ${t.message}")
            }
        }
    }

    private fun isInternalPrivateUri(uri: Uri): Boolean {
        if (uri.scheme.equals("file", ignoreCase = true)) {
            val path = uri.path ?: return true
            val canonical = runCatching { File(path).canonicalPath }.getOrNull() ?: return true
            val dataDir = runCatching { File(applicationInfo.dataDir).canonicalPath }.getOrDefault(applicationInfo.dataDir)
            return canonical == dataDir || canonical.startsWith("$dataDir${File.separator}")
        }
        return false
    }

    private fun openExternalStream(uri: Uri): java.io.InputStream {
        if (isInternalPrivateUri(uri)) throw SecurityException("Cannot access internal app files")
        return try {
            contentResolver.openInputStream(uri) ?: throw java.io.FileNotFoundException(uri.toString())
        } catch (e: java.io.FileNotFoundException) {
            if (uri.scheme != android.content.ContentResolver.SCHEME_CONTENT) throw e
            contentResolver.openTypedAssetFileDescriptor(uri, "image/*", null)?.createInputStream() ?: throw e
        }
    }

    private fun displayName(uri: Uri): String = runCatching {
        if (isInternalPrivateUri(uri)) return@runCatching null
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
    }.getOrNull() ?: "Untitled"

    private fun insertImage(uri: Uri) {
        lifecycleScope.launch {
            val name = withContext(Dispatchers.IO) { displayName(uri) }
            try {
                val data = withContext(Dispatchers.IO) { openExternalStream(uri).use { it.readBytes() } }
                if (askPages(data, name, uri, insert = true)) return@launch
                val result = withContext(Dispatchers.IO) { ImageImport.firstFrame(data) }
                if (result.originalWidth != result.bitmap.width || result.originalHeight != result.bitmap.height)
                    vm.messages.tryEmit("Scaled from ${result.originalWidth}×${result.originalHeight} to ${result.bitmap.width}×${result.bitmap.height} to fit in memory")
                vm.placeFloating(result.bitmap, name.substringBeforeLast('.'))
                if (result.metadataWarning) vm.imageIssue = ImageIssue.metadata(name, uri)
            } catch (e: CancellationException) { throw e }
              catch (e: Exception) { vm.imageIssue = ImageIssue.failed(name, uri, e, "insert") }
              catch (e: OutOfMemoryError) { vm.imageIssue = ImageIssue.failed(name, uri, e, "insert") }
        }
    }

    /**
     * SVG, PDF and multi-page TIFF: ask about size, pages and so on first, as GIMP does (or for a
     * PDF's password). False when [data] needs no questions.
     */
    private suspend fun askPages(data: ByteArray, name: String, uri: Uri, insert: Boolean, password: String? = null): Boolean {
        val source = try { withContext(Dispatchers.IO) { PageImport.probe(data, password) } }
            catch (e: PageImport.PasswordRequired) {
                vm.pendingPassword = PageImport.Locked(data, name, insert, e.wrong, uri)
                vm.dialog = "pdf-password"
                return true
            } ?: return false
        if (!PageImport.asks(source)) return false
        vm.pendingPages = PageImport.Pending(source, name, insert, uri)
        vm.dialog = "page-import"
        return true
    }

    override fun unlockPdf(locked: PageImport.Locked, password: String) {
        lifecycleScope.launch {
            try { askPages(locked.data, locked.name, locked.uri, locked.insert, password) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                vm.imageIssue = ImageIssue.failed(locked.name, locked.uri, e)
                if (!locked.insert) vm.ensureRestored()
            }
            catch (e: OutOfMemoryError) {
                vm.imageIssue = ImageIssue.failed(locked.name, locked.uri, e)
                if (!locked.insert) vm.ensureRestored()
            }
        }
    }

    override fun importPages(pending: PageImport.Pending, options: PageImport.Options) {
        if (vm.importStatus != null) return
        vm.importStatus = if (pending.insert) "Inserting image" else "Opening image"
        vm.viewModelScope.launch {
            try {
                if (pending.insert) {
                    val raster = withContext(Dispatchers.IO) { ImageImport.page(pending.source, options) }
                    val scaled = raster.bitmap.width != options.width && pending.source.kind != PageImport.Kind.TIFF
                    // Drawn at the chosen size: place it 1:1, centered, instead of fitting it into the canvas.
                    val s = vm.engine.stack
                    vm.placeFloating(raster.bitmap, pending.name.substringBeforeLast('.'),
                        android.graphics.Point((s.width - raster.bitmap.width) / 2, (s.height - raster.bitmap.height) / 2))
                    if (scaled) vm.messages.tryEmit("Drawn at ${raster.bitmap.width}×${raster.bitmap.height} to fit in memory")
                } else {
                    val docs = withContext(Dispatchers.IO) { ImageImport.openPages(pending.source, options, pending.name) }
                    for (d in docs) {
                        d.note?.let { vm.messages.tryEmit(it) }
                        vm.tabs.open(d.stack, d.name ?: pending.name).join()
                    }
                }
            } catch (t: Exception) {
                if (t is kotlinx.coroutines.CancellationException) throw t
                vm.imageIssue = ImageIssue.failed(pending.name, pending.uri, t)
                if (!pending.insert) vm.ensureRestored()
            } catch (t: OutOfMemoryError) {
                vm.imageIssue = ImageIssue.failed(pending.name, pending.uri, t)
                if (!pending.insert) vm.ensureRestored()
            } finally { vm.importStatus = null; vm.startupLoading = false }
        }
    }

    private fun open(uri: Uri) {
        if(vm.importStatus!=null)return
        vm.importStatus="Opening image"
        vm.viewModelScope.launch {
            val name = withContext(Dispatchers.IO) { displayName(uri) }
            try {
                val data = withContext(Dispatchers.IO) { openExternalStream(uri).use { it.readBytes() } }
                // By content, not name: downloads arrive as "x.ora (3)" or without an extension, typed application/octet-stream.
                if (io.github.nielstron.brushkin.engine.Xcf.looks(data)) {
                    val stack = withContext(Dispatchers.IO) { io.github.nielstron.brushkin.engine.Xcf.read(data) }
                    vm.tabs.open(stack, name).join()
                } else if (Ora.looks(data) || name.endsWith(".ora", ignoreCase = true)) {
                    val stack = withContext(Dispatchers.IO) { Ora.read(data.inputStream()) }
                    vm.tabs.open(stack, name).join()
                } else {
                    if (askPages(data, name, uri, insert = false)) return@launch
                    val result = withContext(Dispatchers.IO) { ImageImport.open(data,name) }
                    if(result.originalWidth!=result.stack.width || result.originalHeight!=result.stack.height)
                        vm.messages.tryEmit("Scaled from ${result.originalWidth}×${result.originalHeight} to ${result.stack.width}×${result.stack.height} to fit in memory")
                    result.note?.let { vm.messages.tryEmit(it) }
                    vm.tabs.open(result.stack, name).join()
                    if (result.metadataWarning) vm.imageIssue = ImageIssue.metadata(name, uri)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                vm.imageIssue = ImageIssue.failed(name, uri, e)
                vm.ensureRestored()
            } catch (e: OutOfMemoryError) {
                vm.imageIssue = ImageIssue.failed(name, uri, e)
                vm.ensureRestored()
            } finally { vm.importStatus=null; vm.startupLoading=false }
        }
    }

    /** The image takes the name of the file it was saved as. */
    private suspend fun nameAfter(uri: Uri) {
        val name = withContext(Dispatchers.IO) { runCatching { contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null } }.getOrNull() }
        if (name != null) vm.tabs.rename(vm.tabs.active, name)
    }

    private fun saveXcf(uri: Uri) {
        lifecycleScope.launch {
            try {
                val snap = vm.engine.snapshot()
                withContext(Dispatchers.IO) { (contentResolver.openOutputStream(uri, "wt") ?: throw java.io.IOException("Couldn't open output stream")).use { io.github.nielstron.brushkin.engine.Xcf.write(snap, it) } }
                nameAfter(uri)
                vm.messages.tryEmit("Saved for GIMP")
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                vm.messages.tryEmit("Save failed: ${t.message}")
            }
        }
    }

    private fun saveOra(uri: Uri) {
        lifecycleScope.launch {
            try {
                val snap = vm.engine.snapshot()
                withContext(Dispatchers.IO) { (contentResolver.openOutputStream(uri, "wt") ?: throw java.io.IOException("Couldn't open output stream")).use { Ora.write(snap, it) } }
                nameAfter(uri)
                vm.messages.tryEmit("Project saved")
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                vm.messages.tryEmit("Save failed: ${t.message}")
            }
        }
    }
}
