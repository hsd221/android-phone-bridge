package io.github.hsd221.phonebridge

import android.app.Application

class BridgeApplication : Application() {
    internal val shizukuConnection by lazy { ShizukuConnection(this) }

    override fun onCreate() {
        super.onCreate()
        I18n.initialize(this)
        CrashReporting.initializeIfEnabled(this)
    }
}
