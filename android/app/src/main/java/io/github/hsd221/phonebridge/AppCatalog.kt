package io.github.hsd221.phonebridge

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import android.view.inputmethod.InputMethodManager
import java.text.Collator

/** 只在无障碍服务存活期间保留最近被拒的实际窗口包名，不记录界面内容。 */
internal class DeniedApps {
    private val recent = linkedSetOf<String>()

    @Synchronized fun record(pkg: String) {
        if (pkg == BuildConfig.APPLICATION_ID || !isAppPackage(pkg)) return
        recent.remove(pkg)
        recent.add(pkg)
        if (recent.size > 12) recent.remove(recent.first())
    }

    @Synchronized fun snapshot() = recent.toList().asReversed()
    @Synchronized fun clear() = recent.clear()
}

internal data class AppEntry(
    val packageName: String,
    val label: String,
    val imeLabel: String? = null,
    val recentlyDenied: Boolean = false,
    val fromShizuku: Boolean = false,
) {
    fun matches(query: String) = label.contains(query, true) || packageName.contains(query, true) ||
        imeLabel?.contains(query, true) == true
}

internal fun appCatalog(
    installed: Map<String, String>,
    inputMethods: Map<String, String>,
    configured: Set<String>,
    denied: List<String>,
    shell: Map<String, String>,
): List<AppEntry> {
    val collator = Collator.getInstance()
    return (installed.keys + inputMethods.keys + configured + denied + shell.keys)
        .filter { it != BuildConfig.APPLICATION_ID && isAppPackage(it) }
        .map { pkg ->
            val label = sequenceOf(installed[pkg], inputMethods[pkg], shell[pkg])
                .filterNotNull().firstOrNull { it.isNotBlank() && it != pkg } ?: pkg
            AppEntry(pkg, label, inputMethods[pkg], pkg in denied,
                fromShizuku = pkg in shell && pkg !in installed && pkg !in inputMethods)
        }
        .sortedWith(compareBy<AppEntry> { denied.indexOf(it.packageName).takeIf { index -> index >= 0 } ?: Int.MAX_VALUE }
            .thenBy(collator) { it.label }.thenBy { it.packageName })
}

@SuppressLint("QueryPermissionsNeeded")
internal fun Context.localApps(): Map<String, String> = packageManager.getInstalledApplications(0).associate { app ->
    app.packageName to runCatching { app.loadLabel(packageManager).toString() }.getOrDefault(app.packageName)
}

internal fun Context.inputMethods(): Map<String, String> {
    val methods = mutableMapOf<String, String>()
    // 厂商可能单独过滤输入法列表或当前输入法设置，两个来源分别尝试。
    val current = runCatching { Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD) }.getOrNull()
    current?.let(ComponentName::unflattenFromString)?.packageName?.let { methods[it] = it }
    val installed = runCatching { getSystemService(InputMethodManager::class.java).inputMethodList }.getOrDefault(emptyList())
    installed.forEach { ime ->
        methods[ime.packageName] = runCatching { ime.loadLabel(packageManager).toString() }.getOrDefault(ime.packageName)
    }
    return methods
}
