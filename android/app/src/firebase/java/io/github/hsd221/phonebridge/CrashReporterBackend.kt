package io.github.hsd221.phonebridge

import android.content.Context
import android.util.Log
import com.google.firebase.FirebaseApp
import com.google.firebase.crashlytics.FirebaseCrashlytics

internal object CrashReporterBackend : CrashReportBackend {
    override val available: Boolean = true

    override fun enable(context: Context, clearPending: Boolean) {
        runCatching {
            val app = ensureInitialized(context) ?: return
            check(app.name == FirebaseApp.DEFAULT_APP_NAME)
            val crashlytics = FirebaseCrashlytics.getInstance()
            if (clearPending) {
                // 先停用采集再清理，避免旧残留偏好在删除前触发补传。
                crashlytics.setCrashlyticsCollectionEnabled(false)
                crashlytics.deleteUnsentReports()
            }
            crashlytics.setCrashlyticsCollectionEnabled(true)
        }.onFailure { error ->
            Log.w("CrashReporting", "Crashlytics enable failed: ${error.javaClass.simpleName}")
        }
    }

    override fun disable(context: Context) {
        runCatching {
            // 未在当前进程初始化过时无需为了关闭而主动初始化 Firebase。
            if (FirebaseApp.getApps(context).isEmpty()) return
            val crashlytics = FirebaseCrashlytics.getInstance()
            crashlytics.setCrashlyticsCollectionEnabled(false)
            crashlytics.deleteUnsentReports()
        }.onFailure { error ->
            Log.w("CrashReporting", "Crashlytics disable failed: ${error.javaClass.simpleName}")
        }
    }

    private fun ensureInitialized(context: Context): FirebaseApp? {
        FirebaseApp.getApps(context).firstOrNull()?.let { return it }
        return FirebaseApp.initializeApp(context) ?: run {
            Log.w("CrashReporting", "FirebaseApp configuration unavailable")
            null
        }
    }
}
