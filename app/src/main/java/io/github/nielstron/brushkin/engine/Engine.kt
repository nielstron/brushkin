package io.github.nielstron.brushkin.engine

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors
import kotlin.math.hypot
import kotlin.math.roundToInt

data class LayerInfo(
    val id: Long, val name: String, val visible: Boolean, val opacity: Float, val mode: LayerMode,
    val lockAlpha: Boolean, val thumb: Bitmap?,
    val hasMask: Boolean = false, val maskEnabled: Boolean = true, val editMask: Boolean = false, val maskThumb: Bitmap? = null,
    val depth: Int = 0, val isGroup: Boolean = false, val expanded: Boolean = true, val isText: Boolean = false,
    val lockPosition: Boolean = false, val linked: Boolean = false, val bounds: Rect? = null,
    val effects: List<LayerEffect> = emptyList(),
)

data class DocInfo(
    val width: Int = 0,
    val height: Int = 0,
    val layers: List<LayerInfo> = emptyList(),
    val activeId: Long = -1,
    val canUndo: Boolean = false,
    val canRedo: Boolean = false,
    val undoNames: List<String> = emptyList(),
    val redoNames: List<String> = emptyList(),
    val hasSelection: Boolean = false,
    val channels: List<Triple<Long, String, Boolean>> = emptyList(),
    val floating: Boolean = false,
    val floatingIsTransform: Boolean = false,
    val quickMask: Boolean = false,
    val name: String = "Untitled",
    /** Bumped on every document change; used to decide when to autosave. */
    val version: Long = 0,
    val exportMetadata: io.github.nielstron.brushkin.export.ExportMetadata = io.github.nielstron.brushkin.export.ExportMetadata(),
)

internal class SaveData(val stack: Stack, val version: Long, val thumbnail: Bitmap, val history: HistorySnapshot?)

enum class GradientShape { LINEAR, RADIAL }

/** A document set aside while another tab shows: its pixels and undo history, ready to come back as they were. */
class ParkedDocument internal constructor(internal val stack: Stack, var name: String, internal val history: History, val version: Long) {
    constructor(stack: Stack, name: String) : this(stack, name, History(), 0)
    val edited get() = history.canUndo || history.canRedo
}

/** A one-layer document, filled with [background] or transparent. */
fun blankStack(w: Int, h: Int, background: Int?): Stack {
    val bg = TiledBitmap(w, h)
    if (background != null) {
        for (i in bg.tiles.indices) bg.tiles[i] = TiledBitmap.newTile().apply { eraseColor(background) }
    }
    val layer = Layer(name = if (background != null) "Background" else "Layer", pixels = bg)
    return Stack(w, h, listOf(layer), layer.id)
}

/**
 * Owns the document and performs every mutation on a single dedicated thread, so the UI thread
 * only ever posts requests and draws immutable snapshots. Heavy pixel work (filters, flood fill)
 * fans out to all cores from that thread.
 */
/** Filter previews run on a proxy no larger than this (about screen resolution). */
private const val PREVIEW_MAX = 1280f

class Engine {
    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "brushkin-engine").apply { priority = Thread.NORM_PRIORITY + 1 } }
    val dispatcher = executor.asCoroutineDispatcher()
    val scope = CoroutineScope(SupervisorJob() + dispatcher)

    @Volatile var stack = Stack(1, 1, emptyList(), -1); private set
    @Volatile var preview: Preview? = null; private set
    @Volatile var floating: Floating? = null; private set
    /** A layer not drawn on screen while it's being edited in place (on-canvas text). */
    @Volatile var hiddenLayerId: Long = -1
        set(v) { field = v; invalidate() }
    var docName = "Untitled"; private set

    private var history = History()
    @Volatile private var version = 0L
    private val _info = MutableStateFlow(DocInfo())
    val info: StateFlow<DocInfo> = _info
    private val _busy = MutableStateFlow<String?>(null)
    val busy: StateFlow<String?> = _busy
    private val _progress = MutableStateFlow<Float?>(null)
    /** Progress (0…1) of the current busy operation when it's known. */
    val progress: StateFlow<Float?> = _progress
    private val _cancellable = MutableStateFlow(false)
    /** The current busy operation can be cancelled ([cancelBusy]) without leaving anything half done. */
    val cancellable: StateFlow<Boolean> = _cancellable
    private var busyJob: Job? = null

    /** Stops a cancellable busy operation; the document stays as it was. */
    fun cancelBusy() { if (_cancellable.value) busyJob?.cancel() }

    /** Called (from any thread) when the visible image changed. */
    @Volatile var onInvalidate: (() -> Unit)? = null
    /** Error/info messages for the UI. */
    @Volatile var onMessage: ((String) -> Unit)? = null

    private fun invalidate() = onInvalidate?.invoke()

    private val displayFn: (Layer) -> TiledBitmap = { l ->
        Effects.pixelsAsync(l, { job -> scope.launch(Dispatchers.Default) { job() } }, { invalidate() })
    }

    /** On-screen pixels of [l] with non-destructive effects, scheduled on this engine's scope. */
    fun displayPixels(l: Layer): TiledBitmap = displayFn(l)

    init {
        // Fallback for callers that don't pass an explicit Engine; never overwrite an active owner.
        if (Compositor.displayPixels == null) Compositor.displayPixels = displayFn
    }

    fun post(block: suspend () -> Unit): Job = scope.launch {
        try { block() } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            android.util.Log.e("Brushkin", "engine op failed", t)
            onMessage?.invoke("Operation failed: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    private suspend fun <T> busy(label: String, cancellable: Boolean = false, block: suspend () -> T): T {
        _busy.value = label; _progress.value = null; _cancellable.value = cancellable
        busyJob = kotlin.coroutines.coroutineContext[Job]
        try { return block() } finally { _busy.value = null; _progress.value = null; _cancellable.value = false; busyJob = null }
    }

    // ---------------------------------------------------------------- document

    fun newDocument(w: Int, h: Int, background: Int?, name: String = "Untitled") = post {
        replaceDocument(blankStack(w, h, background), name)
    }

    fun openImage(bmp: Bitmap, name: String, metadata: io.github.nielstron.brushkin.export.ExportMetadata = io.github.nielstron.brushkin.export.ExportMetadata()) = post {
        val px = TiledBitmap.fromBitmap(bmp)
        val layer = Layer(name = name, pixels = px)
        replaceDocument(Stack(bmp.width, bmp.height, listOf(layer), layer.id, exportMetadata = metadata), name)
    }

    fun openStack(s: Stack, name: String) = post { replaceDocument(s, name) }

    fun renameDocument(name: String) = post { docName = name; publish() }

    private fun clearTransientState() {
        previewJob?.cancel(); previewJob = null
        proxy = null; filterLayer = -1; filterOnMask = false
        propsBefore = null; propsLayerId = -1
        floating = null; preview = null; session = null
        mesh = null; cageRest = emptyList(); cageNow = emptyList(); cageWeights = null
        mergedCache = null; maskSession = null
        hiddenLayerId = -1
        thumbs.clear(); maskThumbs.clear()
    }

    private fun replaceDocument(s: Stack, name: String) {
        stroke?.cancel(); stroke = null
        history.clear()
        LayerBuffers.clear()
        Effects.clear()
        clearTransientState()
        version++
        stack = s
        docName = name
        publish()
        invalidate()
    }

    /**
     * Shows [next] and hands back the document it replaces, with its undo history. An image still
     * waiting to be placed is placed first; a stroke in progress is dropped. Each document keeps its
     * own version numbers, so "already saved" stays meaningful across swaps.
     */
    suspend fun exchangeDocument(next: ParkedDocument): ParkedDocument = withContext(dispatcher) {
        stroke?.cancel(); stroke = null
        commitFloatingNow()
        val out = ParkedDocument(stack, docName, history, version)
        LayerBuffers.clear()
        clearTransientState()
        history = next.history
        version = next.version
        stack = next.stack
        docName = next.name
        publish()
        invalidate()
        out
    }

    // ---------------------------------------------------------------- state publishing

    private val thumbs = HashMap<Long, Pair<Int, Bitmap>>()
    private val maskThumbs = HashMap<Long, Pair<Int, Bitmap>>()
    private var thumbJob: Job? = null

    private fun publish(thumbsNow: Boolean = false) {
        val s = stack
        val fl = floating
        _info.value = DocInfo(
            width = s.width, height = s.height, exportMetadata = s.exportMetadata,
            layers = buildList {
                // Top-most first, children indented below their (expanded) group.
                fun add(list: List<Layer>, depth: Int) {
                    for (l in list.asReversed()) {
                        add(LayerInfo(
                            l.id, l.name, l.visible, l.opacity, l.mode, l.lockAlpha, thumbs[l.id]?.second,
                            hasMask = l.mask != null, maskEnabled = l.maskEnabled, editMask = l.editMask && l.mask != null, maskThumb = maskThumbs[l.id]?.second,
                            depth = depth, isGroup = l.isGroup, expanded = l.expanded, isText = l.text != null,
                            lockPosition = l.lockPosition, linked = l.linked, bounds = l.bounds, effects = l.effects,
                        ))
                        if (l.isGroup && l.expanded) add(l.children!!, depth + 1)
                    }
                }
                add(s.layers, 0)
            },
            activeId = s.active?.id ?: -1,
            canUndo = history.canUndo, canRedo = history.canRedo,
            undoNames = history.undoNames, redoNames = history.redoNames,
            hasSelection = s.selection != null,
            channels = s.channels.map { Triple(it.id, it.name, it.visible) },
            floating = fl != null,
            floatingIsTransform = fl?.isTransform == true,
            quickMask = s.quickMask != null,
            name = docName,
            version = version,
        )
        // Thumbnails are cheap but not free; batch them after edits settle.
        thumbJob?.cancel()
        thumbJob = scope.launch {
            if (!thumbsNow) delay(120)
            if (updateThumbs()) publish(thumbsNow = true)
        }
    }

    private fun signature(t: TiledBitmap): Int {
        var h = 17
        for (i in t.tiles.indices) {
            h = h * 31 + System.identityHashCode(t.tiles[i])
            h = h * 31 + t.versions.get(i)
        }
        return h
    }

    private fun updateThumbs(): Boolean {
        val s = stack
        var changed = false
        val maxDim = 96f
        val scale = minOf(maxDim / s.width, maxDim / s.height)
        fun render(t: TiledBitmap): Bitmap {
            val bmp = Bitmap.createBitmap((s.width * scale).roundToInt().coerceAtLeast(1), (s.height * scale).roundToInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
            if (t.fill != 0) bmp.eraseColor(t.fill)
            val c = Canvas(bmp)
            // Overlap opaque mask tiles by one thumbnail pixel; non-opaque layer tiles stay flush so
            // SRC_OVER never double-blends semi-transparent seams.
            val pad = if (t.fill != 0) 1f / scale else 0f
            val p = Paint().apply { isFilterBitmap = true }
            c.scale(scale, scale)
            for (i in t.tiles.indices) {
                val b = t.tiles[i] ?: continue
                val x = t.tileX(i).toFloat(); val y = t.tileY(i).toFloat()
                c.drawBitmap(b, null, RectF(x, y, x + TILE + pad, y + TILE + pad), p)
            }
            return bmp
        }
        fun sigOf(l: Layer): Int = if (l.isGroup) {
            l.children!!.fold(l.children.size) { a, c ->
                var h = a * 31 + sigOf(c)
                h = h * 31 + (if (c.visible) 1 else 0)
                h = h * 31 + c.mode.ordinal
                h = h * 31 + (c.opacity * 255f).roundToInt()
                h = h * 31 + (if (c.masked) signature(c.mask!!) else 0)
                h
            }
        } else 31 * signature(l.pixels) + l.effects.hashCode()
        for (l in s.all) {
            val sig = sigOf(l)
            if (thumbs[l.id]?.first != sig) {
                thumbs[l.id] = sig to if (l.isGroup) {
                    // Group thumbnail: its children composited directly at thumbnail resolution.
                    Compositor.thumbnail(Stack(s.width, s.height, l.children!!, -1), maxDim.toInt())
                } else render(l.pixels)
                changed = true
            }
            val m = l.mask
            if (m == null) { if (maskThumbs.remove(l.id) != null) changed = true; continue }
            val ms = signature(m)
            if (maskThumbs[l.id]?.first != ms) { maskThumbs[l.id] = ms to render(m); changed = true }
        }
        val ids = s.all.map { it.id }.toSet()
        thumbs.keys.retainAll(ids); maskThumbs.keys.retainAll(ids)
        return changed
    }

    private fun record(name: String, before: Stack, diffs: List<TileDiff> = emptyList(), extraBytes: Long = 0) {
        propsBefore = null; propsLayerId = -1
        mergedCache = null
        version++
        history.push(HistoryEntry(name, before, stack, diffs, extraBytes))
        publish()
        invalidate()
    }

    fun undo() = post {
        if (floating != null) return@post
        val e = history.undo() ?: return@post
        propsBefore = null; propsLayerId = -1
        mergedCache = null
        version++
        stack = e.before
        publish(); invalidate()
    }

    fun redo() = post {
        if (floating != null) return@post
        val e = history.redo() ?: return@post
        propsBefore = null; propsLayerId = -1
        mergedCache = null
        version++
        stack = e.after
        publish(); invalidate()
    }

    /** Undo/redo until [steps] entries remain in the undo list. */
    fun jumpHistory(undoCount: Int) = post {
        if (floating != null) return@post
        var moved = false
        while (history.undoNames.size > undoCount) { val e = history.undo() ?: break; stack = e.before; moved = true }
        while (history.undoNames.size < undoCount) { val e = history.redo() ?: break; stack = e.after; moved = true }
        if (!moved) return@post
        propsBefore = null; propsLayerId = -1
        mergedCache = null
        version++
        publish(); invalidate()
    }

    // ---------------------------------------------------------------- painting

    private var stroke: StrokeOp? = null
    private var strokeTarget: TiledBitmap? = null
    private var strokeBefore: Stack? = null
    private var strokeTool: PaintTool = PaintTool.BRUSH

    fun strokeBegin(tool: PaintTool, settings: BrushSettings, color: Int, cloneOffset: android.graphics.Point? = null, symmetry: Symmetry? = null, perspective: Matrix? = null) = post {
        val s = stack
        val layer = s.active ?: return@post
        if (floating != null) return@post
        if (layer.isGroup) { onMessage?.invoke("Layer groups can't be painted on. Pick a layer."); return@post }
        if (!layer.visible) { onMessage?.invoke("The active layer is hidden"); return@post }
        if (layer.lockPixels) { onMessage?.invoke("The active layer's pixels are locked"); return@post }
        if ((tool == PaintTool.CLONE || tool == PaintTool.HEAL) && cloneOffset == null) {
            onMessage?.invoke("Set a source first: tap “Set source”, then tap the spot to copy from"); return@post
        }
        s.quickMask?.let { qm ->
            // Quick mask: paint white to select, black (or the eraser) to deselect.
            val t = if (tool == PaintTool.ERASER) PaintTool.BRUSH else tool
            stroke = StrokeOp(qm, t, settings, if (tool == PaintTool.ERASER) MASK_BLACK else maskGray(color), false, null, cloneOffset, symmetry)
            strokeTarget = qm; strokeBefore = s; strokeTool = tool
            return@post
        }
        val target = layer.drawable
        val onMask = target !== layer.pixels
        // On a mask, colors become gray and the eraser paints black (hides).
        val t = if (onMask && tool == PaintTool.ERASER) PaintTool.BRUSH else tool
        val c = if (onMask) (if (tool == PaintTool.ERASER) MASK_BLACK else maskGray(color)) else color
        stroke = StrokeOp(target, t, settings, c, layer.lockAlpha && !onMask, clipSelection(s, layer), cloneOffset, symmetry, perspective)
        strokeTarget = target; strokeBefore = s; strokeTool = tool
    }

    fun strokeAdd(points: List<StrokePoint>) = post {
        val st = stroke ?: return@post
        st.add(points)
        invalidate()
    }

    fun strokeEnd() = post {
        val st = stroke ?: return@post
        stroke = null
        st.catchUp()
        val changes = st.finish()
        if (changes.isEmpty()) { invalidate(); return@post }
        val before = strokeBefore!!
        val target = strokeTarget!!
        val layer = before.active!!
        if (layer.text != null && target === layer.pixels) {
            // Rasterize only when a committed stroke actually changes the text layer's
            // rendered pixels (an eraser over empty space keeps the text editable).
            if (changes.values.all { (old, new) -> old != null && new != null && old.sameAs(new) }) {
                st.cancel(); invalidate(); return@post
            }
            stack = dropText(stack, stack.find(layer.id))
        }
        record(toolName(strokeTool), before, listOf(TileDiff(target, changes)))
    }

    fun strokeCancel() = post {
        stroke?.cancel(); stroke = null
        invalidate()
    }

    private fun toolName(t: PaintTool) = when (t) {
        PaintTool.BRUSH -> "Paintbrush"; PaintTool.PENCIL -> "Pencil"; PaintTool.AIRBRUSH -> "Airbrush"
        PaintTool.ERASER -> "Eraser"; PaintTool.SMUDGE -> "Smudge"; PaintTool.CLONE -> "Clone"
        PaintTool.HEAL -> "Heal"; PaintTool.DODGE -> "Dodge"; PaintTool.BURN -> "Burn"
        PaintTool.BLUR -> "Blur"; PaintTool.SHARPEN -> "Sharpen"
    }

    /** Fills tiles of the active layer through [draw], respecting the selection. */
    private fun paintRegion(name: String, region: Rect?, opacity: Float, mode: LayerMode, eraser: Boolean = false, respectSelection: Boolean = true, draw: (Canvas) -> Unit) {
        val s = stack
        val layer = s.active ?: return
        val qm = s.quickMask
        if (qm == null && layer.isGroup) { onMessage?.invoke("Layer groups can't be painted on. Pick a layer."); return }
        if (qm == null && layer.lockPixels) { onMessage?.invoke("The active layer's pixels are locked"); return }
        val sel = if (!respectSelection) clipSelection(s.copy(selection = null), layer) else if (qm == null) clipSelection(s, layer) else s.selection
        val r = Rect(0, 0, s.width, s.height)
        if (region != null && !r.intersect(region)) return
        if (sel != null && !r.intersect(sel.bounds)) return
        val target = qm ?: layer.drawable
        val onMask = target !== layer.pixels
        val session = TileEditSession(target)
        val scratch = Bitmap.createBitmap(TILE, TILE, Bitmap.Config.ARGB_8888)
        try {
            val sc = Canvas(scratch)
            val comp = Paint().apply {
                alpha = (opacity * 255).roundToInt()
                when {
                    // Masks: everything becomes gray; clearing paints black.
                    onMask -> colorFilter = if (eraser) android.graphics.ColorMatrixColorFilter(floatArrayOf(0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 1f, 0f))
                        else android.graphics.ColorMatrixColorFilter(android.graphics.ColorMatrix().apply { setSaturation(0f) })
                    eraser -> xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_OUT)
                    layer.lockAlpha -> xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_ATOP)
                    mode.blend != null -> blendMode = mode.blend
                }
            }
            target.forTilesIn(r) { i ->
                val txInt = target.tileX(i); val tyInt = target.tileY(i)
                val tw = minOf(TILE, target.width - txInt); val th = minOf(TILE, target.height - tyInt)
                val tx = txInt.toFloat(); val ty = tyInt.toFloat()
                scratch.eraseColor(0)
                sc.save()
                sc.clipRect(0, 0, tw, th)
                sc.translate(-tx, -ty)
                draw(sc)
                sc.restore()
                if (sel != null) MaskOps.apply(sc, sel.mask, -tx, -ty)
                LinearTile.composite(session.writable(i), session.original(i), target.fill) { lc ->
                    lc.save()
                    lc.clipRect(0, 0, tw, th)
                    lc.drawBitmap(scratch, 0f, 0f, comp)
                    lc.restore()
                }
                target.touched(i)
            }
        } finally {
            scratch.recycle()
        }
        val changes = session.finish()
        if (changes.isNotEmpty()) {
            if (layer.text != null && !onMask) stack = dropText(stack, stack.find(layer.id))
            record(name, s, listOf(TileDiff(target, changes)))
        }
    }

    fun fillSelection(color: Int, name: String = "Fill") = post {
        paintRegion(name, null, 1f, LayerMode.NORMAL) { it.drawColor(color) }
    }

    fun selectionOutline(color: Int, width: Float?, pattern: Bitmap? = null, antialias: Boolean = true) = post {
        val selection = stack.selection ?: run { onMessage?.invoke("Make a selection first"); return@post }
        val paint = Paint().apply {
            this.color = color; isAntiAlias = antialias
            if (width != null) { style = Paint.Style.STROKE; strokeWidth = width; strokeJoin = Paint.Join.ROUND; strokeCap = Paint.Cap.ROUND }
            if (pattern != null) shader = android.graphics.BitmapShader(pattern, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
        }
        val region = if (width == null) null else Rect(selection.bounds).apply {
            val pad = kotlin.math.ceil(width / 2.0).toInt() + 2
            inset(-pad, -pad)
        }
        paintRegion(if (width == null) "Fill Selection Outline" else "Stroke Selection", region, 1f, LayerMode.NORMAL, respectSelection = width == null) {
            if (width == null) it.drawPaint(paint) else it.drawPath(selection.outline, paint)
        }
    }

    fun clearSelection(name: String = "Clear") = post {
        paintRegion(name, null, 1f, LayerMode.NORMAL, eraser = true) { it.drawColor(Color.BLACK) }
    }

    /** The selected pixels of the active layer (or the visible image), where they came from, and the image's size. */
    suspend fun copyRegion(merged: Boolean = false): Triple<Bitmap, Rect, android.util.Size>? = withContext(dispatcher) {
        val s = stack
        val l = s.active ?: return@withContext null
        val b = s.selection?.bounds ?: (if (merged) Rect(0, 0, s.width, s.height) else l.pixels.contentBounds() ?: return@withContext null)
        val bmp = Bitmap.createBitmap(b.width(), b.height(), Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.translate(-b.left.toFloat(), -b.top.toFloat())
        if (merged) {
            val flat = Compositor.flatten(s, region = b)
            try { c.drawBitmap(flat, b.left.toFloat(), b.top.toFloat(), null) } finally { flat.recycle() }
        } else Compositor.drawTiles(c, l.pixels, null, null)
        s.selection?.let { MaskOps.apply(c, it.mask, 0f, 0f) }
        Triple(bmp, Rect(b), android.util.Size(s.width, s.height))
    }

    fun gradient(x0: Float, y0: Float, x1: Float, y1: Float, colors: IntArray, positions: FloatArray, shape: GradientShape, opacity: Float, mode: LayerMode) = post {
        val shader = when (shape) {
            GradientShape.LINEAR -> LinearGradient(x0, y0, x1, y1, colors, positions, Shader.TileMode.CLAMP)
            GradientShape.RADIAL -> RadialGradient(x0, y0, hypot(x1 - x0, y1 - y0).coerceAtLeast(1f), colors, positions, Shader.TileMode.CLAMP)
        }
        val p = Paint().apply { this.shader = shader; isDither = true }
        paintRegion("Gradient", null, opacity, mode) { it.drawPaint(p) }
    }

    fun bucketFill(x: Int, y: Int, color: Int, threshold: Int, wholeSelection: Boolean, sampleMerged: Boolean, opacity: Float, mode: LayerMode, pattern: Bitmap? = null) = post {
        val s = stack
        // Pattern fills tile the pattern from the image origin, like GIMP.
        val pp = pattern?.let { Paint().apply { shader = android.graphics.BitmapShader(it, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT) } }
        val fill = { c: Canvas -> if (pp != null) c.drawPaint(pp) else c.drawColor(color) }
        if (wholeSelection) { paintRegion("Bucket Fill", null, opacity, mode) { fill(it) }; return@post }
        busy("Filling") {
            val src = if (sampleMerged) Compositor.flatten(s).let { b ->
                try { IntArray(s.width * s.height).also { b.getPixels(it, 0, s.width, 0, 0, s.width, s.height) } } finally { b.recycle() }
            }
            else (s.quickMask ?: s.active?.drawable)?.toPixels() ?: return@busy
            val mask = floodFill(src, s.width, s.height, x, y, threshold)
            val mb = Bitmap.createBitmap(s.width, s.height, Bitmap.Config.ALPHA_8)
            try {
                Selection.writeMaskBytes(mb, mask, s.width, s.height)
                val bounds = Selection.fromMask(mb)?.bounds ?: return@busy
                paintRegion("Bucket Fill", bounds, opacity, mode) { c ->
                    fill(c)
                    MaskOps.apply(c, mb, 0f, 0f)
                }
            } finally {
                mb.recycle()
            }
        }
    }

    /** Samples the color at a doc position; [merged] samples the visible image. */
    fun pickColor(x: Int, y: Int, merged: Boolean, cb: (Int) -> Unit) = post {
        val s = stack
        if (x !in 0 until s.width || y !in 0 until s.height) return@post
        val px = if (merged) {
            val flat = Compositor.flatten(s, region = Rect(x, y, x + 1, y + 1))
            try { flat.getPixel(0, 0) } finally { flat.recycle() }
        } else {
            val t = s.active?.pixels
            if (t == null) 0 else t.tiles[t.index(x / TILE, y / TILE)]?.getPixel(x % TILE, y % TILE) ?: t.fill
        }
        if (Color.alpha(px) > 0) withContext(Dispatchers.Main) { cb(px or 0xFF000000.toInt()) }
    }

    // ---------------------------------------------------------------- selection

    fun select(path: Path, mode: SelectMode, antialias: Boolean, feather: Float, name: String) = post {
        val s = stack
        val sel = Selection.combine(s.selection, path, s.width, s.height, mode, antialias, feather)
        stack = s.copy(selection = sel)
        record(name, s)
    }

    fun fuzzySelect(x: Int, y: Int, threshold: Int, mode: SelectMode, byColor: Boolean, sampleMerged: Boolean) = post {
        val s = stack
        busy("Selecting") {
            val src = if (sampleMerged) Compositor.flatten(s).let { b ->
                try { IntArray(s.width * s.height).also { b.getPixels(it, 0, s.width, 0, 0, s.width, s.height) } } finally { b.recycle() }
            } else s.active?.pixels?.toPixels() ?: return@busy
            val mask = floodFill(src, s.width, s.height, x, y, threshold, contiguous = !byColor)
            val mb = Bitmap.createBitmap(s.width, s.height, Bitmap.Config.ALPHA_8)
            Selection.writeMaskBytes(mb, mask, s.width, s.height)
            val combined = Selection.combineMask(s.selection, mb, mode).also { if (it?.mask !== mb) mb.recycle() }
            stack = s.copy(selection = combined)
            record(if (byColor) "Select by Color" else "Fuzzy Select", s)
        }
    }

    private var maskSession: Pair<Long, Long>? = null

    /**
     * Combine a mask computed elsewhere (e.g. object segmentation, any resolution) with the selection.
     * Successive calls with the same nonzero [session] (refining one object) replace each other's
     * result, as one undo step, as long as nothing else changed the document in between.
     */
    fun selectFromMask(bytes: ByteArray, mw: Int, mh: Int, mode: SelectMode, name: String, session: Long = 0) = post {
        var s = stack
        val ms = maskSession
        if (session != 0L && ms != null && ms.first == session && ms.second == version) history.dropLast()?.let { s = it.before }
        val small = Bitmap.createBitmap(mw, mh, Bitmap.Config.ALPHA_8)
        val full = Bitmap.createBitmap(s.width, s.height, Bitmap.Config.ALPHA_8)
        try {
            Selection.writeMaskBytes(small, bytes, mw, mh)
            Canvas(full).drawBitmap(small, null, Rect(0, 0, s.width, s.height), Paint().apply { isFilterBitmap = true })
        } finally {
            small.recycle()
        }
        val combined = Selection.combineMask(s.selection, full, mode).also { if (it?.mask !== full) full.recycle() }
        stack = s.copy(selection = combined)
        record(name, s)
        maskSession = if (session != 0L) session to version else null
    }

    private var mergedCache: Pair<Long, IntArray>? = null

    /** The visible image as sRGB pixels, cached per document version (scissors, foreground select). */
    private fun mergedPixels(s: Stack): IntArray {
        mergedCache?.let { (v, px) -> if (v == version && px.size == s.width * s.height) return px }
        val b = Compositor.flatten(s)
        val px = try { IntArray(s.width * s.height).also { b.getPixels(it, 0, s.width, 0, 0, s.width, s.height) } } finally { b.recycle() }
        mergedCache = version to px
        return px
    }

    /** Intelligent Scissors: the edge-following path between two points (x,y pairs). */
    suspend fun scissorsSegment(ax: Float, ay: Float, bx: Float, by: Float): FloatArray = withContext(dispatcher) {
        val s = stack
        Scissors.liveWire(mergedPixels(s), s.width, s.height, ax.toInt(), ay.toInt(), bx.toInt(), by.toInt())
    }

    private fun transformMask(mk: TiledBitmap, m: Matrix, w: Int, h: Int): TiledBitmap {
        val dst = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        try {
            if (mk.fill != 0) dst.eraseColor(mk.fill)
            val src = mk.toBitmap()
            try { Canvas(dst).drawBitmap(src, m, Paint().apply { isFilterBitmap = true }) } finally { src.recycle() }
            return TiledBitmap.fromBitmap(dst, fill = mk.fill)
        } finally {
            dst.recycle()
        }
    }

    // ---------------------------------------------------------------- non-destructive effects

    /** Ends a filter preview by adding the filter as a layer effect instead of changing pixels. */
    fun filterAsEffect(e: LayerEffect) = post {
        val targetId = filterLayer
        filterLayer = -1; filterOnMask = false
        previewJob?.cancel(); proxy = null; preview = null
        val s = stack
        val l = s.find(targetId) ?: run { invalidate(); return@post }
        if (l.drawable !== l.pixels) { onMessage?.invoke("Effects apply to layer pixels, not masks"); invalidate(); return@post }
        stack = s.replace(l.copy(effects = l.effects + e))
        record("Add ${e.name} Effect", s)
    }

    /** Adds [e] as an effect to every layer (not groups), as one undo step. */
    fun addEffectToAll(e: LayerEffect) = post {
        filterLayer = -1; filterOnMask = false
        previewJob?.cancel(); proxy = null; preview = null
        val s = stack
        var next = s
        for (l in s.all) if (!l.isGroup) next = next.replace(l.copy(effects = l.effects + e))
        stack = next
        record("Add ${e.name} Effect (All Layers)", s)
    }

    /** Applies [f] to the pixels of every unlocked layer (within the selection), as one undo step. */
    fun filterApplyAll(f: Filter, afterEffects: Boolean = false) = post {
        filterLayer = -1; filterOnMask = false
        previewJob?.cancel(); proxy = null
        val s = stack
        val v = version
        try { busy(f.name) {
            val targets = s.all.filter { !it.isGroup && !it.lockPixels }
            val outputs = withContext(Dispatchers.Default) {
                targets.map { l ->
                    l to applyFilterBanded(if (afterEffects) Effects.pixelsSync(l) else l.pixels, f, clipSelection(s, l)?.mask, persistent = !afterEffects)
                }
            }
            if (stack !== s || version != v || stroke != null) { preview = null; invalidate(); return@busy }
            val diffs = ArrayList<TileDiff>()
            var next = s
            for ((l, out) in outputs) {
                if (afterEffects) next = next.replace(next.find(l.id)!!.copy(effects = emptyList()))
                val changes = HashMap<Int, Pair<Bitmap?, Bitmap?>>()
                for (i in out.tiles.indices) { val a = l.pixels.tiles[i]; val b = out.tiles[i]; if (a !== b) { changes[i] = a to b; l.pixels.tiles[i] = b } }
                diffs.add(TileDiff(l.pixels, changes))
                // Filtered text is pixels now.
                if (l.text != null) next = next.replace(next.find(l.id)!!.copy(text = null))
            }
            preview = null
            stack = next
            record("${f.name} (All Layers)", s, diffs)
        } } catch (e: Exception) { applyFailed(f.name, e) }
    }

    fun setEffects(layerId: Long, name: String, f: (List<LayerEffect>) -> List<LayerEffect>) = post {
        val s = stack
        val l = s.find(layerId) ?: return@post
        stack = s.replace(l.copy(effects = f(l.effects)))
        record(name, s)
    }

    /** Bakes the effects into the pixels (GIMP's "Merge Filters"). */
    fun mergeEffects(layerId: Long) = post {
        val s = stack
        val v = version
        val l = s.find(layerId) ?: return@post
        if (l.effects.isEmpty()) return@post
        busy("Merging effects") {
            val out = withContext(Dispatchers.Default) { Effects.pixelsSync(l) }
            if (stack !== s || version != v || stroke != null) return@busy
            stack = s.replace(l.copy(effects = emptyList()))
            replaceLayerPixels(s, l, out.copy(), "Merge Effects")
        }
    }

    // ---------------------------------------------------------------- layer boundary

    /** The selection, intersected with the layer's boundary when it's smaller than the canvas. */
    private fun clipSelection(s: Stack, l: Layer): Selection? {
        val b = l.bounds ?: return s.selection
        val sel = s.selection
        if (sel != null && b.contains(sel.bounds)) return sel
        if (sel != null && !Rect.intersects(b, sel.bounds)) return null
        val p = Path().apply { addRect(RectF(b), Path.Direction.CW) }
        return Selection.combine(sel, p, s.width, s.height, if (sel == null) SelectMode.REPLACE else SelectMode.INTERSECT, false, 0f)
    }

    /** Layer ▸ Layer Boundary Size: clip the layer to [r] (image coordinates). */
    fun setLayerBoundary(r: Rect) = post { setLayerBoundary(stack, r) }

    private fun setLayerBoundary(s: Stack, r: Rect) {
        val l = s.active ?: return
        if (l.isGroup) return
        val canvas = Rect(0, 0, s.width, s.height)
        val b = Rect(r).takeIf { !it.isEmpty } ?: return
        val full = b == canvas
        val outside = l.outside.filter { (k, _) -> Rect.intersects(b, Rect(LayerExtent.cx(k) * TILE, LayerExtent.cy(k) * TILE, LayerExtent.cx(k) * TILE + TILE, LayerExtent.cy(k) * TILE + TILE)) }
        stack = s.replace(l.copy(bounds = if (full) null else b, outside = outside))
        if (full) record("Layer Boundary Size", s) else replaceLayerPixels(s, l, LayerExtent.clipTo(l.pixels, b), "Layer Boundary Size")
    }

    /** Layer ▸ Layer to Image Size: the layer becomes exactly canvas-sized (off-canvas content is dropped). */
    fun layerToImageSize() = post {
        val s = stack
        val l = s.active ?: return@post
        if (l.bounds == null && l.outside.isEmpty()) return@post
        stack = s.replace(l.copy(bounds = null, outside = emptyMap()))
        record("Layer to Image Size", s)
    }

    /** Layer ▸ Crop to Content: the boundary hugs the layer's pixels. */
    fun cropLayerToContent() = post {
        val s = stack
        val l = s.active ?: return@post
        val b = LayerExtent.bounds(l) ?: return@post
        setLayerBoundary(s, b)
    }

    fun setLayerFlags(id: Long, lockPosition: Boolean? = null, linked: Boolean? = null) = post {
        val s = stack
        val l = s.find(id) ?: return@post
        stack = s.replace(l.copy(lockPosition = lockPosition ?: l.lockPosition, linked = linked ?: l.linked))
        publish()
    }

    // ---------------------------------------------------------------- saved channels

    /** Select ▸ Save to Channel. */
    fun saveSelectionToChannel() = post {
        val s = stack
        val sel = s.selection ?: run { onMessage?.invoke("Make a selection first"); return@post }
        val b = sel.bytes()
        val px = IntArray(b.size) { val v = b[it].toInt() and 0xFF; (0xFF shl 24) or (v * 0x010101) }
        val names = s.channels.map { it.name }.toSet()
        var n = 1; while ("Selection mask copy${if (n > 1) " #$n" else ""}" in names) n++
        val ch = SavedChannel(name = "Selection mask copy${if (n > 1) " #$n" else ""}", mask = TiledBitmap.fromPixels(px, s.width, s.height, MASK_BLACK))
        stack = s.copy(channels = listOf(ch) + s.channels)
        record("Save to Channel", s)
    }

    /** Channel to selection, combined with the current one like any selection tool. */
    fun channelToSelection(id: Long, mode: SelectMode) = post {
        val s = stack
        val ch = s.channels.firstOrNull { it.id == id } ?: return@post
        val px = ch.mask.toPixels()
        val mb = Bitmap.createBitmap(s.width, s.height, Bitmap.Config.ALPHA_8)
        Selection.writeMaskBytes(mb, ByteArray(px.size) { (px[it] and 0xFF).toByte() }, s.width, s.height)
        val combined = Selection.combineMask(s.selection, mb, mode).also { if (it?.mask !== mb) mb.recycle() }
        stack = s.copy(selection = combined)
        record("Channel to Selection", s)
    }

    fun updateChannel(id: Long, name: String, f: (SavedChannel) -> SavedChannel?) = post {
        val s = stack
        stack = s.copy(channels = s.channels.mapNotNull { if (it.id == id) f(it) else it })
        record(name, s)
    }

    // ---------------------------------------------------------------- guides

    fun addGuide(g: Guide) = post { val s = stack; stack = s.copy(guides = s.guides + g); record("Add Guide", s) }
    fun moveGuide(index: Int, g: Guide?) = post {
        val s = stack
        if (index !in s.guides.indices) return@post
        stack = s.copy(guides = s.guides.toMutableList().apply { if (g == null) removeAt(index) else set(index, g) })
        record(if (g == null) "Remove Guide" else "Move Guide", s)
    }
    fun clearGuides() = post { val s = stack; if (s.guides.isEmpty()) return@post; stack = s.copy(guides = emptyList()); record("Remove All Guides", s) }

    /** Toggle quick mask: the selection becomes a paintable channel (shown as a red overlay) and back. */
    fun quickMaskToggle() = post {
        val s = stack
        val qm = s.quickMask
        if (qm == null) {
            val sel = s.selection
            val m = if (sel == null) TiledBitmap(s.width, s.height, MASK_BLACK)
            else sel.bytes().let { b -> TiledBitmap.fromPixels(IntArray(b.size) { val v = b[it].toInt() and 0xFF; (0xFF shl 24) or (v * 0x010101) }, s.width, s.height, MASK_BLACK) }
            stack = s.copy(quickMask = m, selection = null)
            onMessage?.invoke("Quick mask: paint white to select, black to deselect")
        } else {
            val px = qm.toPixels()
            stack = s.copy(quickMask = null, selection = Selection.fromBytes(ByteArray(px.size) { (px[it] and 0xFF).toByte() }, s.width, s.height))
        }
        record("Quick Mask", s)
    }

    /** Select a band of [radius] px around the selection edge (Select ▸ Border). */
    fun selectBorder(radius: Int) = post {
        val s = stack
        val sel = s.selection ?: return@post
        busy("Border") {
            val b = Selection.modifyBytes(sel.bytes(), s.width, s.height, radius, 0)
            stack = s.copy(selection = Selection.fromBytes(b, s.width, s.height)); record("Border", s)
        }
    }

    fun selectAll() = post { val s = stack; stack = s.copy(selection = Selection.all(s.width, s.height)); record("Select All", s) }
    fun selectNone() = post { val s = stack; if (s.selection == null) return@post; stack = s.copy(selection = null); record("Select None", s) }

    fun selectInvert() = post {
        val s = stack
        val b = s.selection?.bytes() ?: ByteArray(s.width * s.height)
        for (i in b.indices) b[i] = (255 - (b[i].toInt() and 0xFF)).toByte()
        stack = s.copy(selection = Selection.fromBytes(b, s.width, s.height)); record("Invert Selection", s)
    }

    /** Feather (blur), grow (>0) or shrink (<0) the selection. */
    fun selectModify(name: String, radius: Int, kind: Int) = post {
        val s = stack
        val sel = s.selection ?: return@post
        busy(name) {
            val out = if (kind == 0) Selection.blurBytes(sel.bytes(), s.width, s.height, radius * 2)
                else Selection.modifyBytes(sel.bytes(), s.width, s.height, radius, kind)
            stack = s.copy(selection = Selection.fromBytes(out, s.width, s.height)); record(name, s)
        }
    }

    fun alphaToSelection(mode: SelectMode = SelectMode.REPLACE) = post {
        val s = stack
        val l = s.active ?: return@post
        val px = l.pixels.toPixels()
        val b = ByteArray(px.size) { (px[it] ushr 24).toByte() }
        val mask = Bitmap.createBitmap(s.width, s.height, Bitmap.Config.ALPHA_8)
        Selection.writeMaskBytes(mask, b, s.width, s.height)
        val combined = Selection.combineMask(s.selection, mask, mode).also { if (it?.mask !== mask) mask.recycle() }
        stack = s.copy(selection = combined); record("Alpha to Selection", s)
    }

    // ---------------------------------------------------------------- layers

    /** Redraws too: Move and Scale draw their handles around the active layer. */
    fun setActive(id: Long) = post { stack = stack.copy(activeId = id); publish(); invalidate() }

    fun addLayer(name: String = "Layer", fill: Int? = null) = post {
        val s = stack
        val t = TiledBitmap(s.width, s.height)
        if (fill != null) for (i in t.tiles.indices) t.tiles[i] = TiledBitmap.newTile().apply { eraseColor(fill) }
        val l = Layer(name = uniqueName(name), pixels = t)
        stack = s.insertAbove(s.activeId, l).copy(activeId = l.id)
        record("New Layer", s)
    }

    private fun uniqueName(base: String): String {
        val names = stack.all.map { it.name }.toSet()
        if (base !in names) return base
        var i = 2
        while ("$base #$i" in names) i++
        return "$base #$i"
    }

    fun duplicateLayer() = post {
        val s = stack
        val l = s.active ?: return@post
        fun deep(x: Layer): Layer = x.copy(id = newId(), pixels = x.pixels.copy(), mask = x.mask?.copy(), children = x.children?.map { deep(it) })
        val copy = deep(l).copy(name = uniqueName("${l.name} copy"))
        stack = s.insertAbove(l.id, copy).copy(activeId = copy.id)
        record("Duplicate Layer", s)
    }

    fun deleteLayer(id: Long) = post {
        val s = stack
        val removed = s.remove(id)
        val leaves = removed.all.filter { !it.isGroup }
        if (leaves.isEmpty()) { onMessage?.invoke("An image needs at least one layer"); return@post }
        val newActive = if (removed.find(s.activeId) != null) s.activeId else leaves.last().id
        stack = removed.copy(activeId = newActive)
        // Undo brings the layer back; its buffer is then rebuilt on the next filter.
        s.find(id)?.let { l ->
            Stack.flatten(listOf(l)).forEach {
                LayerBuffers.release(it.pixels); Effects.release(it.pixels)
                it.mask?.let(LayerBuffers::release)
            }
        }
        record("Delete Layer", s)
    }

    fun moveLayer(id: Long, delta: Int) = post {
        val s = stack
        val (parent, list) = s.siblingsOf(id) ?: return@post
        val idx = list.indexOfFirst { it.id == id }
        val to = (idx + delta).coerceIn(0, list.size - 1)
        if (to == idx) return@post
        stack = s.withSiblings(parent, list.toMutableList().apply { add(to, removeAt(idx)) })
        record(if (delta > 0) "Raise Layer" else "Lower Layer", s)
    }

    /** Drag and drop in the layer list: see [Stack.moved]. */
    fun moveLayerTo(id: Long, parentId: Long?, belowId: Long?, onTop: Boolean = false) = post {
        val s = stack
        stack = s.moved(id, parentId, belowId, onTop) ?: return@post
        record("Move Layer", s)
    }

    private var propsBefore: Stack? = null
    private var propsLayerId: Long = -1

    /** Change layer properties. With [commit] = false (e.g. while dragging a slider) no history entry is created yet. */
    fun setLayer(id: Long, name: String, commit: Boolean = true, change: (Layer) -> Layer) = post {
        val s = stack
        val l = s.find(id) ?: return@post
        if (propsBefore == null || propsLayerId != id) {
            propsBefore = s
            propsLayerId = id
        }
        stack = s.replace(change(l))
        if (commit) {
            val before = propsBefore!!
            propsBefore = null; propsLayerId = -1
            record(name, before)
        } else { publish(); invalidate() }
    }

    fun mergeDown(id: Long) = post {
        val s = stack
        val (parent, list) = s.siblingsOf(id) ?: return@post
        val idx = list.indexOfFirst { it.id == id }
        if (idx <= 0) { onMessage?.invoke("There is no layer below to merge into"); return@post }
        val top = list[idx]; val bottom = list[idx - 1]
        busy("Merging") {
            // Bake each layer's opacity into its own contribution before compositing the pair.
            val sub = Stack(s.width, s.height, listOf(bottom.copy(mode = LayerMode.NORMAL, visible = true), top), top.id)
            val bmp = Compositor.flatten(sub)
            val merged = Layer(name = bottom.name, pixels = TiledBitmap.fromBitmap(bmp), mode = bottom.mode, visible = bottom.visible)
            bmp.recycle()
            stack = s.withSiblings(parent, list.toMutableList().apply { removeAt(idx); set(idx - 1, merged) }).copy(activeId = merged.id)
            record("Merge Down", s, extraBytes = s.width.toLong() * s.height * 4)
        }
    }

    private fun rendered(s: Stack): Bitmap = Compositor.flatten(s.copy(layers = Stack.mapTree(s.layers) { l ->
        if (l.effects.isEmpty()) l else l.copy(pixels = Effects.pixelsSync(l), effects = emptyList())
    }))

    fun newFromVisible() = post {
        val s = stack
        busy("New from visible") {
            val bmp = rendered(s)
            val layer = Layer(name = uniqueName("Visible"), pixels = TiledBitmap.fromBitmap(bmp))
            bmp.recycle()
            stack = s.copy(layers = s.layers + layer, activeId = layer.id)
            record("New from Visible",s,extraBytes = s.width.toLong()*s.height*4)
        }
    }

    fun mergeVisible() = post {
        val s = stack
        if (s.layers.none { it.visible }) return@post
        busy("Merging visible layers") {
            val bmp = rendered(s)
            val layer = Layer(name = "Merged",pixels = TiledBitmap.fromBitmap(bmp))
            bmp.recycle()
            fun hidden(list: List<Layer>): List<Layer> = list.mapNotNull { l ->
                if (!l.visible) l else if (l.isGroup) {
                    val children = hidden(l.children!!)
                    if (children.isEmpty()) null else l.copy(children = children)
                } else null
            }
            stack = s.copy(layers = hidden(s.layers) + layer,activeId = layer.id)
            record("Merge Visible Layers",s,extraBytes = s.width.toLong()*s.height*4)
        }
    }

    fun mergeGroup() = post {
        val s = stack
        val group = s.active ?: return@post
        if (!group.isGroup) { onMessage?.invoke("Select a layer group first"); return@post }
        mergeGroup(s, group, "Merge Group")
    }

    private suspend fun mergeGroup(s: Stack, group: Layer, historyName: String) {
        busy("Merging group") {
            val isolated = group.copy(visible = true,opacity = 1f,mode = LayerMode.NORMAL)
            val bmp = rendered(s.copy(layers = listOf(isolated)))
            // Group contents are rasterized in isolation; the result still blends with the backdrop.
            val mode = if (group.mode == LayerMode.PASS_THROUGH) LayerMode.NORMAL else group.mode
            val layer = Layer(id = group.id, name = group.name, pixels = TiledBitmap.fromBitmap(bmp),
                visible = group.visible, opacity = group.opacity, mode = mode,
                lockPosition = group.lockPosition, linked = group.linked)
            bmp.recycle()
            stack = s.replace(layer)
            record(historyName,s,extraBytes = s.width.toLong()*s.height*4)
        }
    }

    fun resizeLayerToSelection() = post {
        val bounds = stack.selection?.bounds ?: run { onMessage?.invoke("Make a selection first"); return@post }
        setLayerBoundary(stack, Rect(bounds))
    }

    fun sharpenSelection() = post {
        val s = stack
        val selection = s.selection ?: return@post
        val src = selection.bytes()
        val bytes = ByteArray(src.size) { if ((src[it].toInt() and 255) >= 128) 255.toByte() else 0.toByte() }
        stack = s.copy(selection = Selection.fromBytes(bytes, s.width, s.height))
        record("Sharpen Selection", s)
    }

    fun flatten() = post {
        val s = stack
        busy("Flattening") {
            val bmp = Compositor.flatten(s, Color.WHITE)
            val px = try { TiledBitmap.fromBitmap(bmp) } finally { bmp.recycle() }
            val l = Layer(name = "Background", pixels = px)
            stack = s.copy(layers = listOf(l), activeId = l.id)
            record("Flatten Image", s, extraBytes = s.width.toLong() * s.height * 4)
        }
    }

    // ---------------------------------------------------------------- whole-image transforms

    /**
     * Runs [op] (e.g. a neural network, off this thread) on the active layer's pixels as a
     * canvas-sized bitmap with the selection mask (0…255 per pixel, null = everything) and a progress
     * callback. Changed pixels become one undo step, clipped to the selection when [clipToSelection].
     */
    fun processActive(name: String, clipToSelection: Boolean = true, op: suspend (Bitmap, ByteArray?, (Float) -> Unit) -> Bitmap) = post {
        val s = stack
        val v = version
        val l = s.active ?: return@post
        if (l.isGroup) { onMessage?.invoke("This works on layers, not groups. Pick a layer."); return@post }
        if (l.drawable !== l.pixels) { onMessage?.invoke("This works on the layer, not its mask"); return@post }
        if (l.lockPixels) { onMessage?.invoke("The active layer's pixels are locked"); return@post }
        val w = s.width; val h = s.height
        busy(name, cancellable = true) {
            val original = l.pixels.copy()
            val src = original.toBitmap()
            val sel = clipSelection(s, l)?.let { Selection.maskBytes(it.mask, w, h) }
            val out = try {
                withContext(Dispatchers.Default) {
                    val res = op(src, sel) { p -> _progress.value = p }
                    try {
                        val px = IntArray(w * h).also { res.getPixels(it, 0, w, 0, 0, w, h) }
                        if (clipToSelection && sel != null) {
                            val before = original.toPixels()
                            maskBlend(before, px, sel, w, h).takeUnless { it.contentEquals(before) }
                        } else px.takeUnless(original::samePixels)
                    } finally {
                        if (res !== src) res.recycle()
                    }
                }
            } finally {
                src.recycle()
            }
            if (stack !== s || version != v || stroke != null) {
                onMessage?.invoke("The image changed while running $name; try again")
                return@busy
            }
            if (out == null) {
                onMessage?.invoke("$name made no changes")
                return@busy
            }
            if (l.text != null) stack = dropText(stack, stack.find(l.id))
            replaceTiles(s, l.pixels, TiledBitmap.fromPixels(out, w, h, l.pixels.fill), name)
        }
    }

    /**
     * Enlarges the image [factor] times. Plain pixel layers go through [upscaler] (a neural
     * network); masks, selection, text and layers with content off the canvas are scaled smoothly.
     */
    fun upscaleImage(factor: Int, name: String, upscaler: suspend (Bitmap, (Float) -> Unit) -> Bitmap) = post {
        val s = stack
        val v = version
        val nw = s.width * factor; val nh = s.height * factor
        val leaves = s.all.filter { !it.isGroup && it.text == null && it.outside.isEmpty() && it.bounds == null && !it.pixels.isEmpty() }
        busy(name, cancellable = true) {
            val replaced = HashMap<Long, TiledBitmap>()
            leaves.forEachIndexed { i, l ->
                val srcBmp = l.pixels.toBitmap()
                val big = try {
                    withContext(Dispatchers.Default) {
                        upscaler(srcBmp) { p -> _progress.value = (i + p) / leaves.size }
                    }
                } finally {
                    if (srcBmp.isRecycled.not()) srcBmp.recycle()
                }
                replaced[l.id] = try { TiledBitmap.fromBitmap(big) } finally { if (!big.isRecycled) big.recycle() }
            }
            if (stack !== s || version != v || stroke != null) { onMessage?.invoke("The image changed while upscaling; try again"); return@busy }
            transformAll(name, nw, nh, Matrix().apply { setScale(factor.toFloat(), factor.toFloat()) }, replace = replaced)
        }
    }

    private fun transformAll(name: String, newW: Int, newH: Int, m: Matrix, cropSelection: Boolean = true, replace: Map<Long, TiledBitmap> = emptyMap()) {
        val s = stack
        val p = Paint().apply { isFilterBitmap = true }
        fun xf(t: TiledBitmap): TiledBitmap = transformMask(t, m, newW, newH)
        val layers = Stack.mapTree(s.layers) { original ->
            val l = original.copy(text = original.text?.transformedBy(m))
            if (l.isGroup) l.copy(pixels = TiledBitmap(newW, newH), mask = l.mask?.let { xf(it) })
            else if (l.id in replace) l.copy(pixels = replace.getValue(l.id), mask = l.mask?.let { xf(it) })
            else {
                // Content off the canvas comes along (a canvas resize can bring it back into view).
                val (px, outside) = LayerExtent.transform(l, m, newW, newH)
                val bounds = l.bounds?.let { b -> val r = RectF(b); m.mapRect(r); Rect().also { r.round(it) } }?.takeIf { it != Rect(0, 0, newW, newH) }
                l.copy(pixels = bounds?.let { LayerExtent.clipTo(px, it) } ?: px, outside = outside, bounds = bounds, mask = l.mask?.let { xf(it) })
            }
        }
        val sel = if (!cropSelection) null else s.selection?.let { sel ->
            val dst = Bitmap.createBitmap(newW, newH, Bitmap.Config.ALPHA_8)
            Canvas(dst).drawBitmap(sel.mask, m, p)
            Selection.fromMask(dst).also { if (it == null) dst.recycle() }
        }
        // Guides follow the image (a quarter turn makes vertical guides horizontal).
        val guides = s.guides.mapNotNull { g ->
            val pts = if (g.vertical) floatArrayOf(g.pos.toFloat(), 0f, g.pos.toFloat(), 1f) else floatArrayOf(0f, g.pos.toFloat(), 1f, g.pos.toFloat())
            m.mapPoints(pts)
            val vertical = kotlin.math.abs(pts[0] - pts[2]) < 0.01f
            val pos = (if (vertical) pts[0] else pts[1]).roundToInt()
            if (pos < 0 || pos > (if (vertical) newW else newH)) null else Guide(vertical, pos)
        }
        val channels = s.channels.map { c -> c.copy(mask = transformMask(c.mask, m, newW, newH)) }
        stack = s.copy(width = newW, height = newH, layers = layers, selection = sel, quickMask = null, guides = guides, channels = channels)
        thumbs.clear()
        record(name, s, extraBytes = newW.toLong() * newH * 4 * layers.size)
    }

    fun flipImage(horizontal: Boolean) = post {
        val s = stack
        busy("Flipping") {
            val m = Matrix().apply { if (horizontal) setScale(-1f, 1f, s.width / 2f, 0f) else setScale(1f, -1f, 0f, s.height / 2f) }
            transformAll(if (horizontal) "Flip Horizontally" else "Flip Vertically", s.width, s.height, m)
        }
    }

    fun rotateImage(degrees: Int) = post {
        val s = stack
        busy("Rotating") {
            val swap = degrees % 180 != 0
            val nw = if (swap) s.height else s.width; val nh = if (swap) s.width else s.height
            val m = Matrix().apply { postRotate(degrees.toFloat(), s.width / 2f, s.height / 2f); postTranslate((nw - s.width) / 2f, (nh - s.height) / 2f) }
            transformAll("Rotate $degrees°", nw, nh, m)
        }
    }

    fun scaleImage(nw: Int, nh: Int) = post {
        val s = stack
        busy("Scaling") {
            transformAll("Scale Image", nw, nh, Matrix().apply { setScale(nw / s.width.toFloat(), nh / s.height.toFloat()) })
        }
    }

    fun canvasSize(nw: Int, nh: Int, dx: Int, dy: Int) = post {
        busy("Resizing canvas") { transformAll("Canvas Size", nw, nh, Matrix().apply { setTranslate(dx.toFloat(), dy.toFloat()) }) }
    }

    fun cropToContent() = post {
        busy("Cropping to content") {
            val s = stack
            val rendered = s.copy(layers = Stack.mapTree(s.layers) { layer ->
                if (layer.effects.isEmpty()) layer else layer.copy(pixels = Effects.pixelsSync(layer), effects = emptyList())
            })
            val image = Compositor.flatten(rendered)
            val bounds = try { ImageBounds.content(image) } finally { image.recycle() }
            if (bounds == null) { onMessage?.invoke("No content to crop"); return@busy }
            if (bounds == Rect(0, 0, s.width, s.height)) return@busy
            transformAll("Crop to Content", bounds.width(), bounds.height(), Matrix().apply { setTranslate(-bounds.left.toFloat(), -bounds.top.toFloat()) })
        }
    }

    fun fitCanvasToLayers() = post {
        val s = stack
        val bounds = ImageBounds.layers(s) ?: return@post
        if (bounds == Rect(0, 0, s.width, s.height)) return@post
        busy("Fitting canvas to layers") {
            transformAll("Fit Canvas to Layers", bounds.width(), bounds.height(), Matrix().apply { setTranslate(-bounds.left.toFloat(), -bounds.top.toFloat()) })
        }
    }

    fun cropToSelection(layerOnly: Boolean = false) = post {
        val s = stack
        val b = s.selection?.bounds ?: run { onMessage?.invoke("Make a selection first"); return@post }
        if (layerOnly) setLayerBoundary(s, b) else busy("Cropping") {
            transformAll("Crop to Selection", b.width(), b.height(), Matrix().apply { setTranslate(-b.left.toFloat(), -b.top.toFloat()) }, cropSelection = false)
        }
    }

    fun crop(r: Rect) = post {
        val s = stack
        val b = Rect(r); if (!b.intersect(0, 0, s.width, s.height) || b.isEmpty) return@post
        busy("Cropping") {
            transformAll("Crop Image", b.width(), b.height(), Matrix().apply { setTranslate(-b.left.toFloat(), -b.top.toFloat()) }, cropSelection = false)
        }
    }

    fun flipLayer(horizontal: Boolean) = post {
        val s = stack
        val l = s.active ?: return@post
        if (l.isGroup) return@post
        if (l.lockPixels) { onMessage?.invoke("The active layer's pixels are locked"); return@post }
        if (l.lockPosition) { onMessage?.invoke("The active layer's position is locked"); return@post }
        val t = l.drawable
        val m = Matrix().apply { if (horizontal) setScale(-1f, 1f, s.width / 2f, 0f) else setScale(1f, -1f, 0f, s.height / 2f) }
        if (t === l.pixels && l.text == null && (l.outside.isNotEmpty() || l.bounds != null || l.mask != null)) {
            val (px, outside) = LayerExtent.transform(l, m, s.width, s.height)
            val bounds = l.bounds?.let { m.mapBoundary(it) }?.takeIf { it != Rect(0, 0, s.width, s.height) }
            val clipped = bounds?.let { LayerExtent.clipTo(px, it) } ?: px
            val updated = l.copy(outside = outside, bounds = bounds, mask = l.mask?.let { transformMask(it, m, s.width, s.height) })
            stack = s.replace(updated)
            replaceTiles(s, t, clipped, "Flip Layer")
            return@post
        }
        val dst = Bitmap.createBitmap(s.width, s.height, Bitmap.Config.ARGB_8888)
        try {
            if (t.fill != 0) dst.eraseColor(t.fill)
            val src = t.toBitmap()
            try { Canvas(dst).drawBitmap(src, m, null) } finally { src.recycle() }
            if (t === l.pixels && l.text != null) {
                val bounds = l.bounds?.let { m.mapBoundary(it) }?.takeIf { it != Rect(0, 0, s.width, s.height) }
                stack = s.replace(l.copy(text = l.text.transformedBy(m), bounds = bounds, mask = l.mask?.let { transformMask(it, m, s.width, s.height) }))
            }
            replaceTiles(s, t, TiledBitmap.fromBitmap(dst, fill = t.fill), "Flip Layer")
        } finally {
            dst.recycle()
        }
    }

    private fun replaceLayerPixels(before: Stack, l: Layer, px: TiledBitmap, name: String) = replaceTiles(before, l.pixels, px, name)

    /** Swap in all tiles of [px] for [target], as one undoable step. */
    private fun replaceTiles(before: Stack, target: TiledBitmap, px: TiledBitmap, name: String) {
        val changes = HashMap<Int, Pair<Bitmap?, Bitmap?>>()
        for (i in px.tiles.indices) {
            val a = target.tiles[i]; val b = px.tiles[i]
            if (a !== b) { changes[i] = a to b; target.tiles[i] = b }
        }
        record(name, before, listOf(TileDiff(target, changes)))
    }

    // ---------------------------------------------------------------- groups

    /** New empty group above the active layer. */
    fun addGroup() = post {
        val s = stack
        val g = Layer(name = uniqueName("Layer Group"), pixels = TiledBitmap(s.width, s.height), children = emptyList())
        stack = s.insertAbove(s.activeId, g).copy(activeId = g.id)
        record("New Layer Group", s)
    }

    /** Wrap the active layer in a new group. */
    fun groupActive() = post {
        val s = stack
        val l = s.active ?: return@post
        val g = Layer(name = uniqueName("Layer Group"), pixels = TiledBitmap(s.width, s.height), children = listOf(l))
        val (parent, list) = s.siblingsOf(l.id) ?: return@post
        stack = s.withSiblings(parent, list.map { if (it.id == l.id) g else it })
        record("Group Layer", s)
    }

    /** Move a layer into the group directly above it (as its bottom-most child). */
    fun moveIntoGroupAbove(id: Long) = post {
        val s = stack
        val (parent, list) = s.siblingsOf(id) ?: return@post
        val idx = list.indexOfFirst { it.id == id }
        val target = list.getOrNull(idx + 1)?.takeIf { it.isGroup } ?: run { onMessage?.invoke("There is no group directly above"); return@post }
        val l = list[idx]
        val newList = list.toMutableList().apply { removeAt(idx) }.map { if (it.id == target.id) it.copy(children = listOf(l) + it.children!!, expanded = true) else it }
        stack = s.withSiblings(parent, newList)
        record("Move into Group", s)
    }

    /** Move a layer out of its group, placing it right above the group. */
    fun moveOutOfGroup(id: Long) = post {
        val s = stack
        val (parent, _) = s.siblingsOf(id) ?: return@post
        if (parent == null) return@post
        val l = s.find(id) ?: return@post
        stack = s.remove(id).insertAbove(parent.id, l)
        record("Move out of Group", s)
    }

    fun toggleExpanded(id: Long) = post {
        val s = stack
        val l = s.find(id) ?: return@post
        stack = s.replace(l.copy(expanded = !l.expanded))
        publish()
    }

    // ---------------------------------------------------------------- masks

    enum class MaskInit(val label: String) { WHITE("White (full opacity)"), BLACK("Black (full transparency)"), SELECTION("Selection"), ALPHA("Layer's alpha channel"), GRAYSCALE("Grayscale copy of layer") }

    fun addMask(init: MaskInit) = post {
        val s = stack
        val l = s.active ?: return@post
        if (l.mask != null) { onMessage?.invoke("This layer already has a mask"); return@post }
        val mask = when (init) {
            MaskInit.WHITE -> newMask(s.width, s.height)
            MaskInit.BLACK -> TiledBitmap(s.width, s.height, MASK_WHITE).also { t -> for (i in t.tiles.indices) t.tiles[i] = TiledBitmap.newTile().apply { eraseColor(MASK_BLACK) } }
            MaskInit.SELECTION -> {
                val sel = s.selection ?: run { onMessage?.invoke("There is no selection"); return@post }
                val b = sel.bytes()
                TiledBitmap.fromPixels(IntArray(b.size) { val v = b[it].toInt() and 0xFF; (0xFF shl 24) or (v shl 16) or (v shl 8) or v }, s.width, s.height, MASK_WHITE)
            }
            MaskInit.ALPHA, MaskInit.GRAYSCALE -> {
                val px = l.pixels.toPixels()
                TiledBitmap.fromPixels(IntArray(px.size) {
                    val v = if (init == MaskInit.ALPHA) px[it] ushr 24 else luma(px[it])
                    (0xFF shl 24) or (v shl 16) or (v shl 8) or v
                }, s.width, s.height, MASK_WHITE)
            }
        }
        stack = s.replace(l.copy(mask = mask, maskEnabled = true, editMask = true))
        record("Add Layer Mask", s)
    }

    fun applyMask() = post {
        val s = stack
        val l = s.active ?: return@post
        if (l.mask == null) return@post
        if (l.isGroup) {
            // A group renders its children. Bake their combined coverage into one raster layer.
            mergeGroup(s, l.copy(maskEnabled = true), "Merge Masked Group")
            return@post
        }
        busy("Applying mask") {
            // Exclude live effects so they aren't baked into pixels AND kept in l.effects (double-applied).
            val sub = Stack(s.width, s.height, listOf(l.copy(opacity = 1f, mode = LayerMode.NORMAL, visible = true, maskEnabled = true, effects = emptyList())), l.id)
            val bmp = Compositor.flatten(sub)
            val tiles = try { TiledBitmap.fromBitmap(bmp) } finally { bmp.recycle() }
            var updated = l.copy(pixels = tiles, mask = null, editMask = false)
            if (updated.text != null) {
                onMessage?.invoke("“${l.name}” is now a pixel layer")
                updated = updated.copy(text = null)
            }
            stack = s.replace(updated)
            record("Apply Layer Mask", s, extraBytes = s.width.toLong() * s.height * 4)
        }
    }

    fun deleteMask() = post {
        val s = stack
        val l = s.active ?: return@post
        if (l.mask == null) return@post
        LayerBuffers.release(l.mask)
        stack = s.replace(l.copy(mask = null, editMask = false))
        record("Delete Layer Mask", s)
    }

    /** Choose whether tools act on the layer or its mask. Not an undo step, like in GIMP. */
    fun setEditMask(id: Long, edit: Boolean) = post {
        val s = stack
        val l = s.find(id) ?: return@post
        stack = s.replace(l.copy(editMask = edit && l.mask != null)).copy(activeId = id)
        publish()
        if (l.editMask != edit) onMessage?.invoke(if (edit) "Editing mask: paint black to hide, white to reveal" else "Editing layer pixels")
    }

    fun maskToSelection(mode: SelectMode = SelectMode.REPLACE) = post {
        val s = stack
        val m = s.active?.mask ?: return@post
        val px = m.toPixels()
        val mask = Bitmap.createBitmap(s.width, s.height, Bitmap.Config.ALPHA_8)
        Selection.writeMaskBytes(mask, ByteArray(px.size) { luma(px[it]).toByte() }, s.width, s.height)
        val combined = Selection.combineMask(s.selection, mask, mode).also { if (it?.mask !== mask) mask.recycle() }
        stack = s.copy(selection = combined)
        record("Mask to Selection", s)
    }

    // ---------------------------------------------------------------- filters

    /** Downscaled copy of the filtered drawable used for fast, memory-light previews. */
    private class Proxy(val px: IntArray, val w: Int, val h: Int, val k: Float, val mask: ByteArray?, val others: List<Pair<Long, IntArray>> = emptyList(), val effects: Map<Long, List<LayerEffect>> = emptyMap())
    private var proxy: Proxy? = null
    private var filterLayer: Long = -1
    private var filterOnMask = false
    private val previewRequests = kotlinx.coroutines.flow.MutableStateFlow<Filter?>(null)
    private var previewJob: Job? = null

    /**
     * Prepare a preview proxy (≤ 2048 px) of the active drawable and start the preview worker;
     * with [allLayers] the other layers' pixels are previewed too.
     */
    fun filterBegin(allLayers: Boolean = false, asEffect: Boolean = false): Job {
        // Reset synchronously so a preview requested right after this call isn't lost.
        previewRequests.value = null
        return filterBeginInternal(allLayers, asEffect)
    }

    private fun filterBeginInternal(allLayers: Boolean, asEffect: Boolean) = post {
        previewJob?.cancel(); previewJob = null
        proxy = null; preview = null; filterLayer = -1; filterOnMask = false
        val s = stack
        val v = version
        val l = s.active ?: return@post
        if (l.isGroup) { onMessage?.invoke("Filters apply to layers, not groups. Pick a layer."); invalidate(); return@post }
        val onMask = !allLayers && l.drawable !== l.pixels
        if (!allLayers && !asEffect && !onMask && l.lockPixels) { onMessage?.invoke("The active layer's pixels are locked"); invalidate(); return@post }
        val k = minOf(1f, PREVIEW_MAX / maxOf(s.width, s.height).toFloat())
        val pw = (s.width * k).roundToInt().coerceAtLeast(1); val ph = (s.height * k).roundToInt().coerceAtLeast(1)
        val source = if (onMask) l.drawable else if (asEffect) busy("Preparing effect preview") {
            withContext(Dispatchers.Default) { Effects.pixelsSync(l) }
        } else l.pixels
        if (stack !== s || version != v) return@post
        fun proxyOf(t: TiledBitmap): IntArray {
            if (k == 1f) return t.toPixels()
            val b = Bitmap.createBitmap(pw, ph, Bitmap.Config.ARGB_8888)
            return try {
                if (t.fill != 0) b.eraseColor(t.fill)
                val cc = Canvas(b); cc.scale(pw / s.width.toFloat(), ph / s.height.toFloat())
                Compositor.drawTiles(cc, t, null, Paint().apply { isFilterBitmap = true }, pad = if (t.fill != 0) 1f / k else 0f)
                IntArray(pw * ph).also { b.getPixels(it, 0, pw, 0, 0, pw, ph) }
            } finally {
                b.recycle()
            }
        }
        val px = proxyOf(source)
        val mask = s.selection?.let { sel ->
            if (sel.mask.width == pw && sel.mask.height == ph) Selection.maskBytes(sel.mask, pw, ph)
            else {
                val m = Bitmap.createScaledBitmap(sel.mask, pw, ph, true)
                try { Selection.maskBytes(m, pw, ph) } finally { if (m !== sel.mask) m.recycle() }
            }
        }
        val otherLayers = if (!allLayers) emptyList() else s.all.filter { !it.isGroup && it.id != l.id && (asEffect || !it.lockPixels) }
        val others = otherLayers.map { layer ->
            val pixels = if (asEffect) withContext(Dispatchers.Default) { Effects.pixelsSync(layer) } else layer.pixels
            layer.id to proxyOf(pixels)
        }
        if (stack !== s || version != v) return@post
        filterOnMask = onMask
        filterLayer = l.id
        val remaining = if (asEffect || filterOnMask) emptyMap() else
            (listOf(l) + otherLayers).associate { layer -> layer.id to layer.effects.filter { it.visible } }
        proxy = Proxy(px, pw, ph, k, mask, others, remaining)
        previewJob?.cancel()
        // One preview at a time, always for the latest request: slider drags never pile up work.
        previewJob = CoroutineScope(Dispatchers.Default).launch {
            var reportedFailure = false
            previewRequests.collect { f ->
                if (f == null) return@collect
                val p = proxy ?: return@collect
                try {
                val sf = f.scaled(p.k)
                val out = maskBlend(p.px, sf.apply(p.px, p.w, p.h), p.mask, p.w, p.h)
                fun displayed(id: Long, pixels: IntArray): TiledBitmap {
                    var tiles = TiledBitmap.fromPixels(pixels, p.w, p.h, if (filterOnMask) MASK_WHITE else 0)
                    for (effect in p.effects[id].orEmpty()) {
                        tiles = try {
                            val filter = Effects.factory?.invoke(effect) ?: continue
                            applyFilterBanded(tiles, filter.scaled(p.k), null)
                        } catch (e: Exception) {
                            if (e is kotlinx.coroutines.CancellationException) throw e
                            Effects.reportSkipped(effect.name, e); tiles
                        }
                    }
                    return tiles
                }
                val tiles = displayed(filterLayer, out)
                val others = p.others.associate { (id, opx) -> id to displayed(id, maskBlend(opx, sf.apply(opx, p.w, p.h), p.mask, p.w, p.h)) }
                // Show every finished preview: requests are handled in order, so it's never older than
                // what's on screen. (Waiting for the latest request meant nothing updated while a
                // slider was being dragged.)
                withContext(dispatcher) {
                    if (proxy === p) {
                        preview = Preview(filterLayer, filterOnMask, tiles, 1f / p.k, others)
                        invalidate()
                    }
                }
                reportedFailure = false
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    // Keep the last good preview; once per run of failures, not per slider step.
                    android.util.Log.e("Brushkin", "filter preview failed", e)
                    if (!reportedFailure) onMessage?.invoke("${f.name} can't use these settings")
                    reportedFailure = true
                }
            }
        }
    }

    /** Applying failed: nothing changed, so the preview mustn't look as if it had. */
    private fun applyFailed(name: String, e: Exception) {
        if (e is kotlinx.coroutines.CancellationException) throw e
        android.util.Log.e("Brushkin", "applying $name failed", e)
        preview = null
        invalidate()
        onMessage?.invoke("Couldn't apply $name with these settings")
    }

    fun filterPreview(f: Filter) { previewRequests.value = f }

    fun filterApply(f: Filter, afterEffects: Boolean = false) = post {
        val targetId = filterLayer
        val onMask = filterOnMask
        filterLayer = -1; filterOnMask = false
        previewJob?.cancel()
        proxy = null
        val s = stack
        val v = version
        val l = s.find(targetId) ?: run { preview = null; invalidate(); return@post }
        if (!onMask && l.lockPixels) {
            preview = null; invalidate()
            onMessage?.invoke("The active layer's pixels are locked")
            return@post
        }
        val target = if (onMask && l.mask != null) l.mask else l.pixels
        try { busy(f.name) {
            // Process in horizontal bands (overlapping by the filter's reach) so even very large
            // images never need more than a few band-sized arrays on the Java heap.
            val out = withContext(Dispatchers.Default) {
                val source = if (afterEffects && !onMask) Effects.pixelsSync(l) else target
                // The layer's own pixels keep a GEGL buffer for the next filter (LayerBuffers).
                applyFilterBanded(source, f, clipSelection(s, l)?.mask, persistent = source === target)
            }
            if (stack !== s || version != v || stroke != null) { preview = null; invalidate(); return@busy }
            preview = null
            if (afterEffects && !onMask) stack = stack.replace(l.copy(effects = emptyList()))
            if (!onMask && l.text != null) stack = dropText(stack, stack.find(l.id))
            replaceTiles(s, target, out, f.name)
        } } catch (e: Exception) { applyFailed(f.name, e) }
    }

    fun filterCancel() = post {
        filterLayer = -1; filterOnMask = false
        previewJob?.cancel()
        proxy = null; preview = null
        invalidate()
    }

    // ---------------------------------------------------------------- floating (insert / paste / transform)

    /**
     * Place [bmp] for positioning: at [at] (doc px) unscaled, or fitted and centered. With [atSize],
     * [at] holds only in an image of that size (checked here, after queued resizes and tab switches).
     */
    fun placeFloating(bmp: Bitmap, name: String, at: android.graphics.Point? = null, text: TextSpec? = null, matrix: Matrix? = null, atSize: android.util.Size? = null) = post {
        val s = stack
        commitFloatingNow()
        val m = Matrix()
        if (matrix != null) m.set(matrix)
        else if (at != null && (atSize == null || atSize == android.util.Size(s.width, s.height))) m.setTranslate(at.x.toFloat(), at.y.toFloat()) else {
            // Fit into 70% of the canvas, centered.
            val scale = minOf(1f, s.width * 0.7f / bmp.width, s.height * 0.7f / bmp.height)
            m.setScale(scale, scale)
            m.postTranslate((s.width - bmp.width * scale) / 2f, (s.height - bmp.height * scale) / 2f)
        }
        floating = Floating(bmp, m, null, name, text = text)
        publish(); invalidate()
    }

    // ---------------------------------------------------------------- text layers

    /** Text on a path goes straight in as a layer (nothing to position). */
    fun addTextLayer(spec: TextSpec) = post {
        val s = stack
        val l = Layer(name = uniqueName(textName(spec)), pixels = spec.renderLayer(s.width, s.height), text = spec)
        stack = s.insertAbove(s.activeId, l).copy(activeId = l.id)
        record("Add Text Layer", s)
    }

    /** Change an existing text layer's text, font or color; it is re-rendered in place. */
    fun updateTextLayer(id: Long, spec: TextSpec) = post {
        val s = stack
        val l = s.find(id) ?: return@post
        busy("Rendering text") {
            stack = s.replace(l.copy(text = spec, name = textName(spec), pixels = spec.renderLayer(s.width, s.height)))
            record("Edit Text", s, extraBytes = s.width.toLong() * s.height * 4)
        }
    }

    private fun textName(spec: TextSpec) = spec.text.lineSequence().first().take(24).ifBlank { "Text" }

    /** Painting or filtering a text layer makes it a normal layer (GIMP asks; we just do it). */
    private fun dropText(s: Stack, l: Layer? = s.active): Stack {
        if (l?.text == null) return s
        onMessage?.invoke("“${l.name}” is now a pixel layer")
        return s.replace(l.copy(text = null))
    }

    /** Transform tool: lift the selection (or the whole active layer) into a floating bitmap. */
    /**
     * Direct transforms (each drag applied at once): the pixels as first lifted and the transform so
     * far, so a series of moves, rotations and scales resamples the original once per drag instead of
     * blurring a little more each time. Valid while nothing else changed the document.
     */
    private class TransformSession(
        val layerId: Long, val bitmap: Bitmap, val remainder: TiledBitmap?, val liftedMask: LiftedMask?, val selection: Selection?,
        val matrix: Matrix, val name: String, var version: Long,
    )
    private var session: TransformSession? = null

    /** The current direct-transform frame of the active layer: corners of its original pixels, in doc coordinates. */
    fun transformFrame(): FloatArray? {
        val ss = session?.takeIf { it.version == version && it.layerId == stack.activeId && floating == null } ?: return null
        val w = ss.bitmap.width.toFloat(); val h = ss.bitmap.height.toFloat()
        return floatArrayOf(0f, 0f, w, 0f, w, h, 0f, h).also { ss.matrix.mapPoints(it) }
    }

    /**
     * Lifts the active layer (or the selected part of it) for transforming; [wholeImage]: the whole
     * image instead. With [continueSession], a direct transform continues from the original pixels.
     */
    fun liftActive(wholeImage: Boolean = false, continueSession: Boolean = false) = post {
        if (floating != null) return@post
        if (wholeImage) { session = null; liftImage(); return@post }
        val ss = session
        if (continueSession && ss != null && ss.version == version && ss.layerId == stack.activeId) {
            floating = Floating(ss.bitmap, Matrix(ss.matrix), ss.layerId, ss.name, remainder = ss.remainder, liftedMask = ss.liftedMask)
            publish(); invalidate(); return@post
        }
        val sel = stack.selection
        liftNow()
        val f = floating
        val l = stack.active
        session = if (continueSession && f != null && f.targetLayerId != null && l?.text == null) TransformSession(f.targetLayerId, f.bitmap, f.remainder, f.liftedMask, sel, Matrix(f.matrix), f.name, -1) else null
    }

    private fun liftImage() {
        if (floating != null) return
        val s = stack
        floating = Floating(Compositor.flatten(s), Matrix(), null, "Image", wholeImage = true)
        publish(); invalidate()
    }

    private fun liftNow() {
        if (floating != null) return
        val s = stack
        val l = s.active ?: return
        if (l.isGroup) { onMessage?.invoke("Transform a layer, not a group"); return }
        if (l.lockPosition) { onMessage?.invoke("“${l.name}” has its position locked"); return }
        val sel = s.selection
        if (sel != null && l.lockPixels) { onMessage?.invoke("“${l.name}” has its pixels locked"); return }
        if (sel == null) {
            // Lift just the layer's content, so the handles hug what's actually on it.
            val b = LayerExtent.bounds(l) ?: run { onMessage?.invoke("“${l.name}” is empty"); return }
            val lifted = Bitmap.createBitmap(b.width(), b.height(), Bitmap.Config.ARGB_8888)
            val c = Canvas(lifted); c.translate(-b.left.toFloat(), -b.top.toFloat())
            LayerExtent.draw(c, l)
            floating = Floating(lifted, Matrix().apply { setTranslate(b.left.toFloat(), b.top.toFloat()) }, l.id, l.name,
                liftedMask = l.mask?.let { LiftedMask(it, b.left, b.top) })
        } else {
            val full = l.pixels.toBitmap()
            val b = sel.bounds
            val lifted = Bitmap.createBitmap(b.width(), b.height(), Bitmap.Config.ARGB_8888)
            val rem = try {
                val c = Canvas(lifted)
                c.drawBitmap(full, -b.left.toFloat(), -b.top.toFloat(), null)
                MaskOps.apply(c, sel.mask, -b.left.toFloat(), -b.top.toFloat())
                MaskOps.apply(Canvas(full), sel.mask, 0f, 0f, PorterDuff.Mode.DST_OUT)
                TiledBitmap.fromBitmap(full)
            } finally {
                full.recycle()
            }
            floating = Floating(lifted, Matrix().apply { setTranslate(b.left.toFloat(), b.top.toFloat()) }, l.id, l.name, remainder = rem)
        }
        publish(); invalidate()
    }

    // ---------------------------------------------------------------- mesh deformation (Warp, Cage)

    /** The lifted pixels deformed by moving the vertices of a grid laid over them. */
    private class Mesh(val src: Bitmap, val gw: Int, val gh: Int, val rest: FloatArray, val verts: FloatArray, val target: Long?, val name: String, val remainder: TiledBitmap?)
    private var mesh: Mesh? = null
    /** Cage points (doc coordinates): where they were placed, and where they are now. */
    @Volatile var cageRest: List<android.graphics.PointF> = emptyList(); private set
    @Volatile var cageNow: List<android.graphics.PointF> = emptyList(); private set
    private var cageWeights: Array<FloatArray?>? = null
    private val meshSeq = java.util.concurrent.atomic.AtomicInteger()

    fun meshBegin(cage: Boolean) = post {
        if (floating != null && floating?.isTransform == false) commitFloatingNow() else floating = null
        val activeLayer = stack.active
        if (activeLayer != null && activeLayer.lockPixels) {
            onMessage?.invoke("The active layer's pixels are locked")
            publish(); invalidate()
            return@post
        }
        liftNow()
        val f = floating ?: run { publish(); invalidate(); return@post }
        val v = FloatArray(9); f.matrix.getValues(v)
        val ox = v[2]; val oy = v[5]
        val w = f.bitmap.width; val h = f.bitmap.height
        val gw = (w / 24).coerceIn(4, if (cage) 48 else 32); val gh = (h / 24).coerceIn(4, if (cage) 48 else 32)
        val rest = FloatArray((gw + 1) * (gh + 1) * 2)
        for (j in 0..gh) for (i in 0..gw) { val k = (j * (gw + 1) + i) * 2; rest[k] = ox + w * i / gw.toFloat(); rest[k + 1] = oy + h * j / gh.toFloat() }
        mesh = Mesh(f.bitmap, gw, gh, rest, rest.copyOf(), f.targetLayerId, f.name, f.remainder)
        cageRest = emptyList(); cageNow = emptyList(); cageWeights = null
    }

    private fun meshRender() {
        val m = mesh ?: return
        var minX = Float.MAX_VALUE; var minY = Float.MAX_VALUE; var maxX = -Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
        for (k in m.verts.indices step 2) {
            val vx = m.verts[k]; val vy = m.verts[k + 1]
            if (!vx.isFinite() || !vy.isFinite()) return
            minX = minOf(minX, vx); maxX = maxOf(maxX, vx); minY = minOf(minY, vy); maxY = maxOf(maxY, vy)
        }
        val spanW = (maxX - minX).coerceAtLeast(1f); val spanH = (maxY - minY).coerceAtLeast(1f)
        val maxSide = 4096f
        val scale = minOf(1f, maxSide / maxOf(spanW, spanH))
        val ow = (spanW * scale).roundToInt().coerceIn(1, 4096); val oh = (spanH * scale).roundToInt().coerceIn(1, 4096)
        val out = Bitmap.createBitmap(ow, oh, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        if (scale != 1f) c.scale(scale, scale)
        c.translate(-minX, -minY)
        c.drawBitmapMesh(m.src, m.gw, m.gh, m.verts, 0, null, 0, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
        val placement = Matrix().apply {
            if (scale != 1f) setScale(spanW / ow, spanH / oh)
            postTranslate(minX, minY)
        }
        floating = Floating(out, placement, m.target, m.name, remainder = m.remainder, deformed = true)
        invalidate()
    }

    /** Re-render only for the newest request, so fast finger movement never queues up work. */
    private fun meshRenderLatest(seq: Int) { if (seq == meshSeq.get()) meshRender() }

    /** Warp: push vertices near (x, y) by (dx, dy), fading out over [radius]. */
    fun meshPush(x: Float, y: Float, dx: Float, dy: Float, radius: Float, strength: Float) {
        val seq = meshSeq.incrementAndGet()
        post {
            val m = mesh ?: return@post
            for (k in m.verts.indices step 2) {
                val d = kotlin.math.hypot(m.verts[k] - x, m.verts[k + 1] - y)
                if (d >= radius) continue
                val t = 1 - d / radius
                val wgt = t * t * strength
                m.verts[k] += dx * wgt; m.verts[k + 1] += dy * wgt
            }
            meshRenderLatest(seq)
        }
    }

    fun cageAdd(x: Float, y: Float) = post {
        if (mesh == null) return@post
        cageRest = cageRest + android.graphics.PointF(x, y); cageNow = cageNow + android.graphics.PointF(x, y)
        cageWeights = null
        invalidate()
    }

    /** Cage: move point [i]; everything inside the cage follows (mean value coordinates). */
    fun cageMove(i: Int, x: Float, y: Float) {
        val seq = meshSeq.incrementAndGet()
        post {
            val m = mesh ?: return@post
            if (i !in cageNow.indices || cageRest.size < 3) return@post
            cageNow = cageNow.toMutableList().also { it[i] = android.graphics.PointF(x, y) }
            val wts = cageWeights ?: Array(m.rest.size / 2) { k -> meanValue(cageRest, m.rest[k * 2], m.rest[k * 2 + 1]) }.also { cageWeights = it }
            for (k in wts.indices) {
                val wv = wts[k] ?: continue
                var nx = 0f; var ny = 0f
                for (c in wv.indices) { nx += wv[c] * cageNow[c].x; ny += wv[c] * cageNow[c].y }
                m.verts[k * 2] = nx; m.verts[k * 2 + 1] = ny
            }
            meshRenderLatest(seq)
        }
    }

    /** Mean value coordinates of (x, y) in [poly], or null when outside (outside doesn't move). */
    private fun meanValue(poly: List<android.graphics.PointF>, x: Float, y: Float): FloatArray? {
        val n = poly.size
        if (n < 3) return null
        val dx = FloatArray(n) { poly[it].x - x }; val dy = FloatArray(n) { poly[it].y - y }
        val r = FloatArray(n) { kotlin.math.hypot(dx[it], dy[it]) }
        // Vertex coincidence: exact weight 1 at that cage vertex.
        for (i in 0 until n) if (r[i] < 1e-4f) return FloatArray(n) { if (it == i) 1f else 0f }
        // Segment coincidence: linear interpolation along the boundary edge (avoids tan(pi/2) blow-up).
        val tanHalf = FloatArray(n)
        for (i in 0 until n) {
            val k = (i + 1) % n
            val cross = dx[i] * dy[k] - dy[i] * dx[k]
            val dot = dx[i] * dx[k] + dy[i] * dy[k]
            val denom = r[i] * r[k] + dot
            if (denom <= 1e-5f * r[i] * r[k]) {
                val t = r[i] / (r[i] + r[k])
                return FloatArray(n) { when (it) { i -> 1f - t; k -> t; else -> 0f } }
            }
            tanHalf[i] = cross / denom
        }
        var inside = false
        var j = n - 1
        for (i in 0 until n) {
            val a = poly[i]; val b = poly[j]
            if ((a.y > y) != (b.y > y) && x < (b.x - a.x) * (y - a.y) / (b.y - a.y) + a.x) inside = !inside
            j = i
        }
        if (!inside) return null
        val w = FloatArray(n)
        var sum = 0f
        for (i in 0 until n) { w[i] = (tanHalf[(i - 1 + n) % n] + tanHalf[i]) / r[i]; sum += w[i] }
        if (!sum.isFinite() || kotlin.math.abs(sum) < 1e-8f) return null
        for (i in 0 until n) w[i] /= sum
        return w
    }

    // ---------------------------------------------------------------- align

    /** Align the active layer's content to the canvas: h/v = 0 start, 1 center, 2 end, -1 keep. */
    fun alignLayer(h: Int, v: Int) = post {
        val s = stack
        val l = s.active ?: return@post
        if (l.isGroup) return@post
        if (l.lockPosition) {
            onMessage?.invoke("“${l.name}” has its position locked")
            return@post
        }
        val b = (if (l.text != null) l.pixels.contentBounds() else LayerExtent.bounds(l)) ?: return@post
        val dx = when (h) { 0 -> -b.left; 1 -> (s.width - b.width()) / 2 - b.left; 2 -> s.width - b.right; else -> 0 }
        val dy = when (v) { 0 -> -b.top; 1 -> (s.height - b.height()) / 2 - b.top; 2 -> s.height - b.bottom; else -> 0 }
        if (dx == 0 && dy == 0) return@post
        val m = Matrix().apply { setTranslate(dx.toFloat(), dy.toFloat()) }
        if (l.text == null && (l.outside.isNotEmpty() || l.bounds != null || l.mask != null)) {
            val (px, outside) = LayerExtent.transform(l, m, s.width, s.height)
            val bounds = l.bounds?.let { m.mapBoundary(it) }?.takeIf { it != Rect(0, 0, s.width, s.height) }
            val clipped = bounds?.let { LayerExtent.clipTo(px, it) } ?: px
            stack = s.replace(l.copy(outside = outside, bounds = bounds, mask = l.mask?.let { transformMask(it, m, s.width, s.height) }))
            replaceLayerPixels(s, l, clipped, "Align Layer")
            return@post
        }
        val out = Bitmap.createBitmap(s.width, s.height, Bitmap.Config.ARGB_8888)
        val tiles = try {
            val c = Canvas(out); c.concat(m)
            Compositor.drawTiles(c, l.pixels, null, null)
            TiledBitmap.fromBitmap(out)
        } finally {
            out.recycle()
        }
        if (l.text != null) stack = s.replace(l.copy(text = l.text.transformedBy(m), mask = l.mask?.let { transformMask(it, m, s.width, s.height) }))
        replaceLayerPixels(s, l, tiles, "Align Layer")
    }

    fun commitFloating(matrix: Matrix, name: String = "Transform") = post {
        floating?.matrix?.set(matrix)
        commitFloatingNow(name)
    }

    /** Move tool: apply [dx], [dy] to the lifted layer and commit — one undo step. */
    fun commitMove(dx: Float, dy: Float) = post {
        val f = floating ?: return@post
        f.matrix.set(f.initial); f.matrix.postTranslate(dx, dy)
        if (dx == 0f && dy == 0f) { floating = null; publish(); invalidate(); return@post }
        commitFloatingNow("Move Layer")
    }

    private suspend fun commitFloatingNow(name: String = "Transform") {
        val f = floating ?: return
        mesh = null; cageRest = emptyList(); cageNow = emptyList()
        val s = stack
        if (f.wholeImage) {
            // Every layer, mask, channel and the selection get the same transform. A pure move keeps
            // the canvas; other transforms resize it to fit the result (like GIMP's "Image" mode).
            val m = Matrix(f.matrix)
            busy("Applying") {
                floating = null
                if (name == "Move Layer") transformAll("Move Image", s.width, s.height, m)
                else {
                    val r = RectF(0f, 0f, s.width.toFloat(), s.height.toFloat()); m.mapRect(r)
                    val b = Rect(); r.roundOut(b)
                    if (b.width() < 1 || b.height() < 1 || b.width().toLong() * b.height() > 100_000_000L) { onMessage?.invoke("The result would be too large"); publish(); invalidate(); return@busy }
                    m.postTranslate(-b.left.toFloat(), -b.top.toFloat())
                    transformAll("$name Image", b.width(), b.height(), m)
                }
            }
            return
        }
        busy("Applying") {
            val target = f.targetLayerId?.let { id -> s.find(id) }?.let { layer ->
                val lifted = f.liftedMask
                if (lifted == null) layer else layer.copy(mask = transformMask(lifted.tiles, lifted.matrix(f.matrix), s.width, s.height))
            }
            if (target != null && target.text != null && f.remainder == null && !f.deformed) {
                // Transforming a text layer keeps it editable: compose the transform into its spec.
                val delta = Matrix().also { f.initial.invert(it); it.postConcat(f.matrix) }
                val newSpec = target.text.transformedBy(delta)
                floating = null
                val layer = target.copy(
                    text = newSpec, pixels = newSpec.renderLayer(s.width, s.height),
                    bounds = target.bounds?.let { delta.mapBoundary(it) },
                )
                stack = s.replaceTransformedLayer(layer, delta)
                record(name, s, extraBytes = s.width.toLong() * s.height * 4)
                return@busy
            }
            val out = Bitmap.createBitmap(s.width, s.height, Bitmap.Config.ARGB_8888)
            try {
                val c = Canvas(out)
                if (target != null) {
                    val keepOld = f.remainder != null
                    if (keepOld) target.bounds?.let { c.clipRect(it) }
                    val fp = Paint().apply { isFilterBitmap = true }
                    f.remainder?.let { Compositor.drawTiles(c, it, null, null) }
                    c.drawBitmap(f.bitmap, f.matrix, fp)
                    floating = null
                    val ss = session?.takeIf { it.bitmap === f.bitmap }
                    // In a direct-transform series the selection, too, is moved from where it started.
                    val moved = if (ss != null) f.selectionMoved(s.copy(selection = ss.selection)) else f.selectionMoved(s)
                    // What lands beyond the canvas is kept (layers can be larger than the image).
                    val delta = Matrix().also { f.initial.invert(it); it.postConcat(f.matrix) }
                    val bounds = if (keepOld) target.bounds else target.bounds?.let { delta.mapBoundary(it) }
                    val area = RectF(0f, 0f, f.bitmap.width.toFloat(), f.bitmap.height.toFloat()).also { f.matrix.mapRect(it) }.let { val r = Rect(); it.roundOut(r); r }
                    val clippedArea = if (keepOld && bounds != null) Rect(area).apply { if (!intersect(bounds)) setEmpty() } else area
                    val fresh = if (clippedArea.isEmpty) emptyMap() else LayerExtent.outsideTiles(clippedArea, s.width, s.height) { cc ->
                        if (keepOld && bounds != null) cc.clipRect(bounds)
                        if (keepOld) for ((k, t) in target.outside) cc.drawBitmap(t, LayerExtent.cx(k) * TILE.toFloat(), LayerExtent.cy(k) * TILE.toFloat(), null)
                        cc.drawBitmap(f.bitmap, f.matrix, fp)
                    }
                    val outside = (if (keepOld) target.outside else emptyMap()) + fresh
                    val layer = target.copy(outside = outside, bounds = bounds, text = null)
                    stack = s.copy(selection = moved).replaceTransformedLayer(layer, delta, moveLinked = !keepOld)
                    val newPixels = TiledBitmap.fromBitmap(out).let { px -> if (!keepOld && bounds != null) LayerExtent.clipTo(px, bounds) else px }
                    replaceLayerPixels(s, target, newPixels, name)
                    if (ss != null) { ss.matrix.set(f.matrix); ss.version = version }
                } else {
                    val fp = Paint().apply { isFilterBitmap = true; isAntiAlias = true }
                    c.drawBitmap(f.bitmap, f.matrix, fp)
                    floating = null
                    val spec = f.text?.withMatrix(f.matrix)
                    // An inserted or pasted image keeps what lies beyond the canvas (layers can be larger than the image).
                    val outside = if (spec != null) emptyMap() else {
                        val area = RectF(0f, 0f, f.bitmap.width.toFloat(), f.bitmap.height.toFloat()).also { f.matrix.mapRect(it) }.let { val r = Rect(); it.roundOut(r); r }
                        LayerExtent.outsideTiles(area, s.width, s.height) { cc -> cc.drawBitmap(f.bitmap, f.matrix, fp) }
                    }
                    val l = Layer(name = uniqueName(spec?.let { textName(it) } ?: f.name), pixels = if (spec != null) spec.renderLayer(s.width, s.height) else TiledBitmap.fromBitmap(out), text = spec, outside = outside)
                    stack = s.insertAbove(s.activeId, l).copy(activeId = l.id)
                    record("Insert ${f.name}", s, extraBytes = 0)
                }
            } finally {
                out.recycle()
            }
        }
    }

    private fun Matrix.mapBoundary(bounds: Rect): Rect {
        val mapped = RectF(bounds)
        mapRect(mapped)
        return Rect().also { mapped.round(it) }
    }

    /** Commit a whole-layer transform to the layer and its unlocked linked peers together. */
    private fun Stack.replaceTransformedLayer(layer: Layer, delta: Matrix, moveLinked: Boolean = true): Stack {
        if (!layer.linked || !moveLinked) return replace(layer)
        return copy(layers = Stack.mapTree(layers) { peer ->
            when {
                peer.id == layer.id -> layer
                !peer.linked || peer.isGroup || peer.lockPosition -> peer
                else -> {
                    val (pixels, outside) = LayerExtent.transform(peer, delta, width, height)
                    peer.copy(
                        pixels = pixels, outside = outside, bounds = peer.bounds?.let { delta.mapBoundary(it) },
                        mask = peer.mask?.let { transformMask(it, delta, width, height) },
                        text = peer.text?.transformedBy(delta),
                    )
                }
            }
        })
    }

    private fun Floating.selectionMoved(s: Stack): Selection? {
        val sel = s.selection ?: return null
        if (remainder == null) return sel
        val m = Matrix(matrix); m.preTranslate(-sel.bounds.left.toFloat(), -sel.bounds.top.toFloat())
        val dst = Bitmap.createBitmap(s.width, s.height, Bitmap.Config.ALPHA_8)
        Canvas(dst).drawBitmap(sel.mask, m, Paint().apply { isFilterBitmap = true })
        return Selection.fromMask(dst).also { if (it == null) dst.recycle() }
    }

    fun cancelFloating() = post {
        floating = null
        mesh = null; cageRest = emptyList(); cageNow = emptyList()
        publish(); invalidate()
    }

    // ---------------------------------------------------------------- export

    suspend fun flattened(background: Int? = null): Bitmap = withContext(dispatcher) { Compositor.flatten(stack, background) }

    /**
     * The active layer (or group) by itself, canvas-sized: with its mask and effects, but whatever its
     * opacity, blend mode and visibility, and without the layers around it.
     */
    suspend fun layerImage(background: Int? = null): Bitmap = withContext(dispatcher) { Compositor.flatten(activeAlone(stack), background) }

    private fun activeAlone(s: Stack): Stack =
        s.copy(layers = listOfNotNull(s.active?.copy(visible = true, opacity = 1f, mode = LayerMode.NORMAL)))

    /** Sticker exports use the current selection as a transparent cutout when present. */
    suspend fun stickerImage(): Bitmap = withContext(dispatcher) {
        val s = stack
        val flat = Compositor.flatten(s)
        val selection = s.selection ?: return@withContext flat
        val b = selection.bounds
        val out = Bitmap.createBitmap(b.width(), b.height(), Bitmap.Config.ARGB_8888)
        Canvas(out).apply {
            translate(-b.left.toFloat(), -b.top.toFloat())
            drawBitmap(flat, 0f, 0f, null)
            MaskOps.apply(this, selection.mask, 0f, 0f)
        }
        flat.recycle()
        out
    }

    /**
     * The pixels inside the selection (transparent outside it) of the visible image, or with
     * [layerOnly] of the active layer by itself (see [layerImage]), scaled down to at most
     * [maxSide] px across, and the selection's bounds; null without a selection.
     */
    suspend fun selectionCutout(maxSide: Int, layerOnly: Boolean = false): Pair<Bitmap, Rect>? = withContext(dispatcher) {
        val s = stack
        val sel = s.selection ?: return@withContext null
        val b = sel.bounds
        val out = Bitmap.createBitmap(b.width(), b.height(), Bitmap.Config.ARGB_8888)
        val flat = Compositor.flatten(if (layerOnly) activeAlone(s) else s, region = b)
        try {
            Canvas(out).apply {
                translate(-b.left.toFloat(), -b.top.toFloat())
                drawBitmap(flat, b.left.toFloat(), b.top.toFloat(), null)
                MaskOps.apply(this, sel.mask, 0f, 0f)
            }
        } finally {
            flat.recycle()
        }
        val k = maxSide / maxOf(b.width(), b.height()).toFloat()
        if (k >= 1f) return@withContext out to Rect(b)
        Bitmap.createScaledBitmap(out, maxOf(1, (b.width() * k).roundToInt()), maxOf(1, (b.height() * k).roundToInt()), true).also { out.recycle() } to Rect(b)
    }

    private fun copyStackSnapshot(s: Stack): Stack =
        s.copy(layers = Stack.mapTree(s.layers) { it.copy(pixels = it.pixels.copy(), mask = it.mask?.copy()) })

    suspend fun snapshot(parked: ParkedDocument? = null): Stack = withContext(dispatcher) {
        // Tiles are copy-on-write, so a shallow copy of each layer's tile array is a consistent snapshot.
        copyStackSnapshot(parked?.stack ?: stack)
    }

    /** The undo state to save for the current document or [parked]; null if there's none. */
    internal suspend fun historySnapshot(parked: ParkedDocument? = null): HistorySnapshot? = withContext(dispatcher) {
        if (parked != null) HistoryStore.capture(parked.stack, parked.history, parked.version) else HistoryStore.capture(stack, history, version)
    }

    /** Atomically captures snapshot, version, thumbnail and history on the engine thread. */
    internal suspend fun captureSaveData(maxDim: Int, parked: ParkedDocument? = null, skipVersion: Long = Long.MIN_VALUE): SaveData? = withContext(dispatcher) {
        val curVersion = parked?.version ?: version
        if (curVersion == skipVersion) return@withContext null
        val src = parked?.stack ?: stack
        val snap = copyStackSnapshot(src)
        val hist = if (parked != null) HistoryStore.capture(parked.stack, parked.history, parked.version)
            else HistoryStore.capture(stack, history, version)
        val thumb = Compositor.thumbnail(snap, maxDim)
        SaveData(snap, curVersion, thumb, hist)
    }

    /** A small picture of the current document, or of [parked], at most [maxDim] pixels across. */
    suspend fun thumbnail(maxDim: Int, parked: ParkedDocument? = null): Bitmap = withContext(dispatcher) { Compositor.thumbnail(parked?.stack ?: stack, maxDim) }

    fun shutdown() {
        if (Compositor.displayPixels === displayFn) Compositor.displayPixels = null
        scope.coroutineContext[Job]?.cancel()
        executor.shutdown()
    }
}
