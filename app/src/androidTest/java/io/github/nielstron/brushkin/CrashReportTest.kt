package io.github.nielstron.brushkin

import android.content.Intent
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import io.github.nielstron.brushkin.ui.EditorViewModel
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File

/** After a crash, the next launch offers a report before the editor (and GEGL and the GPU) start. */
class CrashReportTest {
    @get:Rule val ui = createEmptyComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    private fun savedJavaCrash() = File(context.noBackupFilesDir, "crash/java-crash.txt").apply {
        parentFile!!.mkdirs()
        writeText("time ${System.currentTimeMillis()}\nthread main\njava.lang.IllegalStateException: test crash\n\tat io.github.nielstron.brushkin.Example.run(Example.kt:1)")
    }

    @Test fun aSavedCrashIsReportedOnceUntilHandled() {
        savedJavaCrash()
        val report = CrashLog.pending(context)
        assertNotNull(report); report!!
        assertTrue(report.details, report.details.contains("IllegalStateException: test crash"))
        assertTrue(report.details, report.details.contains("Brushkin ${BuildConfig.VERSION_NAME}"))
        assertTrue(report.details, report.details.contains(android.os.Build.MODEL))
        CrashLog.handled(context, report)
        assertNull("Handled reports aren't offered again", CrashLog.pending(context))
    }

    @Test fun reportScreenComesFirstAndContinueStartsTheEditor() {
        savedJavaCrash()
        val report = CrashLog.pending(context)!!
        CrashLog.startupReport = report
        val intent = Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ActivityScenario.launch<MainActivity>(intent).use { scenario ->
            ui.onNodeWithText("Brushkin closed unexpectedly").assertExists()
            ui.onNodeWithText("IllegalStateException: test crash", substring = true).assertExists()
            ui.onNodeWithText("Continue").performClick()
            ui.waitForIdle()
            assertNull(CrashLog.startupReport)
            assertNull(CrashLog.pending(context))
            var vm: EditorViewModel? = null
            scenario.onActivity { vm = ViewModelProvider(it)[EditorViewModel::class.java] }
            ui.waitUntil(30_000) { !vm!!.startupLoading }
            ui.onNodeWithText("Brushkin closed unexpectedly").assertDoesNotExist()
        }
    }
}
