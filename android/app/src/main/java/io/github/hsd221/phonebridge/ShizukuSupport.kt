package io.github.hsd221.phonebridge

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Process
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuProvider

class ShizukuSupport(private val context: Context) {
    private val connection get() = (context.applicationContext as BridgeApplication).shizukuConnection

    fun status(): JSONObject {
        return try {
            val running = Shizuku.pingBinder()
            val granted = running && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED &&
                context.checkSelfPermission(ShizukuProvider.PERMISSION) == PackageManager.PERMISSION_GRANTED
            val uid = if (granted) Shizuku.getUid() else -1
            JSONObject().put("running", running).put("permissionGranted", granted).put("uid", uid)
                .put("available", granted && uid == 2000).put("enhancement", "explicit_app_launch_local_unlock_and_clipboard_read")
                .put("restartRequiredAfterReboot", true)
        } catch (_: Exception) { JSONObject().put("running", false).put("permissionGranted", false).put("available", false) }
    }
    fun requestPermission() {
        if (!Shizuku.pingBinder()) throw ToolFailure("SHIZUKU_UNAVAILABLE", text(R.string.err_shizuku_start_required))
        Shizuku.requestPermission(101)
    }
    private fun checkUid(uid: Int) {
        if (uid != 2000) throw ToolFailure("SHIZUKU_UNAVAILABLE", text(R.string.err_shizuku_nonroot_only))
    }

    internal suspend fun installedApps(prefs: BridgePrefs): Map<String, String>? {
        if (!prefs.shizukuEnabled) return null
        return try {
            withTimeoutOrNull(8000) {
                connection.call(8000, {}, { it.catalog().also { reader -> checkUid(reader.uid()) } }) { reader ->
                    val data = reader.installedApps() ?: return@call null
                    val labels = JSONObject(data)
                    labels.keys().asSequence().associateWith { labels.getString(it) }.takeIf { it.isNotEmpty() }
                }
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { null } // 权限页会提示增强不可用，保留本机列表。
    }

    suspend fun readClipboard(ensure: () -> Unit): JSONObject? {
        if (!status().optBoolean("available")) return null
        val value = connection.call(10000, ensure, { it.clipboard().also { reader -> checkUid(reader.uid()) } }) {
            it.readText(Process.myUid() / 100000)
        }
        return value?.takeIf { it.length <= 65536 }?.let(::JSONObject)
    }

    suspend fun launch(component: ComponentName, ensure: () -> Unit): JSONObject {
        val result = connection.call(8000, ensure, { it.launcher().also { launcher -> checkUid(launcher.uid()) } },
            operation = true) { it.launch(component.packageName, component.className) }
        if (result != 0) throw ToolFailure("ACTION_REJECTED", text(R.string.err_shizuku_launch_failed, result), outcomeUnknown = result == -4)
        return JSONObject().put("accepted", true).put("path", "shizuku")
    }

    suspend fun input(action: (IAdbTools) -> Int, ensure: () -> Unit): JSONObject? {
        if (!status().optBoolean("available")) return null
        val result = connection.call(5000, ensure, { it.input().also { adb -> checkUid(adb.uid()) } },
            operation = true, dispatch = action)
        if (result != 0) throw ToolFailure("ACTION_REJECTED", text(R.string.err_adb_input_failed, result), outcomeUnknown = result == -4)
        return JSONObject().put("accepted", true).put("path", "adb")
    }
}
