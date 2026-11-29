package io.github.nielstron.brushkin.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import io.github.nielstron.brushkin.engine.Layer
import io.github.nielstron.brushkin.engine.Stack
import io.github.nielstron.brushkin.engine.TiledBitmap

internal const val TOUR_SUN_X = 240f
internal const val TOUR_SUN_Y = 136f
internal const val TOUR_SUN_RADIUS = 53f

/** The tour opens this landscape as a regular editable document. */
internal fun practiceLandscape(): Stack {
    val width = 480
    val height = 320
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    paint.shader = LinearGradient(
        0f, 0f, 0f, 252f,
        intArrayOf(0xFF285473.toInt(), 0xFF6999AC.toInt(), 0xFFF2D2A3.toInt()),
        floatArrayOf(0f, .67f, 1f), Shader.TileMode.CLAMP,
    )
    canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
    paint.shader = null
    paint.color = 0xFFFFE7A9.toInt()
    canvas.drawCircle(TOUR_SUN_X, TOUR_SUN_Y, TOUR_SUN_RADIUS, paint)

    fun ridge(color: Int, vararg heights: Pair<Int, Int>) {
        val path = Path().apply {
            moveTo(0f, height.toFloat())
            for ((x, y) in heights) lineTo(x.toFloat(), y.toFloat())
            lineTo(width.toFloat(), height.toFloat())
            close()
        }
        paint.color = color
        canvas.drawPath(path, paint)
    }

    ridge(0xFF8B9EA4.toInt(), 0 to 216, 37 to 207, 65 to 211, 94 to 196, 128 to 215,
        148 to 208, 182 to 222, 215 to 210, 248 to 218, 302 to 198, 327 to 211,
        357 to 194, 383 to 210, 401 to 203, 439 to 218, 480 to 204)
    ridge(0xFF557C88.toInt(), 0 to 209, 51 to 222, 88 to 214, 120 to 226, 151 to 220,
        190 to 233, 223 to 225, 253 to 231, 297 to 217, 319 to 223, 348 to 211,
        384 to 222, 431 to 203, 462 to 212, 480 to 207)

    paint.shader = LinearGradient(
        0f, 238f, 0f, 320f, 0xFFA6BDB4.toInt(), 0xFF517C85.toInt(), Shader.TileMode.CLAMP,
    )
    canvas.drawRect(0f, 238f, width.toFloat(), height.toFloat(), paint)
    paint.shader = null
    paint.strokeCap = Paint.Cap.ROUND
    paint.strokeWidth = 2f
    paint.color = 0xFFD4D6AE.toInt()
    canvas.drawLine(201f, 249f, 263f, 249f, paint)
    canvas.drawLine(225f, 256f, 273f, 256f, paint)
    canvas.drawLine(207f, 267f, 243f, 267f, paint)
    paint.color = 0xFFAAC2BA.toInt()
    canvas.drawLine(262f, 277f, 288f, 277f, paint)
    ridge(0xFF315663.toInt(), 0 to 226, 29 to 233, 50 to 245, 87 to 251,
        114 to 259, 66 to 262, 91 to 269, 38 to 275, 0 to 283,
        0 to 320, 480 to 320, 480 to 280, 421 to 273, 449 to 268, 480 to 259)

    val layer = try {
        Layer(name = "Landscape", pixels = TiledBitmap.fromBitmap(bitmap))
    } finally {
        bitmap.recycle()
    }
    return Stack(width, height, listOf(layer), layer.id)
}
