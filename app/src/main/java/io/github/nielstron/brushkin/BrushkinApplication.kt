package io.github.nielstron.brushkin

class BrushkinApplication : android.app.Application() {
    override fun onCreate() {
        super.onCreate()
        CrashLog.install(this)
        // After a crash, native setup waits until the report has been offered (MainActivity).
        CrashLog.startupReport = CrashLog.pending(this)
        if (CrashLog.startupReport == null) io.github.nielstron.brushkin.engine.NativeGegl.prepare(this)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (CrashLog.startupReport == null) io.github.nielstron.brushkin.engine.NativeGegl.trimMemory(level)
    }
}
