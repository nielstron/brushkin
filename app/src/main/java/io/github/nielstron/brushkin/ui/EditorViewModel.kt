package io.github.nielstron.brushkin.ui

import android.app.Application
import android.graphics.Color
import android.graphics.Point
import android.graphics.PointF
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import io.github.nielstron.brushkin.engine.BrushSettings
import io.github.nielstron.brushkin.engine.Engine
import io.github.nielstron.brushkin.engine.GradientShape
import io.github.nielstron.brushkin.engine.PaintTool
import io.github.nielstron.brushkin.engine.ResourceStore
import io.github.nielstron.brushkin.engine.SelectMode
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.roundToInt

enum class ToolGroup(val label: String) { SELECT("Select"), PAINT("Paint"), TRANSFORM("Transform"), COLORS("Colors"), FILTER("Filters"), OTHER("Other") }

enum class Tool(val label: String, val group: ToolGroup, val paint: PaintTool? = null, /** Opens this filter (live preview panel). */ val filter: String? = null) {
    RECT_SELECT("Rectangle", ToolGroup.SELECT),
    ELLIPSE_SELECT("Ellipse", ToolGroup.SELECT),
    FREE_SELECT("Free", ToolGroup.SELECT),
    FUZZY_SELECT("Fuzzy", ToolGroup.SELECT),
    COLOR_SELECT("By Color", ToolGroup.SELECT),
    OBJECT_SELECT("Object", ToolGroup.SELECT),
    /** Cuts an object out as a sticker: a loop drawn around it (or a tap) picks it with MobileSAM. */
    STICKER("Sticker", ToolGroup.SELECT),
    SCISSORS("Scissors", ToolGroup.SELECT),
    BRUSH("Paintbrush", ToolGroup.PAINT, PaintTool.BRUSH),
    PENCIL("Pencil", ToolGroup.PAINT, PaintTool.PENCIL),
    AIRBRUSH("Airbrush", ToolGroup.PAINT, PaintTool.AIRBRUSH),
    ERASER("Eraser", ToolGroup.PAINT, PaintTool.ERASER),
    SMUDGE("Smudge", ToolGroup.PAINT, PaintTool.SMUDGE),
    CLONE("Clone", ToolGroup.PAINT, PaintTool.CLONE),
    HEAL("Heal", ToolGroup.PAINT, PaintTool.HEAL),
    DODGE_BURN("Dodge / Burn", ToolGroup.PAINT, PaintTool.DODGE),
    BLUR_SHARPEN("Blur / Sharpen", ToolGroup.PAINT, PaintTool.BLUR),
    INK("Ink", ToolGroup.PAINT, PaintTool.BRUSH),
    MYPAINT("MyPaint Brush", ToolGroup.PAINT, PaintTool.BRUSH),
    PERSPECTIVE_CLONE("Persp. Clone", ToolGroup.PAINT, PaintTool.CLONE),
    REMOVE_OBJECT("Remove Object", ToolGroup.PAINT),
    BUCKET("Bucket Fill", ToolGroup.PAINT),
    GRADIENT("Gradient", ToolGroup.PAINT),
    // On-device models; picking one runs it (see isAction).
    DEPTH_BLUR("Depth Blur", ToolGroup.FILTER),
    UPSCALE("Upscale", ToolGroup.FILTER),
    DENOISE("Denoise", ToolGroup.FILTER),
    DEBLUR("Deblur", ToolGroup.FILTER),
    GAUSSIAN_BLUR("Gaussian Blur", ToolGroup.FILTER, filter = "Gaussian Blur"),
    UNSHARP_MASK("Unsharp Mask", ToolGroup.FILTER, filter = "Unsharp Mask"),
    NOISE_REDUCTION("Noise Reduct.", ToolGroup.FILTER, filter = "Noise Reduction"),
    MOTION_BLUR("Motion Blur", ToolGroup.FILTER, filter = "Motion Blur"),
    VIGNETTE("Vignette", ToolGroup.FILTER, filter = "Vignette"),
    DROP_SHADOW("Drop Shadow", ToolGroup.FILTER, filter = "Drop Shadow"),
    PIXELIZE("Pixelize", ToolGroup.FILTER, filter = "Pixelize"),
    RIPPLE("Ripple", ToolGroup.FILTER, filter = "Ripple"),
    WHIRL_PINCH("Whirl/Pinch", ToolGroup.FILTER, filter = "Whirl and Pinch"),
    LENS_DISTORTION("Lens Distortion", ToolGroup.FILTER, filter = "Lens Distortion"),
    RGB_NOISE("RGB Noise", ToolGroup.FILTER, filter = "RGB Noise"),
    // Color adjustments (each opens its live-preview panel).
    CURVES("Curves", ToolGroup.COLORS, filter = "Curves"),
    LEVELS("Levels", ToolGroup.COLORS, filter = "Levels"),
    BRIGHTNESS_CONTRAST("Bright./Contrast", ToolGroup.COLORS, filter = "Brightness-Contrast"),
    HUE_SATURATION("Hue/Saturation", ToolGroup.COLORS, filter = "Hue-Saturation"),
    COLOR_TO_ALPHA("Color to Alpha", ToolGroup.COLORS, filter = "Color to Alpha"),
    COLOR_BALANCE("Color Balance", ToolGroup.COLORS, filter = "Color Balance"),
    EXPOSURE("Exposure", ToolGroup.COLORS, filter = "Exposure"),
    SHADOWS_HIGHLIGHTS("Shadows/Highl.", ToolGroup.COLORS, filter = "Shadows-Highlights"),
    COLORIZE("Colorize", ToolGroup.COLORS, filter = "Colorize"),
    CHANNEL_MIXER("Channel Mixer", ToolGroup.COLORS, filter = "Channel Mixer"),
    THRESHOLD("Threshold", ToolGroup.COLORS, filter = "Threshold"),
    POSTERIZE("Posterize", ToolGroup.COLORS, filter = "Posterize"),
    /** Move and rotate: drag inside to move, outside or on the handle to rotate, then apply. */
    MOVE("Move/Rotate", ToolGroup.TRANSFORM),
    SCALE("Scale", ToolGroup.TRANSFORM),
    FLIP("Flip", ToolGroup.TRANSFORM),
    SHEAR("Shear", ToolGroup.TRANSFORM),
    PERSPECTIVE("Perspective", ToolGroup.TRANSFORM),
    TRANSFORM_3D("3D Transform", ToolGroup.TRANSFORM),
    HANDLE("Handle Transform", ToolGroup.TRANSFORM),
    WARP("Warp", ToolGroup.TRANSFORM),
    CAGE("Cage", ToolGroup.TRANSFORM),
    ALIGN("Align", ToolGroup.TRANSFORM),
    CROP("Crop", ToolGroup.TRANSFORM),
    NAVIGATE("Navigate", ToolGroup.OTHER),
    PATHS("Paths", ToolGroup.OTHER),
    PICKER("Color Picker", ToolGroup.OTHER),
    TEXT("Text", ToolGroup.OTHER),
    MEME("Meme Text", ToolGroup.OTHER);

    val isSelect get() = group == ToolGroup.SELECT
    /** Tools with a Pick chip to sample the foreground color instead of painting. */
    val supportsPickMode get() = paint?.isEffect == false || this == BUCKET || this == GRADIENT
    /** Taps pick an object (MobileSAM). */
    val picksObjects get() = this == OBJECT_SELECT || this == REMOVE_OBJECT || this == STICKER
    /** One-shot commands listed with the tools: picking one runs it and keeps the current tool. */
    val isAction get() = this == DEPTH_BLUR || this == UPSCALE || this == DENOISE || this == DEBLUR || filter != null
    /** Tools that work on a lifted copy of the layer (applied or cancelled as a whole). */
    val liftsLayer get() = this == MOVE || this == SCALE || this == SHEAR || this == PERSPECTIVE ||
        this == TRANSFORM_3D || this == HANDLE || this == WARP || this == CAGE
    /** Transform tools with handles and Apply/Cancel (everything that lifts except Move). */
    val confirmTransform get() = liftsLayer && !directTransform
    /** One drag finishes the edit, so it's applied right away (undo takes it back); no Apply step. */
    val directTransform get() = this == MOVE || this == SCALE || this == SHEAR || this == TRANSFORM_3D
}

data class ExportedImage(val uri: android.net.Uri, val mime: String)

/**
 * A problem with an image from elsewhere. [noAccess]: the sending (or copying) app gave no read
 * access, which picking the file in Brushkin fixes, so there's nothing to report; [verb] says how
 * it was coming in.
 */
data class ImageIssue(val message: String, val name: String, val uri: Uri, val noAccess: Boolean = false, val verb: String = "open") {
    companion object {
        fun failed(name: String, uri: Uri, cause: Throwable, verb: String = "open"): ImageIssue {
            if (cause is SecurityException) {
                val from = if (verb == "paste") "copied" else "shared"
                val then = if (verb == "open") "open" else "insert"
                return ImageIssue("The app that $from this image didn't give Brushkin access to it. Choose the file here to $then it.", name, uri, noAccess = true, verb = verb)
            }
            val detail = if (cause is OutOfMemoryError) "The image is too large to fit in memory."
                else cause.localizedMessage?.takeIf { it.isNotBlank() }
            val message = listOfNotNull("Couldn't $verb $name.", detail).joinToString(" ")
            return ImageIssue(message, name, uri)
        }

        fun metadata(name: String, uri: Uri) =
            ImageIssue("Skipped unreadable metadata in $name. The image pixels are available.", name, uri)
    }
}

enum class Sheet { NONE, TOOLS, OPTIONS, COLOR, LAYERS, INSERT, HISTORY }

/** Leaving the app saves at once; this covers the ways of ending it that skip that, like a crash. */
private const val AUTOSAVE_DELAY_MS = 10_000L

/** Longest side of the Sticker tool's on-canvas preview (px). */
private const val STICKER_PREVIEW_SIDE = 1024

class EditorViewModel private constructor(app: Application, sharedResources: ResourceStore?) : AndroidViewModel(app) {
    constructor(app: Application) : this(app, null)

    /** Practice uses the same editor and tools, but has its own engine, settings, and undo history. */
    internal val liveTour = if (sharedResources == null) null else LiveTour()
    private val practiceStore = ViewModelStore()
    internal var practiceEditor by mutableStateOf<EditorViewModel?>(null)
        private set
    val showGuidedTour get() = practiceEditor != null
    private var offerAfterRestore = false
    private var suspendedView: CanvasView.SavedView? = null

    val engine = Engine()
    val messages = MutableSharedFlow<String>(extraBufferCapacity = 8)
    var startupLoading by mutableStateOf(true)
    var startupStarted = false
    var importStatus by mutableStateOf<String?>(null)
    var exportStatus by mutableStateOf<String?>(null)
    var exportedImage by mutableStateOf<ExportedImage?>(null)
    var imageIssue by mutableStateOf<ImageIssue?>(null)

    private val documentPrefs = app.getSharedPreferences("brushkin", 0)
    private val tourPendingKey = "guided-tour-pending"

    init {
        // Capture this before restoring tabs or opening the first image shared into a fresh install.
        if (liveTour == null && !documentPrefs.contains(tourPendingKey)) {
            val hasPreviousSession = documentPrefs.contains("tabs") || documentPrefs.contains("name") ||
                File(app.filesDir, "autosave.ora").exists()
            documentPrefs.edit().putBoolean(tourPendingKey, !hasPreviousSession).apply()
        }
    }

    fun offerFirstUseTour() {
        if (!documentPrefs.getBoolean(tourPendingKey, false) || importStatus != null || dialog != null) return
        if (startupLoading) offerAfterRestore = true else startGuidedTour()
    }

    fun startGuidedTour() {
        if (startupLoading || liveTour != null || practiceEditor != null) return
        suspendedView = canvas?.view?.saveView()
        val app = getApplication<Application>()
        val factory = viewModelFactory { initializer { EditorViewModel(app, resources) } }
        practiceEditor = ViewModelProvider.create(practiceStore, factory)[EditorViewModel::class]
    }

    /** Restore the viewport after Compose remounts the user's editor following practice. */
    internal fun restoreCanvasView(view: CanvasView) {
        val saved = suspendedView ?: return
        suspendedView = null
        view.restoreView(saved)
    }

    fun dismissGuidedTour() {
        documentPrefs.edit().putBoolean(tourPendingKey, false).apply()
        deferGuidedTour()
    }

    /** Receiving an external image has priority. An interrupted first tour can still be offered later. */
    fun deferGuidedTour() {
        offerAfterRestore = false
        practiceEditor = null
        practiceStore.clear()
    }

    // The practice editor starts with the default dock and never reads or writes the user's tool choices.
    private val toolPrefs = if (liveTour == null) app.getSharedPreferences("brushkin-tools", 0) else null
    private val slots = mutableStateListOf<Tool>().apply {
        for ((index, default) in listOf(Tool.NAVIGATE, Tool.BRUSH).withIndex()) {
            val saved = toolPrefs?.getString("dock-tool-$index", null)
            add(Tool.entries.firstOrNull { it.name == saved && !it.isAction } ?: default)
        }
    }
    val dockTools: List<Tool> get() = slots
    var activeToolSlot by mutableIntStateOf(toolPrefs?.getInt("active-dock-slot", 0) ?: 0)
        private set
    val tool: Tool get() = slots[activeToolSlot]
    var toolPickerSlot by mutableIntStateOf(activeToolSlot)
        private set
    // Inserting while the hand is selected temporarily gives canvas gestures to the placed image.
    private var placingFromHand by mutableStateOf(false)
    val navigating get() = tool == Tool.NAVIGATE && !(placingFromHand && engine.floating != null)
    /** Last editing tool, whose unfinished work can be resumed after navigating. */
    private var editingTool = Tool.BRUSH
    private var needsToolSetup = true
    var lastPaintTool by mutableStateOf(Tool.BRUSH)
    var sheet by mutableStateOf(Sheet.NONE)
    var showMenu by mutableStateOf(false)
    var dialog by mutableStateOf<String?>(null)
    /** The SVG, PDF or TIFF the "page-import" dialog asks about. */
    var pendingPages: io.github.nielstron.brushkin.export.PageImport.Pending? = null
    /** The encrypted PDF the "pdf-password" dialog asks about. */
    var pendingPassword: io.github.nielstron.brushkin.export.PageImport.Locked? = null

    var fg by mutableStateOf(0xFF1E5F74.toInt())
    var bg by mutableStateOf(Color.WHITE)
    val recentColors = mutableStateListOf(0xFF1E5F74.toInt(), 0xFFF2B66D.toInt(), 0xFFC46A5A.toInt(), 0xFF1A1A24.toInt())

    private val brushSettings = mutableStateOf(
        mapOf(
            Tool.BRUSH to BrushSettings(size = 24f, hardness = 0.3f),
            Tool.PENCIL to BrushSettings(size = 4f, hardness = 1f, pressureSize = false, pressureOpacity = false, smoothing = 0f),
            Tool.AIRBRUSH to BrushSettings(size = 80f, hardness = 0f, pressureSize = false),
            Tool.ERASER to BrushSettings(size = 40f, hardness = 0.6f, pressureOpacity = false),
            Tool.SMUDGE to BrushSettings(size = 40f, hardness = 0.2f, opacity = 0.8f, pressureSize = false),
            Tool.CLONE to BrushSettings(size = 60f, hardness = 0.5f, pressureSize = false, pressureOpacity = false),
            Tool.HEAL to BrushSettings(size = 60f, hardness = 0.3f, pressureSize = false, pressureOpacity = false),
            Tool.DODGE_BURN to BrushSettings(size = 90f, hardness = 0f, opacity = 0.6f, rate = 0.5f, pressureSize = false),
            Tool.BLUR_SHARPEN to BrushSettings(size = 70f, hardness = 0.2f, rate = 0.5f, pressureSize = false),
            // GIMP's Ink: a hard elliptical blob that thins with speed and follows the pen.
            Tool.INK to BrushSettings(size = 10f, hardness = 1f, shape = io.github.nielstron.brushkin.engine.TipShape.FLAT, aspect = 0.55f, angle = 30f, spacing = 0.04f,
                pressureOpacity = false, smoothing = 0.5f, velocitySize = -0.6f, tiltAngle = true),
            Tool.MYPAINT to io.github.nielstron.brushkin.engine.GimpFormats.readMyb(io.github.nielstron.brushkin.engine.ResourceStore.BUILTIN_MYPAINT[0].second, "Pencil").settings,
            Tool.PERSPECTIVE_CLONE to BrushSettings(size = 60f, hardness = 0.5f, pressureSize = false, pressureOpacity = false),
        )
    )

    // Resources (GIMP brushes, gradients, palettes, patterns, MyPaint brushes), shared by all images.
    val resources = sharedResources ?: ResourceStore(File(app.filesDir, "resources")).also { io.github.nielstron.brushkin.engine.Library.store = it }
    var gradient by mutableStateOf(io.github.nielstron.brushkin.engine.GradientRes.FG_BG)
    var gradientReverse by mutableStateOf(false)
    var palette by mutableStateOf<io.github.nielstron.brushkin.engine.PaletteRes?>(null)
    var pattern by mutableStateOf<io.github.nielstron.brushkin.engine.PatternRes?>(null)
    var fillWithPattern by mutableStateOf(false)
    var myPaintBrush by mutableStateOf("Pencil")

    fun importResource(name: String, bytes: ByteArray) {
        viewModelScope.launch {
            val before = resources.fonts.value.map { it.file }.toSet()
            val r = withContext(Dispatchers.IO) { runCatching { resources.import(name, bytes) } }
            // Fonts are added from the text tool's font list ("Add font…"): use the new one right away.
            resources.fonts.value.firstOrNull { it.file !in before }?.let { f -> textEdit?.let { updateTextEdit(it.spec.copy(family = f.family)) } }
            messages.tryEmit(r.fold({ "Imported $it “${name.substringBeforeLast('.')}”" }, { it.message ?: "Couldn't import $name" }))
        }
    }

    /** Saves the current generated tip (shape, spikes, hardness…) as a GIMP .gbr brush. */
    fun saveGeneratedBrush() {
        val s = settings
        viewModelScope.launch(Dispatchers.IO) {
            val d = s.size.roundToInt().coerceIn(8, 512)
            val tip = io.github.nielstron.brushkin.engine.TipCache.get(d.toFloat(), s.copy(tipImage = null), false)
            val scaled = android.graphics.Bitmap.createScaledBitmap(tip, d, d, true)
            val mask = ByteArray(d * d).also { val buf = java.nio.ByteBuffer.allocate(scaled.rowBytes * d); scaled.copyPixelsToBuffer(buf); for (y in 0 until d) System.arraycopy(buf.array(), y * scaled.rowBytes, it, y * d, d) }
            if (scaled !== tip) scaled.recycle()
            val existing = resources.brushes.value.mapTo(HashSet()) { it.name }
            var n = resources.brushes.value.size + 1
            while ("Generated $n" in existing) n++
            val name = "Generated $n"
            val b = resources.saveBrush(name, mask, d, d)
            withContext(Dispatchers.Main) { settings = settings.copy(tipImage = b.name, spacing = s.spacing); messages.tryEmit("Saved “$name”") }
        }
    }

    /** GIMP's "Paste as new brush / pattern": the selection (or layer) becomes a resource. */
    fun selectionToResource(brush: Boolean) {
        viewModelScope.launch {
            val (bmp, _) = engine.copyRegion() ?: run { messages.tryEmit("Nothing to use"); return@launch }
            val name = withContext(Dispatchers.IO) {
                if (brush) {
                    val existing = resources.brushes.value.mapTo(HashSet()) { it.name }
                    var n = resources.brushes.value.size + 1
                    while ("Brush $n" in existing) n++
                    val nm = "Brush $n"
                    // Dark, opaque pixels paint (like GIMP brushes made from images).
                    val w = bmp.width; val h = bmp.height
                    val px = IntArray(w * h); bmp.getPixels(px, 0, w, 0, 0, w, h)
                    bmp.recycle()
                    val mask = ByteArray(w * h) { i -> val c = px[i]; val l = (Color.red(c) * 30 + Color.green(c) * 59 + Color.blue(c) * 11) / 100; ((255 - l) * Color.alpha(c) / 255).toByte() }
                    val b = resources.saveBrush(nm, mask, w, h)
                    withContext(Dispatchers.Main) { settings = settings.copy(tipImage = b.name, spacing = b.spacing) }
                    nm
                } else {
                    val existing = resources.patterns.value.mapTo(HashSet()) { it.name }
                    var n = resources.patterns.value.size + 1
                    while ("Pattern $n" in existing) n++
                    val nm = "Pattern $n"
                    val p = resources.savePattern(nm, bmp)
                    withContext(Dispatchers.Main) { pattern = p; fillWithPattern = true }
                    nm
                }
            }
            messages.tryEmit("Created $name")
        }
    }

    fun saveGradientAsync(g: io.github.nielstron.brushkin.engine.GradientRes, replace: io.github.nielstron.brushkin.engine.GradientRes?) {
        viewModelScope.launch(Dispatchers.IO) {
            val saved = resources.saveGradient(g, replace)
            withContext(Dispatchers.Main) { gradient = saved }
        }
    }

    fun savePaletteAsync(p: io.github.nielstron.brushkin.engine.PaletteRes, replace: io.github.nielstron.brushkin.engine.PaletteRes?) {
        viewModelScope.launch(Dispatchers.IO) {
            val saved = resources.savePalette(p, replace)
            withContext(Dispatchers.Main) { palette = saved }
        }
    }

    fun deleteResourceAsync(file: String?) {
        if (file == null) return
        viewModelScope.launch(Dispatchers.IO) { resources.delete(file) }
    }

    /** Settings for the current paint tool (Erase chip maps a brush to the eraser). */
    val strokeTool: Tool get() = if (eraseToggle && tool.paint != null && tool.paint?.isEffect != true && tool != Tool.SMUDGE) Tool.ERASER else tool

    /** The engine tool for the current stroke, with the Burn/Sharpen chips applied. */
    val paintTool: PaintTool? get() = when (val t = strokeTool) {
        Tool.DODGE_BURN -> if (altEffect) PaintTool.BURN else PaintTool.DODGE
        Tool.BLUR_SHARPEN -> if (altEffect) PaintTool.SHARPEN else PaintTool.BLUR
        else -> t.paint
    }

    /** Burn instead of Dodge, Sharpen instead of Blur (GIMP's Ctrl toggle). */
    var altEffect by mutableStateOf(false)
    var settingSource by mutableStateOf(false)
    var cloneSource by mutableStateOf<android.graphics.PointF?>(null)
    var cloneOffset: android.graphics.Point? = null

    // Perspective clone: the plane's corners (doc coordinates, clockwise from top-left), whether
    // they're being edited, and the source offset measured in plane coordinates.
    var perspPlane by mutableStateOf<FloatArray?>(null)
    var perspEditing by mutableStateOf(false)
    var perspOffset: android.graphics.PointF? = null

    /** Plane → unit square (×1000) homography. */
    fun planeMatrix(): android.graphics.Matrix? {
        val p = perspPlane ?: return null
        val m = android.graphics.Matrix()
        return if (m.setPolyToPoly(p, 0, floatArrayOf(0f, 0f, 1000f, 0f, 1000f, 1000f, 0f, 1000f), 0, 4)) m else null
    }

    /** Freehand, straight lines and paths share the alignment set by the first clone stroke. */
    fun beginPaintStroke(start: PointF, paint: PaintTool, settings: BrushSettings, brush: Tool = tool) {
        val src = cloneSource
        val offset = when {
            src == null -> null
            brush == Tool.PERSPECTIVE_CLONE -> Point(0, 0) // The map supplies the actual offset.
            paint == PaintTool.CLONE || paint == PaintTool.HEAL ->
                cloneOffset ?: Point((src.x - start.x).toInt(), (src.y - start.y).toInt()).also { cloneOffset = it }
            else -> null
        }
        val map = if (brush == Tool.PERSPECTIVE_CLONE) perspectiveMap(start) else null
        engine.strokeBegin(paint, settings, fg, offset, symmetry(), map)
    }

    /** Destination → source map for a perspective-clone stroke starting at [start]. */
    private fun perspectiveMap(start: PointF): android.graphics.Matrix? {
        val h = planeMatrix() ?: return null
        val src = cloneSource ?: return null
        val off = perspOffset ?: run {
            val a = floatArrayOf(src.x, src.y, start.x, start.y); h.mapPoints(a)
            android.graphics.PointF(a[0] - a[2], a[1] - a[3]).also { perspOffset = it }
        }
        val inv = android.graphics.Matrix(); if (!h.invert(inv)) return null
        return android.graphics.Matrix(h).apply { postTranslate(off.x, off.y); postConcat(inv) }
    }

    var settings: BrushSettings
        get() = brushSettings.value[if (strokeTool.paint != null) strokeTool else lastPaintTool] ?: BrushSettings()
        set(v) {
            val t = if (strokeTool.paint != null) strokeTool else lastPaintTool
            brushSettings.value = brushSettings.value + (t to v)
        }

    // Modifier chips (GIMP's Shift/Ctrl/Alt).
    var lineMode by mutableStateOf(false)
    var lastLineEnd: android.graphics.PointF? = null
    var pickMode by mutableStateOf(false)
    /** Pipette from the color sheet: the next touch on the image picks a color, then the sheet returns. */
    var pipette by mutableStateOf(false)
    var eraseToggle by mutableStateOf(false)
    var fromCenter by mutableStateOf(false)
    /** Width ÷ height that rectangle/ellipse selections and the crop keep; null = free. */
    var aspect by mutableStateOf<Float?>(null)
    /** Keep the current image's own width ÷ height instead of [aspect]; it follows tab switches and resizes. */
    var imageAspect by mutableStateOf(false)
    fun keptAspect(): Float? = if (imageAspect) engine.info.value.let { it.width.toFloat() / it.height } else aspect
    /** Symmetry painting (null: off) around the image center. */
    var symmetryKind by mutableStateOf<io.github.nielstron.brushkin.engine.Symmetry.Kind?>(null)
    var symmetrySegments by mutableStateOf(6)
    fun symmetry() = symmetryKind?.let { k -> val i = engine.info.value; io.github.nielstron.brushkin.engine.Symmetry(k, i.width / 2f, i.height / 2f, symmetrySegments) }
    // View aids (GIMP's View menu): grid, rulers and snapping.
    var showGrid by mutableStateOf(false)
    var gridSize by mutableStateOf(64f)
    var showRulers by mutableStateOf(false)
    var snapGrid by mutableStateOf(false)
    var snapGuides by mutableStateOf(true)
    var snapCanvasEdges by mutableStateOf(true)
    /** Rounded corners for the rectangle select tool (px). */
    var cornerRadius by mutableStateOf(0f)
    var keepRatio by mutableStateOf(true)
    /** Handle Transform: (source point in the lifted bitmap, current doc point). */
    val handles = ArrayList<Pair<android.graphics.PointF, android.graphics.PointF>>()
    var warpRadius by mutableStateOf(120f)
    var warpStrength by mutableStateOf(0.6f)
    var snapRotation by mutableStateOf(false)

    var selectMode by mutableStateOf(SelectMode.REPLACE)
    var feather by mutableStateOf(0f)
    var antialias by mutableStateOf(true)

    /**
     * The rectangle or ellipse just drawn, still editable (like GIMP): its handles resize it until
     * another edit, a tool switch or a new shape. Each change replaces that one undo step.
     */
    class LiveShape(val rect: android.graphics.RectF, val ellipse: Boolean, val mode: SelectMode, val antialias: Boolean,
        val feather: Float, val radius: Float, val engine: io.github.nielstron.brushkin.engine.Engine, val version: Long)
    var liveShape by mutableStateOf<LiveShape?>(null)
        private set
    /** The live shape's rectangle while a handle is being dragged (doc coordinates), for the × to follow. */
    var liveShapeDrag by mutableStateOf<android.graphics.RectF?>(null)

    /** The live shape, if it is still the latest edit of the current image with its own tool. */
    fun currentLiveShape(): LiveShape? = liveShape?.takeIf {
        it.engine === engine && it.version == engine.info.value.version && engine.floating == null &&
            tool == (if (it.ellipse) Tool.ELLIPSE_SELECT else Tool.RECT_SELECT)
    }

    fun shapePath(r: android.graphics.RectF, ellipse: Boolean, radius: Float = cornerRadius): android.graphics.Path {
        val rad = minOf(radius, r.width() / 2, r.height() / 2)
        return android.graphics.Path().apply {
            when {
                ellipse -> addOval(r, android.graphics.Path.Direction.CW)
                rad > 0.5f -> addRoundRect(r, rad, rad, android.graphics.Path.Direction.CW)
                else -> addRect(r, android.graphics.Path.Direction.CW)
            }
        }
    }

    private fun shapeName(ellipse: Boolean) = if (ellipse) "Ellipse Select" else "Rectangle Select"

    /** Selects a drawn rectangle or ellipse and keeps it editable. */
    fun selectShape(r: android.graphics.RectF, ellipse: Boolean) {
        val e = engine
        val shape = LiveShape(android.graphics.RectF(r), ellipse, selectMode, antialias, feather, cornerRadius, e, -1)
        viewModelScope.launch {
            e.select(shapePath(r, ellipse), shape.mode, shape.antialias, shape.feather, shapeName(ellipse)).join()
            liveShape = LiveShape(shape.rect, ellipse, shape.mode, shape.antialias, shape.feather, shape.radius, e, e.info.value.version)
            canvas?.view?.invalidate()
        }
    }

    /** Resizes or moves the live shape: its selection step is redone with the new rectangle. */
    fun editLiveShape(r: android.graphics.RectF) {
        val live = currentLiveShape() ?: return
        val e = live.engine
        viewModelScope.launch {
            e.undo().join()
            e.select(shapePath(r, live.ellipse, live.radius), live.mode, live.antialias, live.feather, shapeName(live.ellipse)).join()
            liveShape = LiveShape(android.graphics.RectF(r), live.ellipse, live.mode, live.antialias, live.feather, live.radius, e, e.info.value.version)
            liveShapeDrag = null
            canvas?.view?.invalidate()
        }
    }

    fun deselect() {
        liveShape = null; liveShapeDrag = null
        engine.selectNone()
        objectNew()
        canvas?.view?.invalidate()
    }
    var threshold by mutableStateOf(15f)
    var sampleMerged by mutableStateOf(false)
    var fillWholeSelection by mutableStateOf(false)
    var gradientShape by mutableStateOf(GradientShape.LINEAR)
    var fgToTransparent by mutableStateOf(false)

    var cropRect by mutableStateOf<android.graphics.RectF?>(null)
    var textStyle by mutableStateOf(TEXT_STYLES[0].second)
    /** Where the Text tool was tapped (doc coordinates). */
    var textAt: android.graphics.PointF? = null

    /** On-canvas text being typed: the layer it edits (null = new) and its current spec. */
    class TextEdit(val layerId: Long?, val spec: io.github.nielstron.brushkin.engine.TextSpec)
    var textEdit by mutableStateOf<TextEdit?>(null)
    /** The last text's options (justify, spacing, kerning, unit…), which new text starts with. */
    private var textOptions: io.github.nielstron.brushkin.engine.TextSpec? = null

    /** Text tool tap: edit the text layer under the finger, or start new text there. */
    fun textToolTap(x: Float, y: Float) {
        if (textEdit != null) { finishText(); return }
        val hit = engine.stack.all.lastOrNull { l -> l.visible && l.text?.let { textHit(it, x, y) } == true }
        if (hit != null) { editTextLayer(hit.id); return }
        val st = textStyle
        val preset = TEXT_STYLES.firstOrNull { it.second == st }?.first
        val size = 120f
        val spec = io.github.nielstron.brushkin.engine.TextSpec(
            "", size,
            when (preset) { "Title" -> "serif"; "hello" -> "cursive"; else -> "sans-serif" },
            bold = preset == "Title" || preset == "hello", color = fg,
        ).let { s -> textOptions?.let { s.withOptionsOf(it) } ?: s }
        // The tap marks the first line's baseline-ish top-left, like GIMP.
        val pad = size * 0.15f
        textEdit = TextEdit(null, spec.withMatrix(android.graphics.Matrix().apply { setTranslate(x - pad, y - pad) }))
    }

    /**
     * Meme tool tap: edit the text layer under the finger, else start meme text where tapped
     * (like the Text tool): white capitals in Anton with a black outline, lines centered.
     */
    fun memeTap(x: Float, y: Float) {
        if (textEdit != null) { finishText(); return }
        val hit = engine.stack.all.lastOrNull { l -> l.visible && l.text?.let { textHit(it, x, y) } == true }
        if (hit != null) { editTextLayer(hit.id); return }
        val i = engine.info.value
        val size = minOf(i.width / 9f, i.height / 7f).coerceAtLeast(24f)
        val pad = size * 0.15f
        val spec = io.github.nielstron.brushkin.engine.TextSpec(
            "", size, io.github.nielstron.brushkin.engine.TextSpec.MEME_FONT, color = android.graphics.Color.WHITE,
            outline = true, outlineColor = android.graphics.Color.BLACK, justify = io.github.nielstron.brushkin.engine.Justify.CENTER,
        )
        textEdit = TextEdit(null, spec.withMatrix(android.graphics.Matrix().apply { setTranslate(x - pad, y - pad) }))
    }

    fun editTextLayer(id: Long) {
        val l = engine.stack.find(id) ?: return
        val spec = l.text ?: return
        engine.setActive(id)
        engine.hiddenLayerId = id
        textEdit = TextEdit(id, spec)
    }

    private fun textHit(t: io.github.nielstron.brushkin.engine.TextSpec, x: Float, y: Float): Boolean {
        if (t.path != null) return false
        val box = t.renderBox()
        val bw = box.width.toFloat(); val bh = box.height.toFloat()
        box.recycle()
        val inv = android.graphics.Matrix(); t.matrix().invert(inv)
        val p = floatArrayOf(x, y); inv.mapPoints(p)
        return p[0] in 0f..bw && p[1] in 0f..bh
    }

    fun updateTextEdit(spec: io.github.nielstron.brushkin.engine.TextSpec) { textEdit = textEdit?.let { TextEdit(it.layerId, spec) } }

    /** Commit the on-canvas text as an editable text layer. */
    fun finishText(cancel: Boolean = false) {
        val te = textEdit ?: return
        textEdit = null
        engine.hiddenLayerId = -1
        if (cancel) return
        val spec = te.spec
        if (spec.family != io.github.nielstron.brushkin.engine.TextSpec.MEME_FONT) textOptions = spec
        when {
            te.layerId != null && spec.text.isBlank() -> engine.deleteLayer(te.layerId)
            te.layerId != null -> engine.updateTextLayer(te.layerId, spec)
            spec.text.isNotBlank() -> engine.addTextLayer(spec)
        }
    }
    val path = PathEdit()
    /** Bumped when [path] changes so Compose and the canvas redraw. */
    var pathVersion by mutableStateOf(0)

    // Intelligent Scissors: anchors and the edge-following segment after each one (null while computing).
    val scissorsAnchors = ArrayList<android.graphics.PointF>()
    val scissorsSegs = ArrayList<FloatArray?>()
    var scissorsVersion by mutableStateOf(0)
    /** Foreground select: width of the band around the rough outline that gets refined (px). */

    fun scissorsTap(p: android.graphics.PointF, closeRadius: Float) {
        val first = scissorsAnchors.firstOrNull()
        if (first != null && scissorsAnchors.size >= 3 && kotlin.math.hypot(p.x - first.x, p.y - first.y) < closeRadius) { scissorsClose(); return }
        scissorsAnchors.add(p)
        if (scissorsAnchors.size >= 2) addScissorsSeg(scissorsAnchors[scissorsAnchors.size - 2], p)
        scissorsVersion++
    }

    private fun addScissorsSeg(a: android.graphics.PointF, b: android.graphics.PointF) {
        val idx = scissorsSegs.size
        scissorsSegs.add(null)
        val token = ++scissorsSegSeq
        scissorsSegTokens.add(token)
        viewModelScope.launch {
            val seg = engine.scissorsSegment(a.x, a.y, b.x, b.y)
            if (idx < scissorsSegTokens.size && scissorsSegTokens[idx] == token && idx < scissorsSegs.size) {
                scissorsSegs[idx] = seg; scissorsVersion++
            }
        }
    }
    private var scissorsSegSeq = 0
    private val scissorsSegTokens = ArrayList<Int>()

    fun scissorsUndo() {
        if (scissorsAnchors.isEmpty()) return
        scissorsAnchors.removeAt(scissorsAnchors.size - 1)
        if (scissorsSegs.size > maxOf(0, scissorsAnchors.size - 1)) {
            scissorsSegs.removeAt(scissorsSegs.size - 1)
            if (scissorsSegTokens.size > scissorsSegs.size) scissorsSegTokens.removeAt(scissorsSegTokens.size - 1)
        }
        scissorsVersion++
    }

    fun scissorsClear() { scissorsAnchors.clear(); scissorsSegs.clear(); scissorsSegTokens.clear(); scissorsSegSeq++; scissorsVersion++ }

    fun scissorsClose() {
        if (scissorsAnchors.size < 3) { messages.tryEmit("Add at least three points"); return }
        val anchors = scissorsAnchors.toList()
        val segs = scissorsSegs.toList()
        val mode = selectMode; val aa = antialias; val f = feather
        scissorsClear()
        viewModelScope.launch {
            val closing = engine.scissorsSegment(anchors.last().x, anchors.last().y, anchors[0].x, anchors[0].y)
            val path = android.graphics.Path()
            path.moveTo(anchors[0].x, anchors[0].y)
            for ((i, seg) in (segs + listOf(closing)).withIndex()) {
                val s = seg ?: engine.scissorsSegment(anchors[i].x, anchors[i].y, anchors[(i + 1) % anchors.size].x, anchors[(i + 1) % anchors.size].y)
                var k = 0
                while (k < s.size) { path.lineTo(s[k], s[k + 1]); k += 2 }
            }
            path.close()
            engine.select(path, mode, aa, f, "Intelligent Scissors")
        }
    }

    fun pathToSelection() {
        if (path.anchors.size < 3) { messages.tryEmit("Add at least three points"); return }
        val p = PathEdit().also { it.anchors.addAll(path.anchors); it.closed = true }.toPath()
        engine.select(p, selectMode, antialias, feather, "Path to Selection")
    }

    fun strokePath() {
        // Queued on the engine before returning: later edits, tab switches or strokes must come after it.
        val pts = path.sample()
        if (pts.size < 2) { messages.tryEmit("Add at least two points"); return }
        val brush = lastPaintTool
        val s = brushSettings.value[brush] ?: BrushSettings()
        val first = pts.first()
        beginPaintStroke(PointF(first.x, first.y), brush.paint ?: PaintTool.BRUSH,
            s.copy(smoothing = 0f, pressureSize = false, pressureOpacity = false), brush)
        pts.chunked(256).forEach { engine.strokeAdd(it) }
        engine.strokeEnd()
    }

    /** The canvas on screen, while there is one (its zoom and position are kept per tab). */
    var canvas: CanvasHolder? = null

    val tabs = DocumentTabs(engine, app.filesDir, if (liveTour == null) documentPrefs else null, viewModelScope, object : DocumentTabs.Host {
        override fun canSwitch() = importStatus == null && exportStatus == null && mlBusy == null && modelProgress == null && engine.busy.value == null
        override fun status(label: String?) { importStatus = label }
        override fun message(text: String) { messages.tryEmit(text) }
        override fun leaving(tab: DocumentTab?) {
            if (dialog?.startsWith("filter:") == true || dialog == "depth-of-field") {
                dialog = null; dofOpen = false; dofFocus = null; filterPicking = null; filterPoint = null
                engine.filterCancel()
            }
            placingFromHand = false
            finishText()
            placePending()
            // Like switching tools: an unapplied transform is discarded.
            if (engine.floating?.isTransform == true) engine.cancelFloating()
            tab?.edit = TabEdit(cloneSource, cloneOffset, perspPlane, perspOffset, path.anchors.toList(), path.closed,
                canvas?.view?.saveView(), lastLineEnd)
        }
        override fun arrived(tab: DocumentTab) {
            suspendedView = null
            val e = tab.edit
            lastLineEnd = e?.lastLineEnd
            cloneSource = e?.cloneSource; cloneOffset = e?.cloneOffset
            perspPlane = e?.perspPlane; perspOffset = e?.perspOffset; perspEditing = false
            path.anchors.clear(); e?.pathAnchors?.let { path.anchors.addAll(it) }
            path.closed = e?.pathClosed ?: false
            pathVersion++
            cropRect = null; textAt = null; depthMap = null
            handles.clear(); objectNew(); scissorsClear()
            // A suspended transform should only lift this document when editing resumes.
            needsToolSetup = true
            if (tool != Tool.NAVIGATE) selectTool(tool)
            canvas?.view?.restoreView(e?.view)
        }
    })

    private val effectSkipped: (String) -> Unit = { messages.tryEmit(it) }

    init {
        engine.onMessage = { messages.tryEmit(it) }
        if (liveTour != null) {
            fg = 0xFFE47845.toInt()
            settings = settings.copy(size = 36f, hardness = 0.85f, pressureSize = false, pressureOpacity = false)
            viewModelScope.launch {
                engine.openStack(practiceLandscape(), "Tour practice").join()
                startupLoading = false
            }
        } else {
            runCatching {
                io.github.nielstron.brushkin.engine.TextSpec.bundledFonts = mapOf(
                    io.github.nielstron.brushkin.engine.TextSpec.MEME_FONT to android.graphics.Typeface.createFromAsset(app.assets, "fonts/Anton-Regular.ttf"))
            }
            tabs.historyDir = java.io.File(app.noBackupFilesDir, "history")
            io.github.nielstron.brushkin.engine.Effects.factory = ::buildEffect
            io.github.nielstron.brushkin.engine.Effects.onSkipped = effectSkipped
            viewModelScope.launch(Dispatchers.IO) { resources.load() }
            // Posted, not immediate: the clipboard property is declared further down.
            viewModelScope.launch(Dispatchers.Main) { clipboardManager.addPrimaryClipChangedListener(clipListener) }
            engine.newDocument(1600, 2400, Color.WHITE)
            // Autosave a few seconds after edits settle, so a crash or a killed process loses little.
            viewModelScope.launch {
                @OptIn(kotlinx.coroutines.FlowPreview::class)
                engine.info.map { it.version }.distinctUntilChanged().drop(1).debounce(AUTOSAVE_DELAY_MS).collect { autosave() }
            }
        }
    }

    // ------------------------------------------------------------ on-device models

    private val models = io.github.nielstron.brushkin.ml.ModelStore(app)
    private val objects = io.github.nielstron.brushkin.ml.ObjectSelectClient(models)
    private val images = io.github.nielstron.brushkin.ml.ImageModels(models)
    var mlBusy by mutableStateOf<String?>(null)
    private var mlJob: kotlinx.coroutines.Job? = null
    private var downloadJob: kotlinx.coroutines.Job? = null

    /** Cancels whatever long operation is running (model, download or engine work). */
    fun cancelWork() { mlJob?.cancel(); engine.cancelBusy() }

    fun cancelDownload() { downloadJob?.cancel(); downloadJob = null; modelProgress = null; modelRequest = null }

    /** A tool waiting for its model to be downloaded (after the user agreed). */
    class ModelRequest(val title: String, val text: String, val files: List<io.github.nielstron.brushkin.ml.ModelFile>, val then: () -> Unit)
    var modelRequest by mutableStateOf<ModelRequest?>(null)
    var modelProgress by mutableStateOf<Float?>(null)
    fun modelDownloadMb(r: ModelRequest) = ((models.missingBytes(r.files) + 999_999) / 1_000_000).toInt()

    /** Runs [then] right away when the models are there, else asks to download them first. */
    private fun withModels(title: String, text: String, files: List<io.github.nielstron.brushkin.ml.ModelFile>, then: () -> Unit) {
        if (mlBusy != null || modelProgress != null) return
        if (models.ready(files)) { then(); return }
        modelRequest = ModelRequest(title, text, files, then)
        dialog = "model-download"
    }

    /** Downloads the requested models, then runs what was waiting for them. */
    fun downloadModel() {
        val r = modelRequest ?: return
        if (modelProgress != null) return
        modelProgress = 0f
        downloadJob = viewModelScope.launch {
            try {
                models.download(r.files) { p -> viewModelScope.launch(Dispatchers.Main) { if (modelProgress != null) modelProgress = p } }
                modelProgress = null; modelRequest = null
                r.then()
            } catch (t: Throwable) {
                modelProgress = null
                if (t is kotlinx.coroutines.CancellationException) return@launch
                messages.tryEmit(t.message ?: "Couldn't download the model. Check your connection and try again.")
            }
        }
    }

    private fun mlError(what: String, t: Throwable) {
        if (t is kotlinx.coroutines.CancellationException) throw t
        android.util.Log.w("Brushkin", "$what failed", t)
        messages.tryEmit(if (t is io.github.nielstron.brushkin.ml.ModelUnavailable) t.message ?: "$what isn't available" else "$what failed: ${t.message ?: t.javaClass.simpleName}")
    }

    /** What the AI tools look at: the whole visible image, or just the active layer. */
    var aiWholeImage by mutableStateOf(false)
        private set

    private suspend fun aiSource(): android.graphics.Bitmap = if (aiWholeImage) engine.flattened(Color.WHITE) else engine.layerImage(Color.WHITE)

    /** Looks at the other source, again for what's in progress: the object being picked or the depth map. */
    fun changeAiTarget(whole: Boolean) {
        if (whole == aiWholeImage || mlBusy != null) return
        aiWholeImage = whole
        objLogits = null; objCachedBitmap = null; objCachedVersion = -1L
        if (dofOpen) estimateDepth()
        else if (objSession != 0L) { objLayer = engine.stack.activeId; runObjectSelect() }
    }

    // Object selection: taps on the object (and, to refine, on what isn't part of it).

    private val samText = "Selecting objects uses MobileSAM, an open model (Apache-2.0)."
    /** The taps of the object being selected (document pixels); empty = the next tap starts a new one. */
    val objPoints = mutableStateListOf<io.github.nielstron.brushkin.ml.ObjectSelect.Point>()
    /** Taps mark what isn't part of the object. */
    var objSubtract by mutableStateOf(false)
    /**
     * Object and Remove Object: blur the model's mask slightly before thresholding it, which removes
     * the grid of dots and pinholes it leaves where it's unsure (the Sticker tool always does).
     */
    var objectSmooth by mutableStateOf(true)
    private var objBox: android.graphics.RectF? = null
    private var objLogits: FloatArray? = null
    private var objSession = 0L
    /** The layer the object is being picked on. */
    private var objLayer = 0L
    private var objMode = SelectMode.REPLACE
    private var objCachedBitmap: android.graphics.Bitmap? = null
    private var objCachedVersion = -1L
    private var objCachedFullW = 0
    private var objCachedFullH = 0
    /** Sticker tool: the loop drawn around the object (doc px, x/y pairs); the cutout stays within it. */
    private var objLoop: FloatArray? = null
    /** How far the cutout may reach beyond the loop: a finger's loop cuts corners. */
    private val loopMargin get() = 0.03f * maxOf(engine.info.value.width, engine.info.value.height)

    /** Starts over: the next tap selects a new object. */
    fun objectNew() {
        objPoints.clear(); objBox = null; objLogits = null; objSession = 0; objSubtract = false; objLoop = null
        objCachedBitmap = null; objCachedVersion = -1L
    }

    private fun objectStart() { objectNew(); objSession = System.nanoTime(); objMode = objectMode; objLayer = engine.stack.activeId }

    /** The Object, Remove Object and Sticker tools replace the selection; only Object combines with it. */
    private val objectMode get() = if (tool == Tool.OBJECT_SELECT) selectMode else SelectMode.REPLACE

    /** A tap with the Object tool: a new object, or (while refining one) a point added to it or taken away. */
    fun objectTap(x: Float, y: Float) = withModels("Download object selection?", samText, objects.files) {
        // Another layer is another picture: its object is a new one.
        if (objSession == 0L || (!aiWholeImage && objLayer != engine.stack.activeId)) objectStart()
        val positive = !objSubtract || objPoints.isEmpty()
        // Adding something outside the loop: the loop no longer bounds the object.
        objLoop?.let { if (positive && !io.github.nielstron.brushkin.ml.LassoPrompt.near(it, x, y, loopMargin)) objLoop = null }
        objPoints.add(io.github.nielstron.brushkin.ml.ObjectSelect.Point(x, y, positive))
        runObjectSelect()
    }

    /** Sticker tool: picks the object inside [loop] (doc px, x/y pairs, drawn roughly around it). */
    fun objectLoop(loop: FloatArray) = withModels("Download object selection?", samText, objects.files) {
        objectStart()
        val i = engine.info.value
        val (box, points) = io.github.nielstron.brushkin.ml.LassoPrompt.of(loop, i.width, i.height)
        objBox = box; objPoints.addAll(points); objLoop = loop
        runObjectSelect()
    }

    /** Selects the main subject (a box around almost the whole image); taps then refine it. */
    fun selectForeground() = withModels("Download object selection?", samText, objects.files) {
        objectStart()
        val i = engine.info.value
        objBox = android.graphics.RectF(i.width * 0.03f, i.height * 0.03f, i.width * 0.97f, i.height * 0.97f)
        runObjectSelect()
    }

    private fun runObjectSelect() {
        val pts = objPoints.toList(); val box = objBox; val prev = objLogits; val session = objSession; val mode = objMode
        val loop = objLoop; val margin = loopMargin
        // Stickers need clean edges: no speckles, islands or pinholes, nothing outside the loop.
        val sticker = tool == Tool.STICKER
        val smooth = sticker || objectSmooth
        val refining = prev != null
        mlBusy = when { refining -> "Refining"; loop != null || box == null -> "Finding the object"; else -> "Finding the foreground" }
        mlJob = viewModelScope.launch {
            try {
                val curVer = engine.info.value.version
                val cached = objCachedBitmap?.takeIf { refining && curVer == objCachedVersion && objCachedFullW > 0 && objCachedFullH > 0 }
                val small: android.graphics.Bitmap
                val fullW: Int
                val fullH: Int
                if (cached != null) {
                    small = cached; fullW = objCachedFullW; fullH = objCachedFullH
                } else {
                    val full = aiSource()
                    fullW = full.width; fullH = full.height
                    small = withContext(Dispatchers.Default) {
                        // ≤1024 px (the model's input size), dimensions rounded to multiples of 16.
                        val k = minOf(1f, 1024f / maxOf(fullW, fullH))
                        fun r16(v: Float) = ((v / 16f).roundToInt() * 16).coerceAtLeast(16)
                        android.graphics.Bitmap.createScaledBitmap(full, r16(fullW * k), r16(fullH * k), true)
                    }
                    if (small !== full) full.recycle()
                    if (session == objSession) {
                        objCachedBitmap = small; objCachedVersion = engine.info.value.version
                        objCachedFullW = fullW; objCachedFullH = fullH
                    }
                }
                val kx = small.width / fullW.toFloat(); val ky = small.height / fullH.toFloat()
                val sp = pts.map { io.github.nielstron.brushkin.ml.ObjectSelect.Point(it.x * kx, it.y * ky, it.positive) }
                val sb = box?.let { android.graphics.RectF(it.left * kx, it.top * ky, it.right * kx, it.bottom * ky) }
                val r = objects.select(small, sp, sb, prev, smooth = smooth)
                val m = r.mask?.let { raw ->
                    if (!sticker) raw else withContext(Dispatchers.Default) {
                        io.github.nielstron.brushkin.engine.Sticker.tidy(raw.bytes, raw.width, raw.height, loop, kx, ky, margin * kx)
                    }?.let { io.github.nielstron.brushkin.ml.ObjectSelect.Mask(it, raw.width, raw.height) }
                }
                if (session != objSession) return@launch // started over meanwhile
                if (m == null) {
                    if (!refining) {
                        if (!aiWholeImage && engine.info.value.layers.size > 1) messages.tryEmit("Nothing found on this layer. Choose Image to look at all layers.")
                        else messages.tryEmit(when { loop != null -> "Nothing found inside the loop. Try drawing it closer around the object."; box != null -> "No foreground subject found"; else -> "No object found there. Try tapping the middle of it." })
                        objectNew()
                    }
                    else { objPoints.removeAt(objPoints.size - 1); messages.tryEmit("That would leave nothing selected") }
                } else {
                    objLogits = r.logits
                    engine.selectFromMask(m.bytes, m.width, m.height, mode, if (box != null) "Select Foreground" else "Object Select", session)
                }
            } catch (t: Throwable) {
                if (!refining) objectNew() else objPoints.removeLastOrNull()
                if (t !is kotlinx.coroutines.CancellationException) mlError("Object selection", t)
            } finally { mlBusy = null }
        }
    }

    // Sticker tool: the selected object, cut out with an outline (like sticker apps), previewed lifted
    // off the dimmed image, then made into a layer or an image of its own.

    /** Outline width as a fraction of the sticker's longer side (0: none). */
    var stickerOutline by mutableStateOf(0.04f)
    var stickerColor by mutableStateOf(Color.WHITE)
    var stickerShadow by mutableStateOf(false)

    /** The sticker as it would look ([bitmap], reduced), drawn over [rect] (doc px). */
    class StickerPreview(val bitmap: android.graphics.Bitmap, val rect: android.graphics.RectF)
    var stickerPreview by mutableStateOf<StickerPreview?>(null)

    private suspend fun renderSticker(maxSide: Int): Pair<io.github.nielstron.brushkin.engine.Sticker.Rendered, android.graphics.RectF>? {
        val (cut, b) = engine.selectionCutout(maxSide, layerOnly = !aiWholeImage) ?: return null
        val outline = stickerOutline; val color = stickerColor; val shadow = stickerShadow
        val r = withContext(Dispatchers.Default) { io.github.nielstron.brushkin.engine.Sticker.render(cut, outline * maxOf(cut.width, cut.height), color, shadow) }
        cut.recycle()
        // Where it goes on the image: the cutout over the selection, the margin around it.
        val k = b.width() / (r.bitmap.width - 2f * r.pad)
        val left = b.left - r.pad * k; val top = b.top - r.pad * k
        return r to android.graphics.RectF(left, top, left + r.bitmap.width * k, top + r.bitmap.height * k)
    }

    /** Redraws the preview for the current selection and outline (none outside the Sticker tool). */
    suspend fun refreshStickerPreview() {
        val i = engine.info.value
        if (tool != Tool.STICKER || !i.hasSelection || i.floating) { stickerPreview = null; return }
        stickerPreview = renderSticker(STICKER_PREVIEW_SIDE)?.let { (r, rect) -> StickerPreview(r.bitmap, rect) }
    }

    enum class StickerTarget { LAYER, IMAGE, EXPORT }

    /**
     * Makes the sticker: a layer over the object to move and place ([StickerTarget.LAYER]), or a
     * new image of it, to add text or emoji ([StickerTarget.IMAGE]) or to send to a messenger right
     * away ([StickerTarget.EXPORT]).
     */
    fun makeSticker(target: StickerTarget) {
        if (mlBusy != null || !engine.info.value.hasSelection) return
        mlBusy = "Making the sticker"
        mlJob = viewModelScope.launch {
            try {
                val (r, rect) = renderSticker(if (target == StickerTarget.LAYER) 4096 else 2048) ?: return@launch
                val bmp = r.bitmap
                if (target == StickerTarget.LAYER) {
                    objectNew(); engine.selectNone()
                    val k = rect.width() / bmp.width
                    placeFloating(bmp, "Sticker", matrix = android.graphics.Matrix().apply { setScale(k, k); postTranslate(rect.left, rect.top) })
                    return@launch
                }
                // A square image with room above and below (or beside) the sticker for text.
                val side = maxOf(bmp.width, bmp.height)
                val square = android.graphics.Bitmap.createBitmap(side, side, android.graphics.Bitmap.Config.ARGB_8888)
                android.graphics.Canvas(square).drawBitmap(bmp, (side - bmp.width) / 2f, (side - bmp.height) / 2f, null)
                bmp.recycle()
                val layer = io.github.nielstron.brushkin.engine.Layer(name = "Sticker", pixels = io.github.nielstron.brushkin.engine.TiledBitmap.fromBitmap(square))
                square.recycle()
                objectNew()
                tabs.open(io.github.nielstron.brushkin.engine.Stack(side, side, listOf(layer), layer.id), "Sticker").join()
                if (target == StickerTarget.EXPORT) dialog = "export-sticker"
                else messages.tryEmit("Add text or emoji with +, then File › Export as sticker")
            } catch (t: Throwable) {
                if (t is kotlinx.coroutines.CancellationException) throw t
                android.util.Log.w("Brushkin", "Sticker failed", t)
                messages.tryEmit("Couldn't make the sticker: ${t.message ?: t.javaClass.simpleName}")
            } finally { mlBusy = null }
        }
    }

    // Image tools.

    /** Fills the selection from its surroundings (removes the selected object). */
    fun removeObject() {
        if (!engine.info.value.hasSelection) { messages.tryEmit("Select the object first, e.g. with the Object tool"); return }
        withModels("Download object removal?", "Removing objects uses MI-GAN, an open model (MIT).", listOf(io.github.nielstron.brushkin.ml.ImageModels.INPAINT)) {
            objectNew()
            engine.processActive("Remove Object", clipToSelection = false) { src, sel, _ -> images.inpaint(src, sel ?: ByteArray(src.width * src.height) { -1 }) }
            engine.selectNone()
        }
    }

    fun denoise() = withModels("Download denoising?", "Denoising uses NAFNet, an open model (MIT), trained on real camera noise.", listOf(io.github.nielstron.brushkin.ml.ImageModels.DENOISE)) {
        engine.processActive("Denoise") { src, _, p -> images.denoise(src, p) }
    }

    fun deblur() = withModels("Download deblurring?", "Deblurring uses NAFNet, an open model (MIT), trained on camera shake and motion blur.", listOf(io.github.nielstron.brushkin.ml.ImageModels.DEBLUR)) {
        engine.processActive("Deblur") { src, _, p -> images.deblur(src, p) }
    }

    /** Largest result of an upscale (memory: the image is held whole while it's processed). */
    private val maxUpscalePixels = 24_000_000L

    fun upscale(factor: Int) {
        val i = engine.info.value
        if (i.width.toLong() * i.height * factor * factor > maxUpscalePixels) {
            messages.tryEmit("Too large to enlarge ×$factor here (the result would be over 24 megapixels)"); return
        }
        withModels("Download upscaling?", "Upscaling uses PLKSR-Rep, an open model (MIT).", listOf(io.github.nielstron.brushkin.ml.ImageModels.UPSCALE)) {
            engine.upscaleImage(factor, "Upscale ×$factor") { src, p -> images.upscale(src, factor, p) }
        }
    }

    // Depth of field: a depth map of the active layer, then a live-previewed blur around a focus point.

    class DepthMap(val values: FloatArray, val side: Int)
    var depthMap by mutableStateOf<DepthMap?>(null)
    /** Focus point (document pixels) while the depth-of-field panel is open. */
    var dofFocus by mutableStateOf<android.graphics.PointF?>(null)
    var dofOpen by mutableStateOf(false)

    fun depthOfField() = withModels("Download depth estimation?", "Depth of field uses ZipDepth, an open model (MIT), to tell near from far.", listOf(io.github.nielstron.brushkin.ml.ImageModels.DEPTH)) { estimateDepth() }

    private fun estimateDepth() {
        mlBusy = "Estimating depth"
        mlJob = viewModelScope.launch {
            try {
                val src = aiSource()
                val d = try { images.depth(src) } finally { src.recycle() }
                depthMap = DepthMap(d, io.github.nielstron.brushkin.ml.ImageModels.DEPTH_SIDE)
                if (dofOpen) return@launch // Only the map changed; the focus stays.
                val i = engine.info.value
                // Start focused on the nearest thing in the middle of the image.
                dofFocus = android.graphics.PointF(i.width / 2f, i.height / 2f)
                dofOpen = true
                dialog = "depth-of-field"
            } catch (t: Throwable) { if (t !is kotlinx.coroutines.CancellationException) mlError("Depth estimation", t) } finally { mlBusy = null }
        }
    }

    // ------------------------------------------------------------ clipboard (shared with other apps)

    private val clipboardManager by lazy { getApplication<Application>().getSystemService(android.content.ClipboardManager::class.java) }
    /** Whether the system clipboard holds an image we can paste. */
    var clipHasImage by mutableStateOf(false)
    /** Our last copy: the clipboard item, where it was, and the size of the image it came from. */
    private var lastCopy: Triple<android.net.Uri, android.graphics.Rect, android.util.Size>? = null

    fun refreshClipboard() {
        clipHasImage = runCatching {
            val d = clipboardManager.primaryClipDescription ?: return@runCatching false
            (0 until d.mimeTypeCount).any { d.getMimeType(it).startsWith("image/") }
        }.getOrDefault(false)
    }

    /** Copy (or cut) the selection to the system clipboard as a PNG, so other apps can paste it too. */
    fun copy(cut: Boolean = false, merged: Boolean = false) {
        viewModelScope.launch {
            val (bmp, rect, size) = engine.copyRegion(merged) ?: run { messages.tryEmit("Nothing to copy"); return@launch }
            if (cut) engine.clearSelection("Cut")
            try {
                runCatching {
                    val app = getApplication<Application>()
                    val uri = withContext(Dispatchers.IO) {
                        val dir = File(app.cacheDir, "share").apply { mkdirs() }
                        dir.listFiles { f -> f.name.startsWith("clip-") }?.forEach { it.delete() }
                        val f = File(dir, "clip-${System.currentTimeMillis()}.png")
                        f.outputStream().use { bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
                        androidx.core.content.FileProvider.getUriForFile(app, "${app.packageName}.files", f)
                    }
                    clipboardManager.setPrimaryClip(android.content.ClipData.newUri(app.contentResolver, "Brushkin image", uri))
                    lastCopy = Triple(uri, rect, size)
                    clipHasImage = true
                }.onFailure { messages.tryEmit("Couldn't copy: ${it.message}") }
            } finally {
                bmp.recycle()
            }
            // Android 13+ confirms clipboard copies itself.
            if (android.os.Build.VERSION.SDK_INT < 33) messages.tryEmit(if (cut) "Cut" else "Copied")
        }
    }

    private fun clipboardImage(): android.net.Uri? {
        val clip = runCatching { clipboardManager.primaryClip }.getOrNull()
        val uri = clip?.let { c -> (0 until c.itemCount).firstNotNullOfOrNull { c.getItemAt(it).uri } }
        if (uri == null) messages.tryEmit("The clipboard has no image")
        return uri
    }

    private fun openClipboardBytes(uri: android.net.Uri): ByteArray {
        val app = getApplication<Application>()
        if (uri.scheme.equals("file", ignoreCase = true)) {
            val path = uri.path ?: throw java.io.FileNotFoundException(uri.toString())
            val canonical = runCatching { File(path).canonicalPath }.getOrNull() ?: throw SecurityException("Invalid file URI")
            val dataDir = runCatching { File(app.applicationInfo.dataDir).canonicalPath }.getOrDefault(app.applicationInfo.dataDir)
            if (canonical == dataDir || canonical.startsWith("$dataDir${File.separator}")) {
                throw SecurityException("Cannot access internal app files")
            }
        }
        val resolver = app.contentResolver
        // Virtual clipboard items can expose pixels only via a typed image stream.
        val stream = try {
            resolver.openInputStream(uri) ?: throw java.io.FileNotFoundException(uri.toString())
        } catch (e: java.io.FileNotFoundException) {
            if (uri.scheme != android.content.ContentResolver.SCHEME_CONTENT) throw e
            resolver.openTypedAssetFileDescriptor(uri, "image/*", null)?.createInputStream() ?: throw e
        }
        return stream.use { it.readBytes() }
    }

    /** Opens the image on the system clipboard as a document of its own. */
    fun pasteAsNewTab() {
        if (importStatus != null) return
        val uri = clipboardImage() ?: return
        importStatus = "Opening image"
        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    io.github.nielstron.brushkin.export.ImageImport.open(openClipboardBytes(uri), "Pasted image")
                }
                if (result.originalWidth != result.stack.width || result.originalHeight != result.stack.height)
                    messages.tryEmit("Scaled from ${result.originalWidth}×${result.originalHeight} to ${result.stack.width}×${result.stack.height} to fit in memory")
                result.note?.let { messages.tryEmit(it) }
                tabs.open(result.stack, "Pasted image.png").join()
                if (result.metadataWarning) imageIssue = ImageIssue.metadata("clipboard image", uri)
            } catch (t: Exception) {
                if (t is kotlinx.coroutines.CancellationException) throw t
                imageIssue = ImageIssue.failed("clipboard image", uri, t, "paste")
            } catch (t: OutOfMemoryError) {
                imageIssue = ImageIssue.failed("clipboard image", uri, t, "paste")
            } finally {
                importStatus = null
            }
        }
    }

    /** Paste an image from the system clipboard as a new layer (ours go back in place in an image of the same size). */
    fun paste() {
        if (importStatus != null) return
        val uri = clipboardImage() ?: return
        importStatus = "Pasting image"
        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    io.github.nielstron.brushkin.export.ImageImport.firstFrame(openClipboardBytes(uri))
                }
                // Back in place in an image the size of the one it was copied from (usually that one);
                // in any other image that place means nothing, so it's centered, as inserts are.
                val own = lastCopy?.takeIf { it.first == uri }
                placeFloating(result.bitmap, "Pasted Layer", own?.second?.let { android.graphics.Point(it.left, it.top) }, atSize = own?.third)
                if (result.metadataWarning) imageIssue = ImageIssue.metadata("clipboard image", uri)
            } catch (t: Exception) {
                if (t is kotlinx.coroutines.CancellationException) throw t
                imageIssue = ImageIssue.failed("clipboard image", uri, t, "paste")
            } catch (t: OutOfMemoryError) {
                imageIssue = ImageIssue.failed("clipboard image", uri, t, "paste")
            } finally {
                importStatus = null
            }
        }
    }

    fun restoreAtStartup() = viewModelScope.launch {
        try {
            tabs.restore()
            if (needsToolSetup && tool != Tool.NAVIGATE) selectTool(tool)
        } finally {
            startupLoading = false
            if (offerAfterRestore) {
                offerAfterRestore = false
                offerFirstUseTour()
            }
        }
    }

    fun ensureRestored() { if (!tabs.isResident) restoreAtStartup() }

    suspend fun autosave() { if (!startupLoading) tabs.autosave() }
    /** Swiping the app away clears this ViewModel while the save is still running, so it runs outside it. */
    private val outliving = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Default)
    private var backgroundSave: kotlinx.coroutines.Job? = null
    /** Android may end the app once it's off screen. */
    fun saveForBackground() {
        if (startupLoading) return
        val prev = backgroundSave
        backgroundSave = outliving.launch {
            prev?.join()
            tabs.autosave()
        }
    }

    // Favorite tools (shown in the toolbar strip and first in the tool list) and how often each tool
    // is picked (the tool list shows the most used ones per section first). Both persist.
    val recentCommands = RecentCommands(if (liveTour == null) app.getSharedPreferences("brushkin-recent-commands", 0) else null)

    val favorites = mutableStateListOf<Tool>().apply {
        addAll(toolPrefs?.getString("favorites", "").orEmpty().split(',').mapNotNull { n -> Tool.entries.firstOrNull { it.name == n } })
    }
    private val toolUses = mutableStateMapOf<Tool, Int>().apply {
        for (e in toolPrefs?.getString("uses", "").orEmpty().split(',')) {
            val (n, c) = e.split(':').takeIf { it.size == 2 } ?: continue
            Tool.entries.firstOrNull { it.name == n }?.let { put(it, c.toIntOrNull() ?: 0) }
        }
    }
    fun toolUses(t: Tool) = toolUses[t] ?: 0

    fun toggleFavorite(t: Tool) {
        if (!favorites.remove(t)) favorites.add(t)
        toolPrefs?.edit { putString("favorites", favorites.joinToString(",") { it.name }) }
    }

    /** Moves favorite [t] one place left (-1) or right (+1) in the toolbar. */
    fun moveFavorite(t: Tool, delta: Int) {
        val i = favorites.indexOf(t); val j = i + delta
        if (i < 0 || j !in favorites.indices) return
        favorites.add(j, favorites.removeAt(i))
        toolPrefs?.edit { putString("favorites", favorites.joinToString(",") { it.name }) }
    }

    /** While set, a touch on the canvas picks the color under it for an open filter panel. */
    var filterPicking by mutableStateOf<((Int) -> Unit)?>(null)
    /** A filter panel is placing a point: receives image coordinates as the finger moves. */
    var filterPoint by mutableStateOf<((Float, Float) -> Unit)?>(null)

    /** Picks [t] from the tool list: a tool becomes current, an action runs. */
    @JvmOverloads
    fun pickTool(t: Tool, slot: Int = activeToolSlot) {
        toolUses[t] = toolUses(t) + 1
        toolPrefs?.edit { putString("uses", toolUses.entries.joinToString(",") { "${it.key.name}:${it.value}" }) }
        when (t) {
            Tool.DEPTH_BLUR -> depthOfField()
            Tool.UPSCALE -> dialog = "upscale"
            Tool.DENOISE -> denoise()
            Tool.DEBLUR -> deblur()
            else -> if (t.filter != null) dialog = "filter:${t.filter}" else useTool(t, slot)
        }
    }

    /** Transform tools act on the whole image instead of the active layer. */
    var transformWhole by mutableStateOf(false)
    /** Crop only the active layer (its boundary) instead of the image. */
    var cropLayer by mutableStateOf(false)

    /** Switches transforms between layer and whole image, re-lifting what's being transformed. */
    fun changeTransformTarget(whole: Boolean) {
        if (whole == transformWhole) return
        transformWhole = whole
        if (tool.liftsLayer && tool != Tool.WARP && tool != Tool.CAGE) {
            placePending()
            if (engine.floating?.isTransform == true) engine.cancelFloating()
            handles.clear()
            if (tool.confirmTransform) engine.liftActive(whole)
        }
    }

    fun openToolPicker(slot: Int = activeToolSlot) {
        toolPickerSlot = slot
        sheet = Sheet.TOOLS
    }

    fun activateToolSlot(slot: Int) = useTool(slots[slot], slot)

    fun selectTool(t: Tool) = useTool(t, activeToolSlot)

    private fun useTool(t: Tool, slot: Int) {
        // Choosing another tool places an inserted image, sticker or text still waiting for Place.
        if (t != tool) placePending()
        placingFromHand = false
        if (t == Tool.NAVIGATE) {
            finishText()
        } else if (needsToolSetup || t != editingTool || (t.confirmTransform && engine.floating == null)) {
            prepareEditingTool(t)
            needsToolSetup = false
        }
        if (slots[slot] != t || activeToolSlot != slot) {
            slots[slot] = t
            activeToolSlot = slot
            toolPrefs?.edit {
                putString("dock-tool-$slot", t.name)
                putInt("active-dock-slot", slot)
            }
        }
    }

    private fun prepareEditingTool(t: Tool) {
        // Leaving a transform tool discards an unapplied transform (like GIMP).
        if (editingTool.liftsLayer && t != editingTool && engine.floating?.isTransform == true) engine.cancelFloating()
        if (t != editingTool) { altEffect = false; objectNew(); liveShape = null; liveShapeDrag = null }
        editingTool = t
        if (t.paint != null) lastPaintTool = t
        // Scale and Rotate show handles right away; Move lifts on touch.
        if (t.confirmTransform) {
            handles.clear()
            if (t == Tool.WARP || t == Tool.CAGE) engine.meshBegin(cage = t == Tool.CAGE) else engine.liftActive(transformWhole)
        }
        if (t != Tool.CROP) cropRect = null
        if (t != Tool.SCISSORS) scissorsClear()
        // Compile the object selection model in the background so the first tap is quick.
        if (t.picksObjects) viewModelScope.launch { objects.prewarm() }
        if (t != Tool.TEXT && t != Tool.MEME) finishText()
        settingSource = (t == Tool.CLONE || t == Tool.HEAL || t == Tool.PERSPECTIVE_CLONE) && cloneSource == null
        if (t == Tool.PERSPECTIVE_CLONE && perspPlane == null) {
            // Start with a plane inset from the image corners; the user drags it onto a surface.
            val i = engine.info.value; val w = i.width.toFloat(); val h = i.height.toFloat()
            perspPlane = floatArrayOf(w * 0.25f, h * 0.3f, w * 0.75f, h * 0.3f, w * 0.9f, h * 0.7f, w * 0.1f, h * 0.7f)
            perspEditing = true
        }
    }

    /**
     * Places an inserted object that hasn't been placed yet, as Place does. A layer lifted by a
     * transform tool (it has a target layer, or is the whole image) is left to that tool.
     */
    private fun placePending() {
        val f = engine.floating ?: return
        if (f.targetLayerId != null || f.wholeImage) return
        engine.commitFloating(android.graphics.Matrix(f.matrix), tool.label)
    }

    /**
     * Makes [id] the active layer. Like GIMP, a transform tool follows the change: a lifted layer's
     * pending transform is applied to that layer (an untouched lift is just put back), then Scale,
     * Rotate, Warp, … show their handles on the new layer. Move picks the new layer on the next drag.
     */
    fun selectLayer(id: Long) {
        if (id == engine.stack.activeId) return
        val f = engine.floating
        val lifted = f != null && f.targetLayerId != null
        if (lifted) {
            if (f!!.deformed || f.matrix != f.initial) engine.commitFloating(android.graphics.Matrix(f.matrix), tool.label)
            else engine.cancelFloating()
        }
        engine.setActive(id)
        if (lifted && tool.confirmTransform && !transformWhole) {
            handles.clear()
            if (tool == Tool.WARP || tool == Tool.CAGE) engine.meshBegin(cage = tool == Tool.CAGE) else engine.liftActive()
        }
    }

    /** Inserting starts an interactive placement, including when opened from the hand tool. */
    fun placeFloating(bitmap: android.graphics.Bitmap, name: String, at: android.graphics.Point? = null, matrix: android.graphics.Matrix? = null, atSize: android.util.Size? = null) {
        placingFromHand = tool == Tool.NAVIGATE
        engine.placeFloating(bitmap, name, at, matrix = matrix, atSize = atSize)
    }

    fun pickColor(c: Int) {
        fg = c
        pushRecent(c)
    }

    fun pushRecent(c: Int) {
        recentColors.remove(c)
        recentColors.add(0, c)
        while (recentColors.size > 16) recentColors.removeAt(recentColors.size - 1)
    }

    fun swapColors() { val t = fg; fg = bg; bg = t }

    private val clipListener = android.content.ClipboardManager.OnPrimaryClipChangedListener { refreshClipboard() }

    override fun onCleared() {
        if (io.github.nielstron.brushkin.engine.Effects.onSkipped === effectSkipped) {
            io.github.nielstron.brushkin.engine.Effects.onSkipped = null
        }
        objCachedBitmap = null
        runCatching { clipboardManager.removePrimaryClipChangedListener(clipListener) }
        practiceStore.clear()
        objects.close(); images.close()
        val save = backgroundSave
        outliving.launch { save?.join(); engine.shutdown(); outliving.cancel() }
    }
}
