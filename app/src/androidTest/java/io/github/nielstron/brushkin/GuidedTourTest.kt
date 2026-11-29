package io.github.nielstron.brushkin

import android.content.ClipData
import android.content.Intent
import android.graphics.Color
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.core.content.FileProvider
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.CoordinatesProvider
import androidx.test.espresso.action.GeneralSwipeAction
import androidx.test.espresso.action.Press
import androidx.test.espresso.action.Swipe
import androidx.test.espresso.matcher.ViewMatchers.isAssignableFrom
import androidx.test.platform.app.InstrumentationRegistry
import io.github.nielstron.brushkin.ui.CanvasView
import io.github.nielstron.brushkin.ui.EditorViewModel
import io.github.nielstron.brushkin.ui.Sheet
import io.github.nielstron.brushkin.ui.Tool
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File

@OptIn(ExperimentalTestApi::class)
class GuidedTourTest {
    @get:Rule val ui = createEmptyComposeRule()
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    private val prefs = app.getSharedPreferences("brushkin", 0)
    private val pendingKey = "guided-tour-pending"
    private var previousPending: Boolean? = null

    @Before fun markFirstUsePending() {
        previousPending = prefs.all[pendingKey] as Boolean?
        prefs.edit().putBoolean(pendingKey, true).commit()
    }

    @After fun restoreTourPreference() {
        val edit = prefs.edit()
        previousPending?.let { edit.putBoolean(pendingKey, it) } ?: edit.remove(pendingKey)
        edit.commit()
    }

    private fun launcher() = Intent(Intent.ACTION_MAIN)
        .setClass(app, MainActivity::class.java)
        .addCategory(Intent.CATEGORY_LAUNCHER)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    private fun editor(scenario: ActivityScenario<MainActivity>): EditorViewModel {
        lateinit var vm: EditorViewModel
        scenario.onActivity { vm = ViewModelProvider(it)[EditorViewModel::class.java] }
        ui.waitUntil(30_000) { !vm.startupLoading }
        return vm
    }

    private fun SemanticsNodeInteraction.tap() = assertIsDisplayed().performTouchInput { click() }

    private fun waitForTour() {
        ui.waitUntil(10_000) { ui.onAllNodesWithText("Skip tour").fetchSemanticsNodes().isNotEmpty() }
    }

    private fun button(label: String) = ui.onNodeWithContentDescription(label)

    private fun matrix(vm: EditorViewModel) = ui.runOnIdle {
        FloatArray(9).also { vm.canvas!!.view!!.viewMatrix.getValues(it) }
    }

    private fun canvasSize(vm: EditorViewModel) = ui.runOnIdle {
        val view = vm.canvas!!.view!!
        "${view.width}×${view.height}"
    }

    /** Espresso injects these screen events through the actual overlay, dock and CanvasView. */
    private fun swipeImage(fromX: Int, fromY: Int, toX: Int, toY: Int) {
        fun at(x: Int, y: Int) = CoordinatesProvider { view ->
            val point = floatArrayOf(x.toFloat(), y.toFloat())
            (view as CanvasView).viewMatrix.mapPoints(point)
            val origin = IntArray(2)
            view.getLocationOnScreen(origin)
            point[0] += origin[0]
            point[1] += origin[1]
            point
        }
        onView(isAssignableFrom(CanvasView::class.java)).perform(
            GeneralSwipeAction(Swipe.FAST, at(fromX, fromY), at(toX, toY), Press.FINGER),
        )
    }

    @Test fun skipSurvivesRelaunchAndToolSearchReplaysThePracticeEdit() {
        ActivityScenario.launch<MainActivity>(launcher()).use { first ->
            val owner = editor(first)
            waitForTour()
            ui.onNodeWithText("Skip tour").assertIsDisplayed()
            ui.onNodeWithText("Next").assertDoesNotExist()
            button("Layers").tap()
            ui.onNodeWithText("New layer").assertIsDisplayed()
            ui.onNodeWithText("Skip tour").tap()
            ui.waitUntil(10_000) { !owner.showGuidedTour }
            assertFalse(prefs.getBoolean(pendingKey, true))
        }

        ActivityScenario.launch<MainActivity>(launcher()).use { scenario ->
            val owner = editor(scenario)
            ui.onNodeWithText("Skip tour").assertDoesNotExist()
            ui.waitUntil(10_000) { owner.canvas?.view?.contentBounds != null }
            val originalTab = owner.tabs.active.id
            val originalDocument = owner.engine.stack
            val originalVersion = owner.engine.info.value.version
            val savedTabs = prefs.getString("tabs", null)
            val originalDock = owner.dockTools.toList()
            val originalSlot = owner.activeToolSlot
            ui.runOnIdle {
                val canvas = owner.canvas!!.view!!
                canvas.zoomTo(0.43f)
                canvas.panBy(17f, 11f)
            }
            val originalView = matrix(owner)
            val originalSize = canvasSize(owner)

            button("Tool slot ${originalSlot + 1}: ${originalDock[originalSlot].label}").tap()
            ui.onNode(hasSetTextAction()).performTextInput("tour")
            val viewWhileSearching = matrix(owner)
            val sizeWhileSearching = canvasSize(owner)
            ui.onNodeWithText("Guided tour").tap()
            ui.waitUntil(10_000) { owner.practiceEditor?.canvas?.view?.contentBounds != null }
            val practice = ui.runOnIdle { checkNotNull(owner.practiceEditor) }
            val landscape = practice.engine.stack.layers.single()
            val originalLandscapeRow = landscape.pixels.readRows(136, 137)
            button("Menus and commands").tap()
            ui.runOnIdle {
                assertFalse("Only the highlighted control should act", practice.showMenu)
                assertEquals(Sheet.NONE, practice.sheet)
            }
            button("Layers").tap()
            ui.onNodeWithText("New layer").tap()
            ui.waitUntil(10_000) { practice.sheet == Sheet.NONE && practice.engine.stack.layers.size == 2 }
            val paintLayer = practice.engine.stack.active!!
            assertFalse(paintLayer.id == landscape.id)
            assertTrue(paintLayer.pixels.readRows(136, 137).all { it == Color.TRANSPARENT })

            button("Tool slot 1: Navigate").tap()
            ui.onNodeWithText("Ellipse").tap()
            ui.waitUntil(10_000) { practice.sheet == Sheet.NONE && practice.tool == Tool.ELLIPSE_SELECT }
            swipeImage(187, 83, 293, 189)
            ui.waitUntil(10_000) { practice.engine.info.value.hasSelection }
            val selection = practice.engine.stack.selection!!
            assertTrue(selection.bounds.contains(240, 136))
            assertFalse(selection.bounds.contains(160, 136))

            // Recreating the editor must keep the current step, the new layer and the selection.
            scenario.recreate()
            assertSame(owner, editor(scenario))
            ui.waitUntil(10_000) { practice.canvas?.view?.contentBounds != null }
            button("Tool slot 2: Paintbrush").tap()
            ui.waitUntil(10_000) { practice.tool == Tool.BRUSH }
            swipeImage(160, 136, 320, 136)
            ui.waitUntil(10_000) {
                Color.alpha(practice.engine.stack.find(paintLayer.id)!!.pixels.readRows(136, 137)[240]) > 0
            }
            val painted = practice.engine.stack.find(paintLayer.id)!!.pixels.readRows(136, 137)
            assertEquals("Stroke outside the selection", Color.TRANSPARENT, painted[160])
            assertEquals("Stroke outside the selection", Color.TRANSPARENT, painted[320])
            assertArrayEquals(originalLandscapeRow, practice.engine.stack.find(landscape.id)!!.pixels.readRows(136, 137))

            button("Deselect").tap()
            ui.waitUntil(10_000) { !practice.engine.info.value.hasSelection }
            button("Layers").tap()
            button("Hide ${paintLayer.name}").tap()
            ui.waitUntil(10_000) { practice.engine.stack.find(paintLayer.id)?.visible == false && practice.sheet == Sheet.NONE }
            button("Layers").tap()
            button("Show ${paintLayer.name}").tap()
            ui.waitUntil(10_000) { practice.engine.stack.find(paintLayer.id)?.visible == true && practice.sheet == Sheet.NONE }
            button("Save").tap()
            ui.onNodeWithText("Save as…").assertIsDisplayed()
            ui.onNodeWithText("Export image…").assertIsDisplayed()
            ui.onNodeWithText("Finish").tap()
            ui.waitUntil(10_000) { !owner.showGuidedTour && owner.canvas?.view?.contentBounds != null }
            ui.onNodeWithText("Skip tour").assertDoesNotExist()
            ui.runOnIdle {
                assertEquals(originalTab, owner.tabs.active.id)
                assertSame(originalDocument, owner.engine.stack)
                assertEquals(originalVersion, owner.engine.info.value.version)
                assertEquals(savedTabs, prefs.getString("tabs", null))
                assertEquals(originalDock, owner.dockTools.toList())
                assertEquals(originalSlot, owner.activeToolSlot)
            }
            val restoredView = matrix(owner)
            assertArrayEquals(
                "Before practice ($originalSize) ${originalView.contentToString()}, " +
                    "while searching ($sizeWhileSearching) ${viewWhileSearching.contentToString()}, " +
                    "after practice (${canvasSize(owner)}) ${restoredView.contentToString()}",
                originalView, restoredView, 0.01f,
            )
        }
    }

    @Test fun firstShareOpensWithoutTourAndNextLauncherOffersIt() {
        // An unreadable incoming image exercises the real share path without adding a user document.
        val directory = File(app.cacheDir, "share").apply { mkdirs() }
        val file = File.createTempFile("tour-share-", ".png", directory)
        val interruption = File.createTempFile("interrupt-tour-", ".png", directory)
        try {
            file.writeText("Not an image")
            interruption.writeText("Not an image")
            fun uriOf(image: File) = FileProvider.getUriForFile(app, "${app.packageName}.files", image)
            val uri = uriOf(file)
            fun share(image: File) = Intent(app, MainActivity::class.java).apply {
                val source = uriOf(image)
                action = Intent.ACTION_SEND
                type = "image/png"
                putExtra(Intent.EXTRA_STREAM, source)
                clipData = ClipData.newUri(app.contentResolver, image.name, source)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            ActivityScenario.launch<MainActivity>(share(file)).use { scenario ->
                val vm = editor(scenario)
                ui.waitUntil(30_000) { vm.imageIssue?.uri == uri }
                ui.onNodeWithText("Skip tour").assertDoesNotExist()
                assertTrue(prefs.getBoolean(pendingKey, false))
                app.startActivity(launcher())
                waitForTour()
                app.startActivity(share(interruption))
                val secondUri = uriOf(interruption)
                ui.waitUntil(10_000) { !vm.showGuidedTour && vm.imageIssue?.uri == secondUri && vm.importStatus == null }
                assertTrue("An incoming share interrupts practice without dismissing first use", prefs.getBoolean(pendingKey, false))
                app.startActivity(launcher())
                waitForTour()
                ui.onNodeWithText("Skip tour").tap()
            }
        } finally {
            file.delete()
            interruption.delete()
        }
    }
}
