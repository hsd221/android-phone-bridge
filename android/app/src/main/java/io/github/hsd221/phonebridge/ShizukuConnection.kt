package io.github.hsd221.phonebridge

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.SharedPreferences
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.RemoteException
import android.util.Log
import androidx.annotation.MainThread
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import rikka.shizuku.Shizuku

/** 主线程串行处理绑定、回调和释放。每次绑定用独立对象标识，只有实际的 Binder 调用进 IO。 */
internal class ShizukuConnection(
    context: Context,
    private val bind: (Shizuku.UserServiceArgs, ServiceConnection) -> Unit = Shizuku::bindUserService,
    private val unbind: (Shizuku.UserServiceArgs, ServiceConnection, Boolean) -> Unit = Shizuku::unbindUserService,
    private val idleMs: Long = 30_000,
) {
    private val prefs = BridgePrefs(context)
    private val support = ShizukuSupport(context)
    private val handler = Handler(Looper.getMainLooper())
    private val args = Shizuku.UserServiceArgs(ComponentName(context, BridgeUserService::class.java))
        .daemon(false).processNameSuffix("bridge").version(1)
    private var current: Binding? = null
    private var pendingDetach: Binding? = null

    private inner class Binding : ServiceConnection {
        val server = Shizuku.getBinder()
        val ready = CompletableDeferred<IBridgeUserService>()
        var remote: IBridgeUserService? = null
        var users = 0
        var idle: Runnable? = null
        @Volatile var failure: ToolFailure? = null
        val serverDeath = Shizuku.OnBinderDeadListener { disconnect(this, unavailable()) }
        val changes = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == "identity" || key == "shizukuEnabled") {
                disconnect(this, cancelled())
            }
        }

        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            if (current !== this) {
                // 服务端在冷启动期间退出，已经投递到主线程的旧 Binder 仍可能晚到。
                if (pendingDetach === this && binder != null) destroyHelper(IBridgeUserService.Stub.asInterface(binder))
                return
            }
            if (ready.isCompleted) return
            if (binder == null || !binder.isBinderAlive) {
                disconnect(this, unavailable())
                return
            }
            val bridge = IBridgeUserService.Stub.asInterface(binder)
            remote = bridge
            if (server !== Shizuku.getBinder()) disconnect(this, unavailable()) else ready.complete(bridge)
        }

        override fun onServiceDisconnected(name: ComponentName?) = disconnect(this, unavailable())

        fun checkAccess(ensure: () -> Unit) {
            failure?.let { throw it }
            if (!prefs.shizukuEnabled) throw cancelled()
            if (server !== Shizuku.getBinder() || !support.status().optBoolean("available")) throw unavailable()
            ensure()
            failure?.let { throw it }
        }

        fun release() {
            if (--users != 0 || current !== this) return
            if (remote == null) {
                disconnect(this, cancelled())
                return
            }
            val expiry = Runnable {
                if (current === this && users == 0) disconnect(this, cancelled())
            }
            idle = expiry
            handler.postDelayed(expiry, idleMs)
        }
    }

    @MainThread
    fun close() { current?.let { disconnect(it, cancelled()) } }

    private fun disconnect(binding: Binding, reason: ToolFailure) {
        if (current !== binding) return
        binding.failure = reason
        current = null
        binding.idle?.let(handler::removeCallbacks)
        prefs.preferences.unregisterOnSharedPreferenceChangeListener(binding.changes)
        Shizuku.removeBinderDeadListener(binding.serverDeath)
        pendingDetach = binding
        if (binding.server === Shizuku.getBinder() && binding.server?.isBinderAlive == true) {
            try { unbind(args, binding, true) }
            catch (error: RuntimeException) {
                Log.w(TAG, "UserService removal failed: ${error.javaClass.simpleName}")
                destroyHelper(binding.remote)
            }
            detach()
        } else {
            destroyHelper(binding.remote)
        }
        binding.ready.completeExceptionally(reason)
    }

    private fun destroyHelper(remote: IBridgeUserService?) {
        try { remote?.destroy() }
        catch (dead: RemoteException) { Log.d(TAG, "UserService already gone: ${dead.javaClass.simpleName}") }
    }

    // API 13.1.5 的 remove=true 只销毁进程，false 才清理客户端回调，且仍需要服务端在线。
    // 断线时留到下次绑定前补清，避免 SDK 以同一组件名复用旧回调集合。
    private fun detach() {
        val binding = pendingDetach ?: return
        try {
            unbind(args, binding, false)
            pendingDetach = null
        } catch (error: RuntimeException) {
            Log.w(TAG, "UserService detach failed: ${error.javaClass.simpleName}")
        }
    }

    private fun acquire(): Binding {
        if (!prefs.shizukuEnabled || !support.status().optBoolean("available")) {
            close()
            throw ToolFailure("SHIZUKU_UNAVAILABLE", text(R.string.err_shizuku_unavailable))
        }
        current?.let {
            if (it.server !== Shizuku.getBinder() || it.remote?.asBinder()?.isBinderAlive == false) {
                disconnect(it, unavailable())
            }
        }
        detach()
        if (pendingDetach != null) throw unavailable()
        val binding = current ?: Binding().also {
            current = it
            prefs.preferences.registerOnSharedPreferenceChangeListener(it.changes)
            Shizuku.addBinderDeadListener(it.serverDeath, handler)
            try { bind(args, it) }
            catch (error: RuntimeException) {
                Log.w(TAG, "UserService bind failed: ${error.javaClass.simpleName}")
                disconnect(it, unavailable())
            }
        }
        binding.idle?.let(handler::removeCallbacks)
        binding.idle = null
        binding.users++
        return binding
    }

    suspend fun <S, T> call(
        timeoutMs: Long,
        ensure: () -> Unit,
        endpoint: (IBridgeUserService) -> S,
        operation: Boolean = false,
        dispatch: (S) -> T,
    ): T = withContext(Dispatchers.Main.immediate) {
        val binding = acquire()
        var dispatched = false
        try {
            // 每个等待者只约束自己的 await，不能取消其他调用共用的 ready。
            val bridge = withTimeout(timeoutMs) { binding.ready.await() }
            ensure()
            val result = withContext(Dispatchers.IO) {
                val target = endpoint(bridge)
                binding.checkAccess(ensure)
                coroutineContext.ensureActive()
                dispatched = true
                dispatch(target)
            }
            if (!operation) binding.checkAccess(ensure)
            result
        } catch (_: RemoteException) {
            val reason = binding.failure ?: unavailable()
            disconnect(binding, reason)
            // 已派发的操作可能已经生效，不能因 Binder 断线让调用方改走无障碍重放。
            if (operation && dispatched) throw unavailable(outcomeUnknown = true)
            throw reason
        } catch (failure: ToolFailure) {
            if (failure.code == "SHIZUKU_UNAVAILABLE") disconnect(binding, failure)
            throw failure
        } finally {
            binding.release()
        }
    }

    private fun cancelled() = ToolFailure("CANCELLED", text(R.string.connection_or_auth_changed))
    private fun unavailable(outcomeUnknown: Boolean = false) =
        ToolFailure("SHIZUKU_UNAVAILABLE", text(R.string.err_shizuku_disconnected), outcomeUnknown)

    private companion object { const val TAG = "ShizukuConnection" }
}
