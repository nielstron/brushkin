package io.github.nielstron.brushkin

import io.github.nielstron.brushkin.ui.loupeZoom
import org.junit.Assert.assertEquals
import org.junit.Test

class LoupeZoomTest {
    private val loupe = 346f

    @Test fun `a brush spans a third of the loupe, big ones too`() {
        for (brush in listOf(20f, 100f, 400f, 1000f)) assertEquals(loupe / 3f, brush * loupeZoom(loupe, brush, 0.3f, 1f), 1e-3f)
    }

    @Test fun `pinch zooming doesn't change the loupe`() {
        for (view in listOf(0.1f, 0.3f, 1f, 8f, 40f)) assertEquals(loupeZoom(loupe, 50f, 0.3f, 1f), loupeZoom(loupe, 50f, 0.3f, view), 0f)
        for (view in listOf(0.1f, 0.3f, 0.9f)) assertEquals(0.9f, loupeZoom(loupe, null, 0.3f, view), 1e-6f)
    }

    @Test fun `other tools show 3 times the fitted view but never less than the view`() {
        assertEquals(0.9f, loupeZoom(loupe, null, 0.3f, 0.3f), 1e-6f)
        assertEquals(5f, loupeZoom(loupe, null, 0.3f, 5f), 0f)
    }

    @Test fun `at most 24 screen px per image px`() {
        assertEquals(24f, loupeZoom(loupe, 1f, 0.3f, 1f), 0f)
        assertEquals(24f, loupeZoom(loupe, null, 20f, 1f), 0f)
    }
}
