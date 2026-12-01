package io.github.nielstron.brushkin

import android.app.Activity
import android.content.Intent
import android.os.Bundle

/**
 * Receives images opened or shared from other apps and hands them to the one editor. Android puts
 * an activity started for a result (Immich's share does that) into the caller's task, ignoring
 * singleTask, so sharing straight to MainActivity made a second editor there, on the same tabs.
 */
class IncomingActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Fresh flags: no forwarded result. The sender's grants are passed on to the editor; adding
        // one it didn't give would throw, as Brushkin can't grant what it can't read.
        val grants = intent.flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        startActivity(Intent(intent).setClass(this, MainActivity::class.java).setFlags(Intent.FLAG_ACTIVITY_NEW_TASK or grants))
        finish()
    }
}
