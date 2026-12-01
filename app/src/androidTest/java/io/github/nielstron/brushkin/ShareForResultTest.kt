package io.github.nielstron.brushkin

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import io.github.nielstron.brushkin.ui.EditorViewModel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Shares from another app that asks for a result, as Immich does; Android then ignores singleTask. */
class ShareForResultTest {
    @get:Rule val ui = editorComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext
    private val testPackage = instrumentation.context.packageName

    /** A 400×300 image in another app, readable only with a grant (ShareProvider). */
    private val shared = Uri.parse("content://$testPackage.shares/test64-flat.png")

    private fun editor(): EditorViewModel {
        val vm = ui.runOnUiThread { ViewModelProvider(ui.activity)[EditorViewModel::class.java] }
        ui.waitUntil(30_000) { !vm.startupLoading }
        return vm
    }

    private fun shareForResult(share: Intent) {
        app.startActivity(Intent().setClassName(testPackage, ShareForResultActivity::class.java.name)
            .putExtra("share", share.setPackage(app.packageName)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private fun editors(): Int {
        var n = 0
        instrumentation.runOnMainSync {
            val monitor = ActivityLifecycleMonitorRegistry.getInstance()
            n = listOf(Stage.CREATED, Stage.STARTED, Stage.RESUMED, Stage.PAUSED, Stage.STOPPED, Stage.RESTARTED)
                .sumOf { stage -> monitor.getActivitiesInStage(stage).count { it is MainActivity } }
        }
        return n
    }

    @Test fun grantedShareOpensInTheOneEditor() = runBlocking {
        val vm = editor()
        try {
            // With the stream in ClipData too, which a sender's startActivity adds by itself (it skips
            // intents like this one, whose extras arrived parcelled), so the grant covers it.
            shareForResult(Intent(Intent.ACTION_SEND).setType("image/png").putExtra(Intent.EXTRA_STREAM, shared)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION).apply { clipData = ClipData.newRawUri(null, shared) })
            ui.waitUntil(30_000) { vm.tabs.active.name == "test64-flat.png" && vm.importStatus == null }
            assertNull("Read through the grant the sender gave", vm.imageIssue)
            assertEquals(400 to 300, vm.engine.stack.let { it.width to it.height })
            assertEquals("No second editor in the sharing app's task", 1, editors())
        } finally {
            if (vm.tabs.active.name == "test64-flat.png") vm.tabs.close(vm.tabs.active).join()
        }
    }

    @Test fun shareWithoutAGrantReportsTheImageInsteadOfCrashing() {
        val vm = editor()
        try {
            shareForResult(Intent(Intent.ACTION_VIEW).setDataAndType(shared, "image/png"))
            ui.waitUntil(30_000) { vm.imageIssue?.uri == shared && vm.importStatus == null }
            assertTrue("Offers the file picker instead of a bug report", vm.imageIssue!!.noAccess)
            assertEquals(1, editors())
        } finally {
            ui.runOnIdle { vm.imageIssue = null }
        }
    }
}
