package com.example

import android.app.Application
import com.example.diagnostics.SingleLogFileWriter

class OpticaApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        // Note: Firebase App Check is intentionally NOT initialized here.
        // It is initialized inside MainActivity.onCreate(savedInstanceState) with launch intent.
        SingleLogFileWriter.init(this)
        SingleLogFileWriter.installUncaughtCrashHandler(this)
        SingleLogFileWriter.recordPreviousProcessExitIfNeeded(this)
    }
}
