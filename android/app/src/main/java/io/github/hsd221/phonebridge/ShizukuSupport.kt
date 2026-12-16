package io.github.hsd221.phonebridge

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.Process
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import rikka.shizuku.Shizuku
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class ShizukuSupport(private val context: Context) {
    fun status(): JSONObject {
        return try {
            val running = Shizuku.pingBinder()
            val granted = running && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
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
    private fun releaseUserService(args: Shizuku.UserServiceArgs, connection: ServiceConnection?) {
        if (connection == null) return
        fun unbind(remove: Boolean) {
            try { Shizuku.unbindUserService(args, connection, remove) }
            catch (error: RuntimeException) {
                Log.w("ShizukuSupport", "UserService unbind failed (remove=$remove): ${error.javaClass.simpleName}")
            }
        }
        // API 13.1.5 的 remove=true 只通知服务端销毁进程。同步清掉本地连接，
        // 避免旧 Binder 的异步死亡回调中断下一次绑定，或取消时留下未连接的回调。
        unbind(remove = true)
        unbind(remove = false)
    }
    internal suspend fun installedApps(prefs: BridgePrefs): Map<String, String>? {
        fun enabled() = prefs.shizukuEnabled && status().optBoolean("available")
        if (!enabled()) return null
        val args = Shizuku.UserServiceArgs(ComponentName(context, ShizukuCatalogService::class.java))
            .daemon(false).processNameSuffix("app-catalog").version(2)
        var connection: ServiceConnection? = null
        return try {
            withTimeoutOrNull(8000) {
                val reader = suspendCancellableCoroutine<IAppCatalog> { continuation ->
                    connection = object : ServiceConnection {
                        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                            if (continuation.isActive) continuation.resume(IAppCatalog.Stub.asInterface(binder))
                        }
                        override fun onServiceDisconnected(name: ComponentName?) {
                            if (continuation.isActive) continuation.resumeWithException(ToolFailure("SHIZUKU_UNAVAILABLE", text(R.string.err_shizuku_disconnected)))
                        }
                    }
                    Shizuku.bindUserService(args, connection!!)
                }
                withContext(Dispatchers.IO) {
                    if (!enabled() || reader.uid() != 2000) return@withContext null
                    val data = reader.installedApps() ?: return@withContext null
                    if (!enabled()) return@withContext null
                    val labels = JSONObject(data)
                    labels.keys().asSequence().associateWith { labels.getString(it) }.takeIf { it.isNotEmpty() }
                }
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { null } // 权限页会提示增强不可用，保留本机列表。
        finally { releaseUserService(args, connection) }
    }
    suspend fun readClipboard(ensure: () -> Unit): JSONObject? {
        if (!status().optBoolean("available")) return null
        val args = Shizuku.UserServiceArgs(ComponentName(context, ShizukuClipboardService::class.java))
            .daemon(false).processNameSuffix("clipboard-read").version(2)
        var connection: ServiceConnection? = null
        try {
            // A cold shell process can need several seconds on slower devices;
            // the enclosing request deadline and cancellation still apply.
            val reader = withTimeout(10000) {
                suspendCancellableCoroutine<IClipboardReader> { continuation ->
                    connection = object : ServiceConnection {
                        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                            if (continuation.isActive) continuation.resume(IClipboardReader.Stub.asInterface(binder))
                        }
                        override fun onServiceDisconnected(name: ComponentName?) {
                            if (continuation.isActive) continuation.resumeWithException(ToolFailure("SHIZUKU_UNAVAILABLE", text(R.string.err_shizuku_disconnected)))
                        }
                    }
                    Shizuku.bindUserService(args, connection!!)
                }
            }
            ensure()
            if (reader.uid() != 2000) return null
            val value = withContext(Dispatchers.IO) { ensure(); reader.readText(Process.myUid() / 100000) }
            ensure()
            return value?.takeIf { it.length <= 65536 }?.let(::JSONObject)
        } finally { releaseUserService(args, connection) }
    }
    suspend fun launch(component: ComponentName, ensure: () -> Unit): JSONObject {
        if (!status().optBoolean("available")) throw ToolFailure("SHIZUKU_UNAVAILABLE", text(R.string.err_shizuku_unavailable))
        val args = Shizuku.UserServiceArgs(ComponentName(context, ShizukuLauncherService::class.java)).daemon(false).processNameSuffix("launcher").version(2)
        var connection: ServiceConnection? = null
        try {
            val launcher = withTimeout(8000) {
                suspendCancellableCoroutine<IAppLauncher> { continuation ->
                    connection = object : ServiceConnection {
                        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                            if (continuation.isActive) continuation.resume(IAppLauncher.Stub.asInterface(binder))
                        }
                        override fun onServiceDisconnected(name: ComponentName?) {
                            if (continuation.isActive) continuation.resumeWithException(ToolFailure("SHIZUKU_UNAVAILABLE", text(R.string.err_shizuku_disconnected)))
                        }
                    }
                    Shizuku.bindUserService(args, connection!!)
                }
            }
            ensure()
            if (launcher.uid() != 2000) throw ToolFailure("SHIZUKU_UNAVAILABLE", text(R.string.err_shizuku_nonroot_only))
            val result = withContext(Dispatchers.IO) { ensure(); launcher.launch(component.packageName, component.className) }
            if (result != 0) throw ToolFailure("ACTION_REJECTED", text(R.string.err_shizuku_launch_failed, result), outcomeUnknown = result == -4)
            return JSONObject().put("accepted", true).put("path", "shizuku")
        } finally { releaseUserService(args, connection) }
    }

    /** Execute one fixed ADB-equivalent primitive through a shell-UID UserService. */
    suspend fun input(action: (IAdbTools) -> Int, ensure: () -> Unit): JSONObject? {
        if (!status().optBoolean("available")) return null
        val args = Shizuku.UserServiceArgs(ComponentName(context, ShizukuAdbService::class.java))
            .daemon(false).processNameSuffix("adb-input").version(3)
        var connection: ServiceConnection? = null
        try {
            val adb = withTimeout(5000) {
                suspendCancellableCoroutine<IAdbTools> { continuation ->
                    connection = object : ServiceConnection {
                        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                            if (continuation.isActive) continuation.resume(IAdbTools.Stub.asInterface(binder))
                        }
                        override fun onServiceDisconnected(name: ComponentName?) {
                            if (continuation.isActive) continuation.resumeWithException(ToolFailure("SHIZUKU_UNAVAILABLE", text(R.string.err_shizuku_disconnected)))
                        }
                    }
                    Shizuku.bindUserService(args, connection!!)
                }
            }
            ensure()
            if (adb.uid() != 2000) throw ToolFailure("SHIZUKU_UNAVAILABLE", text(R.string.err_shizuku_nonroot_only))
            val result = withContext(Dispatchers.IO) { ensure(); action(adb) }
            if (result != 0) throw ToolFailure("ACTION_REJECTED", text(R.string.err_adb_input_failed, result), outcomeUnknown = result == -4)
            return JSONObject().put("accepted", true).put("path", "adb")
        } finally { releaseUserService(args, connection) }
    }
}
