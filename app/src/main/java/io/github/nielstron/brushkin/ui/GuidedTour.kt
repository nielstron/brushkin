package io.github.nielstron.brushkin.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import io.github.nielstron.brushkin.engine.DocInfo
import kotlin.math.roundToInt

internal enum class TourTarget {
    LAYERS, NEW_LAYER, ACTIVE_TOOL, ELLIPSE, SUN, BRUSH_SLOT, PAINT_AREA, DESELECT, VISIBILITY, SAVE, SAVE_AS
}

internal enum class TourStep(val target: TourTarget, val title: String, val instruction: String) {
    LAYERS(TourTarget.LAYERS, "Paint the sun", "Tap Layers to open this practice landscape’s layer stack."),
    NEW_LAYER(TourTarget.NEW_LAYER, "Add a transparent layer", "Tap New layer. Your brush strokes will go above the landscape."),
    TOOLS(TourTarget.ACTIVE_TOOL, "Open the tool picker", "Tap the selected Navigate tool in the bottom bar to choose a different tool."),
    ELLIPSE(TourTarget.ELLIPSE, "Choose Ellipse", "Tap Ellipse in the Select group. It will take the first tool slot."),
    SELECT(TourTarget.SUN, "Select the sun", "Drag from the upper left of the sun to its lower right. The dashed outline marks your selection."),
    BRUSH(TourTarget.BRUSH_SLOT, "Switch to Paintbrush", "Tap the brush in the second tool slot. Your selection stays in place."),
    PAINT(TourTarget.PAINT_AREA, "Paint across the edge", "Drag through your selection and into the sky. Only the part inside the outline takes paint."),
    DESELECT(TourTarget.DESELECT, "Remove the selection", "Tap × on the selection to lift the outline and see the edge of your stroke."),
    COMPARE(TourTarget.LAYERS, "Compare the two layers", "Open Layers again. Your stroke is on the upper layer."),
    HIDE(TourTarget.VISIBILITY, "Hide your stroke", "Tap the eye on the upper layer. The original landscape is still underneath."),
    REOPEN(TourTarget.LAYERS, "See the original sun", "Your stroke is hidden. Tap Layers to bring it back."),
    SHOW(TourTarget.VISIBILITY, "Show your stroke", "Tap the same eye to make your painted layer visible again."),
    SAVE(TourTarget.SAVE, "Open the Save menu", "Tap Save in the top bar to see how to keep your layers or export a picture."),
    FINISH(TourTarget.SAVE_AS, "Keep your layers", "Save as offers OpenRaster (.ora) for editable layers. Export image makes a flat copy. Tap Finish to return to your drawing.");
}

/** Owned by the practice editor. A step advances only when the real editor performs its action. */
internal class LiveTour {
    var step by mutableStateOf(TourStep.LAYERS)
        private set

    fun observe(vm: EditorViewModel, info: DocInfo) {
        val upper = info.layers.firstOrNull { it.id == info.activeId }
        when (step) {
            TourStep.LAYERS -> if (vm.sheet == Sheet.LAYERS) step = TourStep.NEW_LAYER
            TourStep.NEW_LAYER -> if (info.layers.size >= 2) {
                vm.sheet = Sheet.NONE
                step = TourStep.TOOLS
            } else if (vm.sheet == Sheet.NONE) step = TourStep.LAYERS
            TourStep.TOOLS -> if (vm.sheet == Sheet.TOOLS) step = TourStep.ELLIPSE
            TourStep.ELLIPSE -> if (vm.tool == Tool.ELLIPSE_SELECT) step = TourStep.SELECT
                else if (vm.sheet == Sheet.NONE) step = TourStep.TOOLS
            TourStep.SELECT -> if (info.hasSelection) step = TourStep.BRUSH
            TourStep.BRUSH -> if (vm.tool == Tool.BRUSH) step = TourStep.PAINT
            TourStep.PAINT -> if ("Paintbrush" in info.undoNames && vm.engine.stack.active?.pixels?.contentBounds() != null)
                step = TourStep.DESELECT
            TourStep.DESELECT -> if (!info.hasSelection) step = TourStep.COMPARE
            TourStep.COMPARE -> if (vm.sheet == Sheet.LAYERS) step = if (upper?.visible == false) TourStep.SHOW else TourStep.HIDE
            TourStep.HIDE -> if (upper?.visible == false) {
                vm.sheet = Sheet.NONE
                step = TourStep.REOPEN
            } else if (vm.sheet == Sheet.NONE) step = TourStep.COMPARE
            TourStep.REOPEN -> if (vm.sheet == Sheet.LAYERS) step = TourStep.SHOW
            TourStep.SHOW -> if (upper?.visible == true) {
                vm.sheet = Sheet.NONE
                step = TourStep.SAVE
            } else if (vm.sheet == Sheet.NONE) step = TourStep.COMPARE
            TourStep.SAVE -> if (vm.dialog == "save") step = TourStep.FINISH
            TourStep.FINISH -> if (vm.dialog == null) step = TourStep.SAVE
        }
    }
}

private class TourAnchor(val target: TourTarget) {
    var bounds by mutableStateOf<Rect?>(null)
}

private val LocalTourAnchor = compositionLocalOf<TourAnchor?> { null }

/** Register the real control in the current editor or bottom-sheet window. */
@Composable
internal fun Modifier.tourTarget(target: TourTarget): Modifier {
    val anchor = LocalTourAnchor.current
    if (anchor?.target != target) return this
    val requester = remember(anchor) { BringIntoViewRequester() }
    if (target in setOf(TourTarget.ELLIPSE, TourTarget.NEW_LAYER, TourTarget.DESELECT, TourTarget.VISIBILITY)) {
        LaunchedEffect(requester) {
            withFrameNanos { }
            requester.bringIntoView()
        }
    }
    return this.bringIntoViewRequester(requester).onGloballyPositioned { anchor.bounds = it.boundsInWindow() }
}

@Composable
internal fun TourHost(
    tour: LiveTour?,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    inlineCard: Boolean = false,
    content: @Composable () -> Unit,
) {
    val step = tour?.step
    if (inlineCard && step != null) {
        // The real Save dialog has little spare space. Keep all three choices readable.
        BoxWithConstraints(modifier) {
            val availableHeight = maxHeight
            if (maxWidth >= 350.dp && availableHeight < 240.dp) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TourSurface(step, onDismiss, Modifier.weight(1f), showCard = false, content = content)
                    TourCard(step, onDismiss, Modifier.weight(1f).heightIn(max = availableHeight))
                }
            } else {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    TourSurface(step, onDismiss, Modifier.fillMaxWidth(), showCard = false, content = content)
                    TourCard(step, onDismiss, Modifier.fillMaxWidth().heightIn(max = 220.dp))
                }
            }
        }
    } else {
        TourSurface(step, onDismiss, modifier, showCard = true, content = content)
    }
}

@Composable
private fun TourSurface(
    step: TourStep?,
    onDismiss: () -> Unit,
    modifier: Modifier,
    showCard: Boolean,
    content: @Composable () -> Unit,
) {
    val anchor = remember(step?.target) { step?.let { TourAnchor(it.target) } }
    var origin by remember { mutableStateOf(Offset.Zero) }
    Box(modifier.onGloballyPositioned { origin = it.boundsInWindow().topLeft }, propagateMinConstraints = true) {
        CompositionLocalProvider(LocalTourAnchor provides anchor) { content() }
        if (step != null) {
            TourOverlay(step, anchor?.bounds?.translate(-origin), onDismiss, Modifier.matchParentSize(), showCard)
        }
    }
}

/** Cover only the area outside the target. Touches in the opening reach the original control or CanvasView. */
@Composable
private fun TourOverlay(step: TourStep, bounds: Rect?, onDismiss: () -> Unit, modifier: Modifier, showCard: Boolean) {
    val density = LocalDensity.current
    BoxWithConstraints(modifier, contentAlignment = AbsoluteAlignment.TopLeft) {
        val width = constraints.maxWidth.toFloat()
        val height = constraints.maxHeight.toFloat()
        val screen = Rect(0f, 0f, width, height)
        val target = bounds?.intersect(screen)?.takeUnless { it.isEmpty }
        val highlight = target?.inflate(with(density) { 3.dp.toPx() })?.intersect(screen)
        Canvas(Modifier.fillMaxSize()) {
            val scrim = Path().apply {
                fillType = PathFillType.EvenOdd
                addRect(screen)
                if (highlight != null) addRoundRect(androidx.compose.ui.geometry.RoundRect(highlight, CornerRadius(9.dp.toPx())))
            }
            drawPath(scrim, Color.Black.copy(alpha = .36f))
            if (highlight != null) {
                val radius = CornerRadius(9.dp.toPx())
                drawRoundRect(Color.Black.copy(alpha = .55f), highlight.topLeft, highlight.size, radius, style = Stroke(4.dp.toPx()))
                drawRoundRect(Ui.accent, highlight.topLeft, highlight.size, radius, style = Stroke(2.dp.toPx()))
            }
        }
        if (target == null || step == TourStep.FINISH) TouchShield(screen)
        else {
            TouchShield(Rect(0f, 0f, width, target.top))
            TouchShield(Rect(0f, target.bottom, width, height))
            TouchShield(Rect(0f, target.top, target.left, target.bottom))
            TouchShield(Rect(target.right, target.top, width, target.bottom))
        }

        if (!showCard) return@BoxWithConstraints

        // Choose the free side of the highlighted control. The card is a sibling of the target,
        // including when Material renders it inside a separate bottom-sheet window.
        val margin = 10.dp
        val safeTop = with(density) { WindowInsets.safeDrawing.getTop(this).toDp() }
        val safeBottom = with(density) { WindowInsets.safeDrawing.getBottom(this).toDp() }
        val top = with(density) { (highlight?.top ?: height).toDp() }
        val bottom = with(density) { (highlight?.bottom ?: height).toDp() }
        val left = with(density) { (highlight?.left ?: width / 2).toDp() }
        val right = with(density) { (highlight?.right ?: width / 2).toDp() }
        val above = (top - safeTop - margin * 2).coerceAtLeast(0.dp)
        val below = (maxHeight - bottom - safeBottom - margin * 2).coerceAtLeast(0.dp)
        val sideSpace = maxOf(left, maxWidth - right) - margin * 2
        val beside = maxWidth > maxHeight && sideSpace >= 185.dp
        val cardWidth = (if (beside) sideSpace else maxWidth - margin * 2).coerceIn(1.dp, 356.dp)
        val cardHeight = (if (beside) maxHeight - safeTop - safeBottom - margin * 2 else maxOf(above, below)).coerceAtLeast(48.dp)
        val aboveTarget = above >= below
        val x = if (beside) {
            if (left > maxWidth - right) left - margin - cardWidth else right + margin
        } else ((left + right - cardWidth) / 2f).coerceIn(margin, (maxWidth - cardWidth - margin).coerceAtLeast(margin))
        val showCanvas = !beside && !aboveTarget && (step == TourStep.DESELECT || step == TourStep.SAVE)
        val cardModifier = if (showCanvas) {
            Modifier.align(AbsoluteAlignment.BottomLeft).absoluteOffset(x = x, y = -(safeBottom + margin))
        } else if (!beside && aboveTarget) {
            Modifier.align(AbsoluteAlignment.BottomLeft).absoluteOffset(x = x, y = -(maxHeight - top + margin))
        } else {
            val y = if (beside) safeTop + margin else bottom + margin
            Modifier.align(AbsoluteAlignment.TopLeft).absoluteOffset(x = x, y = y)
        }
        TourCard(step, onDismiss, cardModifier.width(cardWidth).heightIn(max = cardHeight))
    }
}

@Composable
private fun TouchShield(rect: Rect) {
    if (rect.isEmpty) return
    val density = LocalDensity.current
    Box(Modifier.absoluteOffset { IntOffset(rect.left.roundToInt(), rect.top.roundToInt()) }
        .size(with(density) { rect.width.toDp() }, with(density) { rect.height.toDp() })
        .pointerInput(Unit) {
            awaitPointerEventScope { while (true) awaitPointerEvent().changes.forEach { it.consume() } }
        })
}

@Composable
private fun TourCard(step: TourStep, onDismiss: () -> Unit, modifier: Modifier) {
    Surface(modifier, shape = RoundedCornerShape(16.dp), color = Ui.panel, shadowElevation = 5.dp,
        border = BorderStroke(1.dp, Ui.accent.copy(alpha = .65f))) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 14.dp, vertical = 4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Guided tour · ${step.ordinal + 1}/${TourStep.entries.size}",
                    modifier = Modifier.weight(1f), color = Ui.accent, style = MaterialTheme.typography.labelMedium)
                TextButton(onClick = onDismiss) {
                    Text(if (step == TourStep.FINISH) "Finish" else "Skip tour", color = Ui.text)
                }
            }
            Column(Modifier.semantics { liveRegion = LiveRegionMode.Polite }.padding(bottom = 10.dp)) {
                Text(step.title, modifier = Modifier.semantics { heading() }, color = Ui.text,
                    style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(step.instruction, color = Ui.text, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}
