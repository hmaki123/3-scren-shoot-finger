package com.fasha.threefingershot

import android.app.Application

/**
 * Minimal Application entry point that installs lightweight crash diagnostics across
 * all app processes (`:main`, `:watchdog`, `:lens`, `:recorder`) with zero idle overhead.
 */
class ThreeFingerApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        CrashDiagnosticsHelper.install(this)
    }
}
