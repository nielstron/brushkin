package io.github.nielstron.brushkin.ui

import android.graphics.Rect
import android.graphics.RectF
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

/** The native canvas receives every gesture inside the highlighted area. */
@Composable
internal fun TourCanvasTargets(tour: LiveTour, view: CanvasView, viewVersion: () -> Int, selectionBounds: Rect?) {
    val target = when (tour.step) {
        TourStep.SELECT -> TourTarget.SUN
        TourStep.PAINT -> TourTarget.PAINT_AREA
        else -> return
    }
    val currentViewVersion = viewVersion()
    val density = LocalDensity.current
    val subject = remember(view, currentViewVersion, target, selectionBounds) {
        val rect = if (target == TourTarget.PAINT_AREA && selectionBounds != null) {
            RectF(selectionBounds)
        } else {
            RectF(
                TOUR_SUN_X - TOUR_SUN_RADIUS, TOUR_SUN_Y - TOUR_SUN_RADIUS,
                TOUR_SUN_X + TOUR_SUN_RADIUS, TOUR_SUN_Y + TOUR_SUN_RADIUS,
            )
        }
        view.viewMatrix.mapRect(rect)
        rect
    }
    val area = remember(view, currentViewVersion, subject, target, density) {
        // Leave room for the finger to start and end outside the selected pixels.
        val margin = with(density) { 14.dp.toPx() }
        val horizontal = if (target == TourTarget.PAINT_AREA) maxOf(subject.width() * .55f, margin) else margin
        RectF(subject).also {
            it.inset(-horizontal, -margin)
            val available = view.contentBounds ?: RectF(0f, 0f, view.width.toFloat(), view.height.toFloat())
            if (!it.intersect(available)) it.setEmpty()
        }
    }
    if (area.isEmpty) return
    Box(Modifier.fillMaxSize(), contentAlignment = AbsoluteAlignment.TopLeft) {
        Spacer(
            Modifier.absoluteOffset { IntOffset(area.left.roundToInt(), area.top.roundToInt()) }
                .size(with(density) { area.width().toDp() }, with(density) { area.height().toDp() })
                .tourTarget(target),
        )
        if (target == TourTarget.SUN) Canvas(Modifier.fillMaxSize()) {
            val arm = minOf(8.dp.toPx(), subject.width() / 4f, subject.height() / 4f)
            val marks = Path().apply {
                moveTo(subject.left, subject.top + arm)
                lineTo(subject.left, subject.top)
                lineTo(subject.left + arm, subject.top)
                moveTo(subject.right - arm, subject.bottom)
                lineTo(subject.right, subject.bottom)
                lineTo(subject.right, subject.bottom - arm)
            }
            drawPath(marks, Color.Black.copy(alpha = .7f), style = Stroke(3.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
            drawPath(marks, Color.White, style = Stroke(1.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
}
