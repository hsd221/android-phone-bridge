package io.github.hsd221.phonebridge

import android.content.Context

/** 未提供 google-services.json 时的零依赖空实现。 */
internal object CrashReporterBackend : CrashReportBackend {
    override val available: Boolean = false
    override fun enable(context: Context, clearPending: Boolean) = Unit
    override fun disable(context: Context) = Unit
}
