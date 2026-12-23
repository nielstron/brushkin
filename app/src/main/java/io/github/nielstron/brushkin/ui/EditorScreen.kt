package io.github.nielstron.brushkin.ui

import androidx.compose.material.icons.rounded.Save

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.boundsInParent
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitVerticalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.verticalDrag
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Redo
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.rounded.OpenInFull
import androidx.compose.material.icons.rounded.CloseFullscreen
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ContentCut
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.IosShare
import androidx.compose.material.icons.rounded.AddPhotoAlternate
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.Menu
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import io.github.nielstron.brushkin.engine.SelectMode
import io.github.nielstron.brushkin.store.StoreIntegration
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

class CanvasHolder { var view: CanvasView? = null }

@Composable
fun EditorScreen(vm: EditorViewModel, files: FileActions, store: StoreIntegration) {
    val practice = vm.practiceEditor
    val displayed = practice ?: vm
    key(displayed) {
        val editorTour = displayed.liveTour.takeIf { displayed.sheet == Sheet.NONE && displayed.dialog != "save" }
        TourHost(editorTour, vm::dismissGuidedTour, Modifier.fillMaxSize()) {
            EditorWorkspace(displayed, files.takeIf { practice == null }, store, vm::dismissGuidedTour)
        }
    }
}

@Composable
private fun EditorWorkspace(vm: EditorViewModel, files: FileActions?, store: StoreIntegration, onDismissTour: () -> Unit) {
    val info by vm.engine.info.collectAsState()
    val busy by vm.engine.busy.collectAsState()
    val holder = remember { CanvasHolder() }
    val tour = vm.liveTour
    BackHandler(enabled = tour != null && vm.sheet == Sheet.NONE && vm.dialog != "save", onBack = onDismissTour)
    LaunchedEffect(tour, vm.sheet, vm.dialog, vm.tool, info) { tour?.observe(vm, info) }
    androidx.compose.runtime.DisposableEffect(holder) { vm.canvas = holder; onDispose { vm.canvas = null } }
    var adSpace by remember { androidx.compose.runtime.mutableIntStateOf(0) }
    var viewVersion by remember { androidx.compose.runtime.mutableIntStateOf(0) }
    val snack = remember { SnackbarHostState() }
    LaunchedEffect(Unit) { vm.messages.collect { snack.showSnackbar(it) } }
    LaunchedEffect(vm.exportedImage) {
        vm.exportedImage?.let { result ->
            snack.currentSnackbarData?.dismiss()
            if (snack.showSnackbar("Image exported", actionLabel = "Open", withDismissAction = true,
                duration = androidx.compose.material3.SnackbarDuration.Indefinite) == androidx.compose.material3.SnackbarResult.ActionPerformed) {
                files?.openExport(result.uri, result.mime)
            }
            vm.exportedImage = null
        }
    }
    if (vm.startupLoading) {
        Box(Modifier.fillMaxSize().background(Ui.ground), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
                CircularProgressIndicator(color = Ui.accent)
                Text("Loading image…", color = Ui.text)
            }
        }
        return
    }
    val issue = vm.imageIssue
    LaunchedEffect(issue) {
        if (issue != null) {
            snack.currentSnackbarData?.dismiss()
            val result = snack.showSnackbar(
                if (issue.noAccess) issue.message else "${issue.message} Report by email with the original file attached.",
                actionLabel = if (issue.noAccess) "Choose file" else "Report bug",
                withDismissAction = true,
                duration = androidx.compose.material3.SnackbarDuration.Indefinite,
            )
            if (vm.imageIssue === issue) vm.imageIssue = null
            if (result == androidx.compose.material3.SnackbarResult.ActionPerformed) when {
                !issue.noAccess -> files?.reportImageIssue(issue)
                issue.verb == "open" -> files?.openProject() // The file picker: images, projects and PDFs.
                else -> files?.pickImageLayerFile()
            }
        }
    }
    // Pause the GL thread with the activity so it doesn't render (or hold the GPU) in the background.
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    androidx.compose.runtime.DisposableEffect(lifecycle) {
        val obs = androidx.lifecycle.LifecycleEventObserver { _, e ->
            val glView = holder.view?.gl?.view
            when (e) {
                androidx.lifecycle.Lifecycle.Event.ON_PAUSE -> glView?.onPause()
                androidx.lifecycle.Lifecycle.Event.ON_RESUME -> glView?.onResume()
                else -> {}
            }
        }
        lifecycle.addObserver(obs)
        onDispose { lifecycle.removeObserver(obs) }
    }
    // Tool-dependent overlays (paths, clone source, crop) must redraw when the tool changes.
    LaunchedEffect(vm.tool, vm.pathVersion, vm.cloneSource, vm.perspPlane, vm.perspEditing) { holder.view?.invalidate() }

    BoxWithConstraints(Modifier.fillMaxSize().background(Ui.ground)) {
        val landscape = maxWidth > maxHeight
        val roomy = maxWidth >= 600.dp
        val narrowBar = maxWidth < 420.dp
        val nameFits = maxWidth >= 380.dp
        val density = LocalDensity.current
        val safeInsets = WindowInsets.safeDrawing
        // Reading the keyboard inset here would recompose the whole editor on every frame of its
        // animation. Bars and cutouts give the same top, left and right; the keyboard only adds bottom.
        val barInsets = WindowInsets.systemBars.union(WindowInsets.displayCutout)
        val safeTop = with(density) { barInsets.getTop(this).toDp() }
        val safeLeft = with(density) { barInsets.getLeft(this, androidx.compose.ui.unit.LayoutDirection.Ltr).toDp() }
        val safeRight = with(density) { barInsets.getRight(this, androidx.compose.ui.unit.LayoutDirection.Ltr).toDp() }
        var bottomBarHeight by remember(landscape) { androidx.compose.runtime.mutableIntStateOf(0) }
        val bottomSpace = if (bottomBarHeight == 0) (if (landscape) 104.dp else 180.dp)
            else with(density) { bottomBarHeight.toDp() }
        val topSpace = safeTop + (76 + adSpace + if (vm.showRulers) 18 else 0).dp
        val hasSliders = vm.strokeTool.paint != null && !info.floating
        val sliderStart = if (vm.showRulers) 26.dp else 10.dp
        val contentBounds = with(density) {
            android.graphics.RectF(
                (safeLeft + if (landscape && hasSliders) sliderStart + 108.dp else 24.dp).toPx(),
                topSpace.toPx(), (maxWidth - safeRight - 24.dp).toPx(),
                (maxHeight - bottomSpace - 12.dp).toPx(),
            )
        }
        AndroidView(
            factory = { ctx ->
                val canvasView = CanvasView(ctx, vm).also {
                    holder.view = it
                    it.onViewChanged = { viewVersion++ }
                    vm.restoreCanvasView(it)
                }
                android.widget.FrameLayout(ctx).apply {
                    // Linear-light GPU rendering when OpenGL ES 3 is available; the canvas view on
                    // top handles input and overlays. Without GLES3 it draws the document itself.
                    val es3 = (ctx.getSystemService(android.content.Context.ACTIVITY_SERVICE) as android.app.ActivityManager)
                        .deviceConfigurationInfo.reqGlEsVersion >= 0x30000
                    if (es3) {
                        val renderer = GlRenderer(vm.engine)
                        val glView = android.opengl.GLSurfaceView(ctx).apply {
                            setEGLContextClientVersion(3)
                            setEGLConfigChooser(8, 8, 8, 8, 0, 0)
                            preserveEGLContextOnPause = true
                            setRenderer(renderer)
                            renderMode = android.opengl.GLSurfaceView.RENDERMODE_WHEN_DIRTY
                        }
                        addView(glView)
                        canvasView.gl = CanvasView.Gl(glView, renderer)
                    }
                    addView(canvasView)
                    addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                        val space = canvasView.adSpaceDp
                        val inset = if (space > 0) ((76 + space) * v.resources.displayMetrics.density).toInt() +
                            (androidx.core.view.ViewCompat.getRootWindowInsets(v)?.getInsets(androidx.core.view.WindowInsetsCompat.Type.statusBars())?.top ?: 0) else 0
                        v.clipBounds = if (inset > 0) android.graphics.Rect(0, inset, v.width, v.height) else null
                    }
                }
            },
            modifier = Modifier.fillMaxSize(),
            update = { frame ->
                holder.view?.adSpaceDp = adSpace
                holder.view?.contentBounds = if (bottomBarHeight > 0) contentBounds else null
                // Clip the drawing surface, without changing document or overlay coordinates.
                val inset = if (adSpace > 0) ((76 + adSpace) * frame.resources.displayMetrics.density).toInt() +
                    (androidx.core.view.ViewCompat.getRootWindowInsets(frame)?.getInsets(androidx.core.view.WindowInsetsCompat.Type.statusBars())?.top ?: 0) else 0
                frame.clipBounds = if (inset > 0) android.graphics.Rect(0, inset, frame.width, frame.height) else null
            },
        )

        if (tour != null) holder.view?.let { TourCanvasTargets(tour, it, { viewVersion }, vm.engine.stack.selection?.bounds) }
        LaunchedEffect(tour != null) { if (tour != null) adSpace = 0 }
        if (tour == null) {
            store.Banner(Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(top = 76.dp),
                covered = vm.showMenu || vm.dialog != null || vm.sheet != Sheet.NONE || vm.tabs.switcherOpen) { adSpace = it }
        }

        // Top bar
        Row(
            Modifier.windowInsetsPadding(safeInsets.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)).padding(12.dp).fillMaxWidth().height(52.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            // Narrow phones need the room for the name.
            val barButton = if (narrowBar) Modifier.size(44.dp, 48.dp) else Modifier
            val barGroup = Modifier.clip(RoundedCornerShape(16.dp)).background(Ui.panel.copy(alpha = 0.94f)).border(1.dp, Ui.border, RoundedCornerShape(16.dp))
            Row(Modifier.weight(1f).fillMaxHeight().then(barGroup).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { vm.showMenu = true }, enabled = files != null, modifier = barButton) { Icon(Icons.Rounded.Menu, "Menus and commands", tint = Ui.text) }
                // Large screens show every tab here; phones show the current image's name, and swiping it changes tabs.
                if (roomy) TabStrip(vm.tabs, Modifier.weight(1f)) { vm.dialog = "rename-tab:${it.id}" }
                // Without room for a useful part of the name it stays blank, still there to tap and swipe.
                else Text(
                    if (nameFits) tabTitle(info.name) else "", color = Ui.text, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.MiddleEllipsis,
                    modifier = Modifier.weight(1f).padding(start = 2.dp).swipeBetweenTabs(vm.tabs).clickable(onClickLabel = "Rename image") { vm.dialog = "rename-tab:${vm.tabs.active.id}" },
                )
            }
            Row(Modifier.fillMaxHeight().then(barGroup).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                // A long press on either lists the history to jump to any step.
                val history = { vm.sheet = Sheet.HISTORY }
                HistoryButton(Icons.AutoMirrored.Rounded.Undo, "Undo", info.canUndo, barButton, history) { vm.engine.undo() }
                HistoryButton(Icons.AutoMirrored.Rounded.Redo, "Redo", info.canRedo, barButton, history) { vm.engine.redo() }
                IconButton(onClick = { files?.share() }, enabled = files != null, modifier = barButton) { Icon(Icons.Rounded.IosShare, "Share", tint = Ui.text) }
                IconButton(onClick = { vm.dialog = "save" }, enabled = files != null || tour?.step == TourStep.SAVE, modifier = barButton.tourTarget(TourTarget.SAVE)) { Icon(Icons.Rounded.Save, "Save", tint = Ui.text) }
            }
            // Its own tile, so it stays readable over the image.
            TabCountButton(vm.tabs, Modifier.size(48.dp, 52.dp).then(barGroup))
        }

        // Selection and clipboard: Cut and Copy, and a chevron with the rest; × on the selection deselects.
        // Deleting pixels stays on the Del key and Edit → Clear.
        var selectionBar by remember { mutableStateOf<androidx.compose.ui.geometry.Rect?>(null) }
        if ((info.hasSelection || vm.clipHasImage) && !info.floating) {
            var menu by remember { mutableStateOf(false) }
            Row(
                Modifier.align(Alignment.TopEnd).statusBarsPadding().padding(top = (adSpace + if (vm.showRulers) 94 else 72).dp, end = 12.dp)
                    .onGloballyPositioned { selectionBar = it.boundsInParent() }
                    .clip(RoundedCornerShape(14.dp)).background(Ui.panel.copy(alpha = 0.94f))
                    .border(1.dp, Ui.border, RoundedCornerShape(14.dp)),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (info.hasSelection) {
                    IconButton(onClick = { vm.copy(cut = true) }) { Icon(Icons.Rounded.ContentCut, "Cut", tint = Ui.text) }
                    IconButton(onClick = { vm.copy() }) { Icon(Icons.Rounded.ContentCopy, "Copy", tint = Ui.text) }
                    Box(Modifier.width(1.dp).height(24.dp).background(Ui.border))
                }
                Box {
                    IconButton(onClick = { menu = true }) { Icon(Icons.Rounded.ExpandMore, if (info.hasSelection) "Selection actions" else "Paste", tint = Ui.text) }
                    androidx.compose.material3.DropdownMenu(menu, { menu = false }, containerColor = Ui.panel) {
                        @Composable
                        fun Item(label: String, icon: ImageVector, run: () -> Unit) = androidx.compose.material3.DropdownMenuItem(
                            text = { Text(label, color = Ui.text) }, leadingIcon = { Icon(icon, null, tint = Ui.text) }, onClick = { menu = false; run() },
                        )
                        if (vm.clipHasImage) {
                            Item("Paste as new layer", Icons.Rounded.ContentPaste) { vm.paste() }
                            Item("Paste as new tab", Icons.Rounded.ContentPaste) { vm.pasteAsNewTab() }
                        }
                        if (info.hasSelection) {
                            Item("Invert selection", ToolIcons.fuzzy) { vm.engine.selectInvert() }
                            Item("Grow selection…", Icons.Rounded.OpenInFull) { vm.dialog = "grow" }
                            Item("Shrink selection…", Icons.Rounded.CloseFullscreen) { vm.dialog = "shrink" }
                            Item("Crop to selection", ToolIcons.crop) { vm.engine.cropToSelection() }
                        }
                    }
                }
            }
        } else selectionBar = null
        if (info.hasSelection && !info.floating) holder.view?.let { view ->
            DeselectBadge(vm, view, { viewVersion }, info.version, selectionBar, topSpace, bottomSpace)
        }

        androidx.compose.runtime.LaunchedEffect(vm.showGrid, vm.gridSize, vm.showRulers, vm.symmetryKind, vm.symmetrySegments) { holder.view?.invalidate() }
        // Sticker tool: redraw the preview when the selection or the look changes (restarting drops stale work).
        androidx.compose.runtime.LaunchedEffect(vm.tool, info.version, info.hasSelection, info.floating, vm.stickerOutline, vm.stickerColor, vm.stickerShadow, vm.aiWholeImage) {
            if (vm.tool != Tool.STICKER && vm.stickerPreview == null) return@LaunchedEffect
            kotlinx.coroutines.delay(30)
            vm.refreshStickerPreview()
            holder.view?.invalidate()
        }

        // Side sliders for size and opacity, within reach of the holding thumb.
        if (hasSliders) {
            if (landscape) {
                val labelsAndSpacing = with(density) { 28.sp.toDp() } + 36.dp
                val sliderHeight = (maxHeight - topSpace - bottomSpace - labelsAndSpacing).coerceIn(48.dp, 130.dp)
                Box(Modifier.fillMaxSize().padding(top = topSpace, bottom = bottomSpace)) {
                    SideSliders(vm, Modifier.align(Alignment.CenterStart).padding(start = safeLeft + sliderStart),
                        sideBySide = true, sliderHeight = sliderHeight)
                }
            } else SideSliders(vm, Modifier.align(Alignment.CenterStart).padding(start = sliderStart))
        }
        // Picking an object: whether taps add to it or take away from it, apart from the chips below.
        if (vm.tool.picksObjects && vm.objPoints.isNotEmpty()) {
            ObjectSidePanel(vm, holder, Modifier.align(Alignment.CenterStart).padding(start = if (vm.showRulers) 26.dp else 10.dp))
        }

        val actions: @Composable () -> Unit = {
            if (info.floating && !(vm.tool.directTransform && info.floatingIsTransform) && !vm.navigating) {
                val lifted = vm.tool.confirmTransform && info.floatingIsTransform
                if (lifted) Row(Modifier.padding(bottom = 8.dp).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (vm.tool != Tool.WARP && vm.tool != Tool.CAGE) TargetChips(!vm.transformWhole) { vm.changeTransformTarget(!it) }
                    if (vm.tool == Tool.SCALE) Chip("Keep ratio", vm.keepRatio) { vm.keepRatio = !vm.keepRatio }
                    if (vm.tool == Tool.MOVE) Chip("Snap 15°", vm.snapRotation) { vm.snapRotation = !vm.snapRotation }
                    when (vm.tool) {
                        Tool.SHEAR -> Text("Drag sideways or up and down", color = Ui.muted, fontSize = 13.sp, modifier = Modifier.padding(8.dp))
                        Tool.PERSPECTIVE -> Text("Drag the corners", color = Ui.muted, fontSize = 13.sp, modifier = Modifier.padding(8.dp))
                        Tool.TRANSFORM_3D -> Text("Drag to tilt", color = Ui.muted, fontSize = 13.sp, modifier = Modifier.padding(8.dp))
                        Tool.HANDLE -> Text("Tap to add up to 4 handles, drag to transform", color = Ui.muted, fontSize = 13.sp, modifier = Modifier.padding(8.dp))
                        Tool.WARP -> Text("Push pixels with your finger", color = Ui.muted, fontSize = 13.sp, modifier = Modifier.padding(8.dp))
                        Tool.CAGE -> Text("Tap to place the cage, then drag its points", color = Ui.muted, fontSize = 13.sp, modifier = Modifier.padding(8.dp))
                        else -> {}
                    }
                }
                val relift = { vm.handles.clear(); if (vm.tool == Tool.WARP || vm.tool == Tool.CAGE) vm.engine.meshBegin(vm.tool == Tool.CAGE) else vm.engine.liftActive(vm.transformWhole) }
                ConfirmBar(if (lifted) "Apply" else "Place", onCancel = { vm.engine.cancelFloating(); if (vm.tool.confirmTransform) relift() }) {
                    vm.engine.floating?.let { f -> vm.engine.commitFloating(android.graphics.Matrix(f.matrix), vm.tool.label) }
                    // Stay in the tool, ready for the next adjustment.
                    if (vm.tool.confirmTransform) relift()
                }
            }
            else if (vm.tool == Tool.CROP && vm.cropRect != null) ConfirmBar("Crop", onCancel = { vm.cropRect = null; holder.view?.invalidate() }) {
                vm.cropRect?.let { r ->
                    val rect = android.graphics.Rect(r.left.roundToInt(), r.top.roundToInt(), r.right.roundToInt(), r.bottom.roundToInt())
                    if (vm.cropLayer) vm.engine.setLayerBoundary(rect) else vm.engine.crop(rect)
                }
                vm.cropRect = null
            }
            else {
                val editingMask = info.layers.firstOrNull { it.id == info.activeId }?.editMask == true
                if (editingMask) Row(Modifier.padding(bottom = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Chip("Editing mask", true) { vm.engine.setEditMask(info.activeId, false) }
                    Chip("Hide (black)", vm.fg == android.graphics.Color.BLACK) { vm.fg = android.graphics.Color.BLACK }
                    Chip("Reveal (white)", vm.fg == android.graphics.Color.WHITE) { vm.fg = android.graphics.Color.WHITE }
                }
                if (vm.favorites.isNotEmpty()) FavoriteBar(vm)
                ContextChips(vm, info.hasSelection, holder)
                if (vm.tool == Tool.STICKER && info.hasSelection) StickerBar(vm)
            }
        }
        // Same placement as safeDrawing padding, but the measured height leaves out the keyboard,
        // which the menu, text and filter panels sit above on their own.
        val bottomModifier = Modifier.align(Alignment.BottomCenter)
            .windowInsetsPadding(WindowInsets.ime.exclude(barInsets).only(WindowInsetsSides.Bottom))
            .onSizeChanged { bottomBarHeight = it.height }
            .windowInsetsPadding(barInsets.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))
            .padding(horizontal = 12.dp, vertical = 12.dp)
        if (landscape) {
            Row(bottomModifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.Bottom) {
                Column(Modifier.weight(1f)) { actions() }
                Box(Modifier.width(300.dp)) { Dock(vm, info.layers.size) }
            }
        } else {
            Column(bottomModifier) {
                actions()
                Spacer(Modifier.height(10.dp))
                Dock(vm, info.layers.size)
            }
        }

        TabSwitcher(vm.tabs) { vm.dialog = "rename-tab:${it.id}" }

        BusyBanner(vm, busy, adSpace, Modifier.align(Alignment.TopCenter))

        SnackbarHost(snack, Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = 150.dp))
        TabUndoBar(vm.tabs, Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = if (vm.tabs.switcherOpen) 16.dp else 150.dp))

        TextOverlay(vm, holder) { viewVersion }
        Sheets(vm, info, files, onDismissTour)
        if (files != null) {
            if (vm.showMenu) MenuScreen(vm, info, files, holder) { store.commands }
            Dialogs(vm, info, files)
            store.PurchaseDialog()
        } else if (vm.dialog == "save" && tour != null) {
            SaveMenuDialog(close = { vm.dialog = null }, tour = tour, onDismissTour = onDismissTour)
        }
    }
}

@Composable
private fun BusyBanner(vm: EditorViewModel, busy: String?, adSpace: Int, modifier: Modifier = Modifier) {
    val effectsComputing by io.github.nielstron.brushkin.engine.Effects.computing.collectAsState()
    val anyBusy = vm.importStatus ?: vm.exportStatus ?: busy ?: vm.mlBusy ?: if (effectsComputing) "Computing effects" else null
    if (anyBusy == null) return
    val progress by vm.engine.progress.collectAsState()
    // Full-width card: what's happening, and a bar that fills when the progress is known.
    Column(
        modifier.statusBarsPadding().padding(top = (76 + adSpace).dp).padding(horizontal = 16.dp).fillMaxWidth()
            .clip(RoundedCornerShape(16.dp)).background(Ui.panel).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        val canCancel = vm.importStatus == null && vm.exportStatus == null && (vm.engine.cancellable.collectAsState().value || (busy == null && vm.mlBusy != null))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("$anyBusy…", color = Ui.text, fontSize = 13.sp, modifier = Modifier.weight(1f))
            if (canCancel) Icon(Icons.Rounded.Close, "Cancel", tint = Ui.text,
                modifier = Modifier.clip(CircleShape).clickable { vm.cancelWork() }.padding(4.dp).size(20.dp))
        }
        val p = progress.takeIf { busy != null && vm.importStatus == null && vm.exportStatus == null }
        val mod = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp))
        if (p != null) LinearProgressIndicator(progress = { p }, modifier = mod, color = Ui.accent, trackColor = Ui.panel2, drawStopIndicator = {})
        else LinearProgressIndicator(modifier = mod, color = Ui.accent, trackColor = Ui.panel2)
    }
}

/** Undo or redo; a long press opens the history (also when there's nothing to undo or redo). */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun HistoryButton(icon: ImageVector, label: String, enabled: Boolean, modifier: Modifier, onLongClick: () -> Unit, onClick: () -> Unit) = Box(
    modifier.size(48.dp).clip(CircleShape)
        .combinedClickable(onClickLabel = label, onLongClickLabel = "Undo history", onLongClick = onLongClick) { if (enabled) onClick() },
    contentAlignment = Alignment.Center,
) { Icon(icon, label, tint = if (enabled) Ui.text else Ui.muted.copy(alpha = 0.5f)) }

@Composable
private fun ConfirmBar(label: String, onCancel: () -> Unit, onApply: () -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            Modifier.weight(1f).height(48.dp).clip(RoundedCornerShape(14.dp)).background(Ui.panel).border(1.dp, Ui.border, RoundedCornerShape(14.dp)).clickable(onClick = onCancel),
            horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically,
        ) { Icon(Icons.Rounded.Close, null, tint = Ui.text); Spacer(Modifier.width(6.dp)); Text("Cancel", color = Ui.text) }
        Row(
            Modifier.weight(1f).height(48.dp).clip(RoundedCornerShape(14.dp)).background(Ui.accent).clickable(onClick = onApply),
            horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically,
        ) { Icon(Icons.Rounded.Check, null, tint = Ui.onAccent); Spacer(Modifier.width(6.dp)); Text(label, color = Ui.onAccent, fontWeight = FontWeight.SemiBold) }
    }
}

@Composable
private fun ContextChips(vm: EditorViewModel, hasSelection: Boolean, holder: CanvasHolder? = null) {
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        val t = vm.tool
        val quickMask = vm.engine.info.collectAsState().value.quickMask
        if (quickMask) Chip("Quick mask", true) { vm.engine.quickMaskToggle() }
        if (vm.pipette) {
            Text("Touch the image to pick a color", color = Ui.text, fontSize = 13.sp, modifier = Modifier.align(Alignment.CenterVertically).padding(horizontal = 4.dp))
            Box(
                Modifier.size(40.dp).clip(CircleShape).background(Ui.panel).border(1.dp, Ui.border, CircleShape)
                    .clickable(onClickLabel = "Cancel") { vm.pipette = false; vm.sheet = Sheet.COLOR },
                contentAlignment = Alignment.Center,
            ) { Icon(Icons.Rounded.Close, "Cancel", tint = Ui.text, modifier = Modifier.size(20.dp)) }
        } else when {
            vm.navigating -> Chip("Reset view", false) { holder?.view?.fit() }
            t == Tool.PERSPECTIVE_CLONE -> {
                Chip("Modify plane", vm.perspEditing) { vm.perspEditing = true; holder?.view?.invalidate() }
                Chip("Clone", !vm.perspEditing) { vm.perspEditing = false; holder?.view?.invalidate() }
                if (!vm.perspEditing) Chip(if (vm.cloneSource == null) "Set source" else "New source", vm.settingSource, ToolIcons.target) { vm.settingSource = !vm.settingSource }
            }
            t == Tool.CLONE || t == Tool.HEAL -> {
                Chip(if (vm.cloneSource == null) "Set source" else "New source", vm.settingSource, ToolIcons.target) { vm.settingSource = !vm.settingSource }
                Chip("Line", vm.lineMode, ToolIcons.line) { vm.lineMode = !vm.lineMode }
                if (vm.settingSource) Text("Tap the spot to copy from", color = Ui.muted, fontSize = 12.sp, modifier = Modifier.align(Alignment.CenterVertically))
            }
            t == Tool.DODGE_BURN -> {
                Chip("Dodge", !vm.altEffect) { vm.altEffect = false }
                Chip("Burn", vm.altEffect) { vm.altEffect = true }
            }
            t == Tool.BLUR_SHARPEN -> {
                Chip("Blur", !vm.altEffect) { vm.altEffect = false }
                Chip("Sharpen", vm.altEffect) { vm.altEffect = true }
            }
            t.supportsPickMode -> {
                if (t.paint != null) Chip("Line", vm.lineMode, ToolIcons.line) { vm.lineMode = !vm.lineMode }
                Chip("Pick", vm.pickMode, ToolIcons.picker) { vm.pickMode = !vm.pickMode }
                if (t.paint != null && t != Tool.ERASER && t != Tool.SMUDGE) Chip("Erase", vm.eraseToggle, ToolIcons.eraser) { vm.eraseToggle = !vm.eraseToggle }
                if (t == Tool.BUCKET) Chip("Fill selection", vm.fillWholeSelection) { vm.fillWholeSelection = !vm.fillWholeSelection }
            }
            t == Tool.STICKER -> StickerChips(vm, hasSelection)
            t.isSelect -> {
                if (t == Tool.OBJECT_SELECT) ObjectChips(vm, holder, removeChip = hasSelection)
                if (t != Tool.OBJECT_SELECT || vm.objPoints.isEmpty())
                    for (m in SelectMode.entries) Chip(m.name.lowercase().replaceFirstChar { it.uppercase() }, vm.selectMode == m) { vm.selectMode = m }
                if (t == Tool.SCISSORS) {
                    androidx.compose.runtime.LaunchedEffect(vm.scissorsVersion) { holder?.view?.invalidate() }
                    Chip("Close & select", false) { vm.scissorsClose() }
                    Chip("Undo point", false) { vm.scissorsUndo(); holder?.view?.invalidate() }
                    Chip("Clear", false) { vm.scissorsClear(); holder?.view?.invalidate() }
                }
                if (!quickMask) Chip("Quick mask", false) { vm.engine.quickMaskToggle() }
            }
            t == Tool.REMOVE_OBJECT -> {
                if (hasSelection) Chip("Remove", true) { vm.removeObject() }
                ObjectChips(vm, holder, removeChip = false)
                if (!hasSelection) Text("Tap the object to remove", color = Ui.muted, fontSize = 13.sp, modifier = Modifier.align(Alignment.CenterVertically).padding(horizontal = 4.dp))
            }
            t == Tool.PATHS -> {
                @Suppress("UNUSED_EXPRESSION") vm.pathVersion
                Chip("To selection", false) { vm.pathToSelection() }
                Chip("Stroke with ${vm.lastPaintTool.label.lowercase()}", false) { vm.strokePath() }
                Chip(if (vm.path.closed) "Open" else "Close", vm.path.closed) { vm.path.closed = !vm.path.closed; vm.pathVersion++; holder?.view?.invalidate() }
                Chip("Clear", false) { vm.path.clear(); vm.pathVersion++; holder?.view?.invalidate() }
            }
            t.directTransform -> {
                val name = vm.engine.info.collectAsState().value.let { i -> i.layers.firstOrNull { it.id == i.activeId }?.name ?: "" }
                val what = if (vm.transformWhole) "the image" else if (hasSelection) "the selection on “$name”" else "“$name”"
                TargetChips(!vm.transformWhole) { vm.changeTransformTarget(!it) }
                if (t == Tool.SCALE) Chip("Keep ratio", vm.keepRatio) { vm.keepRatio = !vm.keepRatio }
                Text(
                    when (t) {
                        Tool.SCALE -> "Drag a corner to scale, inside to move"
                        Tool.SHEAR -> "Drag sideways or up and down to shear"
                        Tool.TRANSFORM_3D -> "Drag to tilt"
                        else -> "Drag inside to move, outside to rotate"
                    },
                    color = Ui.muted, fontSize = 13.sp, modifier = Modifier.padding(8.dp), maxLines = 1,
                )
            }
            t == Tool.ALIGN -> {
                for ((label, hv) in listOf("Left" to (0 to -1), "Center" to (1 to -1), "Right" to (2 to -1), "Top" to (-1 to 0), "Middle" to (-1 to 1), "Bottom" to (-1 to 2))) {
                    Chip(label, false) { vm.engine.alignLayer(hv.first, hv.second) }
                }
            }
            t == Tool.FLIP -> {
                TargetChips(!vm.transformWhole) { vm.transformWhole = !it }
                Chip("Flip horizontally", false, ToolIcons.mirror) { if (vm.transformWhole) vm.engine.flipImage(true) else vm.engine.flipLayer(true) }
                Chip("Flip vertically", false) { if (vm.transformWhole) vm.engine.flipImage(false) else vm.engine.flipLayer(false) }
            }
            t == Tool.CROP -> {
                TargetChips(vm.cropLayer) { vm.cropLayer = it }
                if (hasSelection) Chip("Crop to selection", false, ToolIcons.crop) { vm.engine.cropToSelection(layerOnly = vm.cropLayer) }
                Text("Drag to choose the area to keep", color = Ui.muted, fontSize = 13.sp, modifier = Modifier.padding(8.dp))
            }
            t == Tool.MEME -> Text("Tap where the text should go", color = Ui.muted, fontSize = 13.sp, modifier = Modifier.padding(8.dp))
            t == Tool.TEXT -> Text("Tap the canvas to add text", color = Ui.muted, fontSize = 13.sp, modifier = Modifier.padding(8.dp))
            t == Tool.PICKER -> Text("Touch the canvas to pick a color", color = Ui.muted, fontSize = 13.sp, modifier = Modifier.padding(8.dp))
        }
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun Dock(vm: EditorViewModel, layerCount: Int) {
    Row(
        Modifier.fillMaxWidth().height(68.dp).clip(RoundedCornerShape(22.dp)).background(Ui.panel).border(1.dp, Ui.border, RoundedCornerShape(22.dp)).padding(horizontal = 6.dp),
        horizontalArrangement = Arrangement.SpaceAround, verticalAlignment = Alignment.CenterVertically,
    ) {
        val slot = Modifier.weight(1f, fill = false)
        for ((index, tool) in vm.dockTools.withIndex()) {
            val active = vm.activeToolSlot == index
            val target = when {
                active -> Modifier.tourTarget(TourTarget.ACTIVE_TOOL)
                tool == Tool.BRUSH -> Modifier.tourTarget(TourTarget.BRUSH_SLOT)
                else -> Modifier
            }
            Box(
                slot.size(52.dp).then(target).clip(RoundedCornerShape(16.dp)).background(if (active) Ui.accent else Color.Transparent)
                    .semantics { selected = active }
                    .combinedClickable(
                        role = Role.Tab,
                        onClickLabel = if (active) "Choose tool" else "Switch to ${tool.label}",
                        onLongClickLabel = "Choose tool",
                        onClick = { if (active) vm.openToolPicker(index) else vm.activateToolSlot(index) },
                        onLongClick = { vm.openToolPicker(index) },
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(ToolIcons.of(tool), "Tool slot ${index + 1}: ${tool.label}", tint = if (active) Ui.onAccent else Ui.text)
            }
        }
        DockButton(ToolIcons.sliders, "Options", slot) { if (vm.liveTour == null) vm.sheet = Sheet.OPTIONS }
        Box(slot.size(52.dp).clip(CircleShape).background(Ui.text).clickable(enabled = vm.liveTour == null) { vm.sheet = Sheet.INSERT }, contentAlignment = Alignment.Center) {
            Icon(Icons.Rounded.Add, "Insert image, text, sticker or emoji", tint = Ui.ground, modifier = Modifier.size(28.dp))
        }
        Box(
            slot.size(52.dp).clip(RoundedCornerShape(16.dp)).clickable(enabled = vm.liveTour == null, onClickLabel = "Color") { vm.sheet = Sheet.COLOR },
            contentAlignment = Alignment.Center,
        ) {
            Box(Modifier.size(32.dp, 30.dp)) {
                Box(Modifier.align(Alignment.BottomEnd).size(18.dp).clip(CircleShape).background(Color(vm.bg)).border(2.dp, Ui.panel, CircleShape))
                Box(Modifier.align(Alignment.TopStart).size(23.dp).clip(CircleShape).background(Color(vm.fg)).border(2.dp, Ui.text, CircleShape))
            }
        }
        Box(slot) {
            DockButton(ToolIcons.layers, "Layers", Modifier.tourTarget(TourTarget.LAYERS)) { vm.sheet = Sheet.LAYERS }
            Box(
                Modifier.align(Alignment.TopEnd).offset((-2).dp, 4.dp).size(18.dp).clip(CircleShape).background(Color(0xFF3A3A42)),
                contentAlignment = Alignment.Center,
            ) { Text("$layerCount", color = Ui.text, fontSize = 10.sp) }
        }
    }
}

@Composable
private fun DockButton(icon: ImageVector, label: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Box(
        modifier.size(52.dp).clip(RoundedCornerShape(16.dp)).clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, label, tint = Ui.text.copy(alpha = 0.85f), modifier = Modifier.size(24.dp))
    }
}

/** Brush size 1…1000 maps logarithmically: each step along a slider scales the size by the same factor. */
fun sizeToPos(s: Float) = (ln(s.toDouble()) / ln(1000.0)).toFloat().coerceIn(0f, 1f)
fun posToSize(p: Float) = 1000.0.pow(p.toDouble()).toFloat().coerceIn(1f, 1000f)

@Composable
private fun SideSliders(vm: EditorViewModel, modifier: Modifier, sideBySide: Boolean = false, sliderHeight: Dp = 130.dp) {
    val panel = modifier.clip(RoundedCornerShape(22.dp)).background(Ui.panel.copy(alpha = 0.94f))
        .border(1.dp, Ui.border, RoundedCornerShape(22.dp)).padding(vertical = if (sideBySide) 8.dp else 12.dp)
    val s = vm.settings
    if (sideBySide) {
        Row(panel, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Size", color = Ui.muted, fontSize = 10.sp, lineHeight = 14.sp)
                VerticalSlider(sizeToPos(s.size), Ui.accent, "Brush size", sliderHeight) { vm.settings = vm.settings.copy(size = posToSize(it)) }
                Text("${s.size.roundToInt()}", color = Ui.muted, fontSize = 10.sp, lineHeight = 14.sp, fontFamily = Ui.mono)
            }
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Opacity", color = Ui.muted, fontSize = 10.sp, lineHeight = 14.sp)
                VerticalSlider(s.opacity, Ui.text, "Opacity", sliderHeight) { vm.settings = vm.settings.copy(opacity = it.coerceIn(0.01f, 1f)) }
                Text("${(s.opacity * 100).roundToInt()}%", color = Ui.muted, fontSize = 10.sp, lineHeight = 14.sp, fontFamily = Ui.mono)
            }
        }
    } else {
        Column(panel.width(44.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("${s.size.roundToInt()}", color = Ui.muted, fontSize = 10.sp, fontFamily = Ui.mono)
            VerticalSlider(sizeToPos(s.size), Ui.accent, "Brush size", sliderHeight) { vm.settings = vm.settings.copy(size = posToSize(it)) }
            Box(Modifier.size(20.dp, 1.dp).background(Ui.border))
            VerticalSlider(s.opacity, Ui.text, "Opacity", sliderHeight) { vm.settings = vm.settings.copy(opacity = it.coerceIn(0.01f, 1f)) }
            Text("${(s.opacity * 100).roundToInt()}%", color = Ui.muted, fontSize = 10.sp, fontFamily = Ui.mono)
        }
    }
}

@Composable
private fun VerticalSlider(value: Float, fill: Color, label: String, height: Dp, onChange: (Float) -> Unit) {
    val currentValue by androidx.compose.runtime.rememberUpdatedState(value)
    val currentOnChange by androidx.compose.runtime.rememberUpdatedState(onChange)
    Box(
        Modifier.width(44.dp).height(height)
            .semantics {
                contentDescription = label
                progressBarRangeInfo = ProgressBarRangeInfo(value, 0f..1f)
                setProgress { currentOnChange(it.coerceIn(0f, 1f)); true }
            }
            .pointerInput(Unit) {
                // Relative: the knob moves as far as the finger has moved since touching down,
                // so grabbing it (or moving and coming back) never changes the value.
                awaitEachGesture {
                    val down = awaitFirstDown()
                    val start = currentValue.coerceIn(0f, 1f)
                    fun follow(c: PointerInputChange) {
                        c.consume()
                        currentOnChange((start + (down.position.y - c.position.y) / (size.height - 20.dp.toPx())).coerceIn(0f, 1f))
                    }
                    val drag = awaitVerticalTouchSlopOrCancellation(down.id) { c, _ -> follow(c) }
                        ?: return@awaitEachGesture
                    verticalDrag(drag.id, ::follow)
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.width(6.dp).fillMaxHeight().clip(RoundedCornerShape(3.dp)).background(Color(0xFF3A3A42))) {
            Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().fillMaxHeight(value.coerceIn(0f, 1f)).background(fill))
        }
        Box(
            Modifier.align(Alignment.BottomCenter).offset(y = -(height - 20.dp) * value.coerceIn(0f, 1f)).size(20.dp).clip(CircleShape).background(Ui.text)
        )
    }
}

/** Object selection: while an object is being picked, taps add to it (Include) or take away from it (Exclude). */
@Composable
private fun androidx.compose.foundation.layout.RowScope.ObjectChips(vm: EditorViewModel, holder: CanvasHolder?, removeChip: Boolean) {
    AiTargetChips(vm)
    Chip("Whole foreground", false) { vm.selectForeground() }
    if (removeChip) Chip("Remove object", false) { vm.removeObject() }
}

/** Sticker tool: how to start, or (with an object picked) the outline and shadow of the sticker. */
@Composable
private fun androidx.compose.foundation.layout.RowScope.StickerChips(vm: EditorViewModel, hasSelection: Boolean) {
    AiTargetChips(vm)
    if (!hasSelection) {
        Chip("Whole foreground", false) { vm.selectForeground() }
        Text("Draw around the object, or tap it", color = Ui.muted, fontSize = 13.sp, maxLines = 1,
            modifier = Modifier.align(Alignment.CenterVertically).padding(horizontal = 4.dp))
        return
    }
    for ((label, width) in STICKER_OUTLINES) Chip(label, kotlin.math.abs(vm.stickerOutline - width) < 0.002f) { vm.stickerOutline = width }
    if (vm.stickerOutline > 0f) {
        Chip("White", vm.stickerColor == android.graphics.Color.WHITE) { vm.stickerColor = android.graphics.Color.WHITE }
        Chip("Black", vm.stickerColor == android.graphics.Color.BLACK) { vm.stickerColor = android.graphics.Color.BLACK }
        // Any other color, from the full color selection.
        var picking by remember { mutableStateOf(false) }
        val other = vm.stickerColor != android.graphics.Color.WHITE && vm.stickerColor != android.graphics.Color.BLACK
        Box(
            Modifier.align(Alignment.CenterVertically).size(40.dp).clip(CircleShape).background(Ui.panel)
                .border(2.dp, if (other) Ui.accent else Ui.border, CircleShape).clickable(onClickLabel = "Outline color") { picking = true },
            contentAlignment = Alignment.Center,
        ) { Box(Modifier.size(24.dp).clip(CircleShape).background(Color(if (other) vm.stickerColor else vm.fg))) }
        if (picking) ColorPickerDialog(vm, "Outline color", if (other) vm.stickerColor else vm.fg, onDismiss = { picking = false }) { picking = false; if (it != null) vm.stickerColor = it }
    }
    Chip("Shadow", vm.stickerShadow) { vm.stickerShadow = !vm.stickerShadow }
}

/** Outline widths offered as chips (fractions of the sticker's longer side). */
private val STICKER_OUTLINES = listOf("No outline" to 0f, "Thin" to 0.02f, "Medium" to 0.04f, "Thick" to 0.07f)

/** What to make of the picked object: a layer to place, a new image, or a sticker to send right away. */
@Composable
private fun StickerBar(vm: EditorViewModel) {
    Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        @Composable
        fun androidx.compose.foundation.layout.RowScope.Action(label: String, icon: ImageVector, primary: Boolean, target: EditorViewModel.StickerTarget) {
            val shape = RoundedCornerShape(14.dp)
            Row(
                Modifier.weight(1f).height(48.dp).clip(shape).background(if (primary) Ui.accent else Ui.panel)
                    .border(1.dp, if (primary) Ui.accent else Ui.border, shape).clickable { vm.makeSticker(target) },
                horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(icon, null, tint = if (primary) Ui.onAccent else Ui.text, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(6.dp))
                Text(label, color = if (primary) Ui.onAccent else Ui.text, fontWeight = if (primary) FontWeight.SemiBold else null, maxLines = 1)
            }
        }
        Action("As layer", Icons.Rounded.Layers, false, EditorViewModel.StickerTarget.LAYER)
        Action("New image", Icons.Rounded.AddPhotoAlternate, false, EditorViewModel.StickerTarget.IMAGE)
        Action("Export", Icons.Rounded.IosShare, true, EditorViewModel.StickerTarget.EXPORT)
    }
}

/** Whether the AI tools look at the active layer or the whole image. */
@Composable
internal fun AiTargetChips(vm: EditorViewModel) = TargetChips(!vm.aiWholeImage) { vm.changeAiTarget(!it) }

/** Whether a transform acts on the active layer or the whole image. */
@Composable
private fun TargetChips(layer: Boolean, onChange: (layer: Boolean) -> Unit) {
    Chip("Layer", layer) { onChange(true) }
    Chip("Image", !layer) { onChange(false) }
}

/** The user's favorite tools, one tap away (long-press a tool in the tool list to add or remove it). */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun FavoriteBar(vm: EditorViewModel) {
    Row(Modifier.fillMaxWidth().padding(bottom = 8.dp).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for (t in vm.favorites) {
            val active = vm.tool == t
            Box(
                Modifier.size(44.dp).clip(RoundedCornerShape(14.dp)).background(if (active) Ui.accent else Ui.panel)
                    .border(1.dp, Ui.border, RoundedCornerShape(14.dp))
                    .combinedClickable(onClickLabel = t.label, onClick = { vm.pickTool(t) }, onLongClick = { vm.openToolPicker() }),
                contentAlignment = Alignment.Center,
            ) { Icon(ToolIcons.of(t), t.label, tint = if (active) Ui.onAccent else Ui.text, modifier = Modifier.size(22.dp)) }
        }
    }
}

/** Include / exclude taps and starting over, for the object being picked. */
@Composable
private fun ObjectSidePanel(vm: EditorViewModel, holder: CanvasHolder, modifier: Modifier) {
    Column(
        modifier.width(52.dp).clip(RoundedCornerShape(26.dp)).background(Ui.panel.copy(alpha = 0.94f)).border(1.dp, Ui.border, RoundedCornerShape(26.dp)).padding(vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        @Composable
        fun Btn(icon: ImageVector, label: String, selected: Boolean, color: Color, onClick: () -> Unit) {
            Box(
                Modifier.size(40.dp).clip(CircleShape).background(if (selected) color else Color.Transparent)
                    .border(2.dp, color, CircleShape).clickable(onClickLabel = label, onClick = onClick),
                contentAlignment = Alignment.Center,
            ) { Icon(icon, label, tint = if (selected) Color.White else color, modifier = Modifier.size(24.dp)) }
        }
        Btn(Icons.Rounded.Add, "Taps include", !vm.objSubtract, Color(0xFF3DBE5C)) { vm.objSubtract = false }
        Btn(Icons.Rounded.Remove, "Taps exclude", vm.objSubtract, Color(0xFFE5484D)) { vm.objSubtract = true }
        Box(Modifier.size(24.dp, 1.dp).background(Ui.border))
        Btn(Icons.Rounded.Close, "New object", false, Ui.muted) { vm.objectNew(); holder.view?.invalidate() }
    }
}


/**
 * × on the selection: just outside its top-right corner, or inside it where the selection bar is,
 * and always on screen between the bars.
 */
@Composable
private fun DeselectBadge(
    vm: EditorViewModel, view: CanvasView, viewVersion: () -> Int, version: Long,
    selectionBar: androidx.compose.ui.geometry.Rect?, topSpace: androidx.compose.ui.unit.Dp, bottomSpace: androidx.compose.ui.unit.Dp,
) {
    val density = androidx.compose.ui.platform.LocalDensity.current
    val currentView = viewVersion()
    // On the live rectangle or ellipse (following a drag), else on the whole selection.
    val selected = remember(version) { vm.engine.stack.selection?.bounds } ?: return
    // Reading the live shape's state here recomposes when a resize lands.
    val live = vm.liveShape.let { vm.currentLiveShape()?.rect }
    val bounds = vm.liveShapeDrag ?: live ?: android.graphics.RectF(selected)
    // Not laid out yet: nothing to place it against.
    if (view.width == 0 || view.height == 0) return
    val center = remember(currentView, bounds, selectionBar, view.width, view.height, density, topSpace, bottomSpace) {
        with(density) {
            val r = android.graphics.RectF(bounds).also { view.viewMatrix.mapRect(it) }
            val half = 24.dp.toPx(); val off = 26.dp.toPx(); val margin = 6.dp.toPx()
            fun underBar(x: Float, y: Float) = selectionBar?.let { b -> x + half > b.left && x - half < b.right && y + half > b.top && y - half < b.bottom } == true
            var x = r.right + 2.dp.toPx(); var y = r.top - off
            if (underBar(x, y)) { x = r.right - off; y = r.top + off }
            x = x.coerceIn(half + margin, (view.width - half - margin).coerceAtLeast(half + margin))
            y = y.coerceIn(topSpace.toPx() + half, (view.height - bottomSpace.toPx() - half).coerceAtLeast(topSpace.toPx() + half))
            if (underBar(x, y)) y = selectionBar!!.bottom + half + margin
            androidx.compose.ui.geometry.Offset(x, y)
        }
    }
    Box(
        Modifier.offset { IntOffset((center.x - 24.dp.toPx()).toInt(), (center.y - 24.dp.toPx()).toInt()) }
            .size(48.dp).tourTarget(TourTarget.DESELECT)
            .clickable(onClickLabel = "Deselect") { vm.deselect() },
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.size(34.dp).clip(androidx.compose.foundation.shape.CircleShape).background(Ui.panel.copy(alpha = 0.96f))
            .border(1.dp, Ui.border, androidx.compose.foundation.shape.CircleShape), contentAlignment = Alignment.Center) {
            Icon(Icons.Rounded.Close, "Deselect", tint = Ui.text, modifier = Modifier.size(20.dp))
        }
    }
}
