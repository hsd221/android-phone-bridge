package io.github.hsd221.phonebridge

import android.annotation.SuppressLint
import android.app.Application
import android.content.Context

internal enum class CrashReportChoice(val key: String) {
    UNDECIDED("undecided"),
    ENABLED("enabled"),
    DISABLED("disabled");

    companion object {
        fun from(raw: String?): CrashReportChoice =
            entries.firstOrNull { it != UNDECIDED && it.key == raw } ?: UNDECIDED
    }
}

internal interface CrashReportStore {
    fun read(): CrashReportChoice
    fun save(choice: CrashReportChoice): Boolean
}

internal interface CrashReportBackend {
    val available: Boolean
    fun enable(context: Context, clearPending: Boolean)
    fun disable(context: Context)
}

/** 单独保存，避免触发 BridgeService 的授权变更监听。 */
@SuppressLint("ApplySharedPref")
internal class CrashReportingPrefs(context: Context) : CrashReportStore {
    private val preferences = context.getSharedPreferences("crash_reporting", Context.MODE_PRIVATE)

    override fun read(): CrashReportChoice = CrashReportChoice.from(preferences.getString("choice", null))

    override fun save(choice: CrashReportChoice): Boolean {
        require(choice != CrashReportChoice.UNDECIDED) { "Crash report choice must be explicit" }
        return preferences.edit().putString("choice", choice.key).commit()
    }
}

/** 仅控制主进程崩溃/ANR 上报的显式开关；不接管或上报工具错误日志。 */
internal object CrashReporting {
    val available: Boolean get() = CrashReporterBackend.available

    fun isMainProcess(processName: String?, packageName: String): Boolean = processName == packageName

    fun shouldPrompt(available: Boolean, choice: CrashReportChoice): Boolean =
        available && choice == CrashReportChoice.UNDECIDED

    fun initializeIfEnabled(context: Context) {
        if (!available || !isMainProcess(Application.getProcessName(), context.packageName)) return
        val appContext = context.applicationContext ?: context
        initializeIfEnabled(
            available = true,
            mainProcess = true,
            store = CrashReportingPrefs(context),
            enable = { clearPending -> CrashReporterBackend.enable(appContext, clearPending) },
        )
    }

    internal fun initializeIfEnabled(
        available: Boolean,
        mainProcess: Boolean,
        store: CrashReportStore,
        enable: (clearPending: Boolean) -> Unit,
    ) {
        if (!available || !mainProcess) return
        if (store.read() == CrashReportChoice.ENABLED) enable(false)
    }

    fun applyChoice(
        context: Context,
        choice: CrashReportChoice,
        store: CrashReportStore,
        backend: CrashReportBackend = CrashReporterBackend,
        mainProcess: Boolean = isMainProcess(Application.getProcessName(), context.packageName),
    ): Boolean {
        val appContext = context.applicationContext ?: context
        return applyChoice(
            choice = choice,
            store = store,
            available = backend.available,
            mainProcess = mainProcess,
            enable = { clearPending -> backend.enable(appContext, clearPending) },
            disable = { backend.disable(appContext) },
        )
    }

    internal fun applyChoice(
        choice: CrashReportChoice,
        store: CrashReportStore,
        available: Boolean,
        mainProcess: Boolean,
        enable: (clearPending: Boolean) -> Unit,
        disable: () -> Unit,
    ): Boolean {
        require(choice != CrashReportChoice.UNDECIDED) { "Crash report choice must be explicit" }
        val previous = store.read()
        if (!store.save(choice)) return false
        if (available && mainProcess) {
            if (choice == CrashReportChoice.ENABLED) {
                // 从未选择或关闭切换为开启时清理旧本地缓存，避免补传同意前产生的报告。
                enable(previous != CrashReportChoice.ENABLED)
            } else {
                disable()
            }
        }
        return true
    }
}
