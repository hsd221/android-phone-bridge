package io.github.hsd221.phonebridge

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job

internal class AccessibilityDisconnected : CancellationException()

/** 每次系统绑定都有独立的生命周期。解绑时终止等待中的调用，即使 Android 不再回调。 */
internal class AccessibilitySession {
    private val lifetime = Job()

    fun disconnect() = lifetime.cancel()

    suspend fun <T> guard(operation: Boolean, call: suspend () -> T): T = try {
        coroutineScope {
            val request = coroutineContext.job
            val listener = lifetime.invokeOnCompletion { request.cancel(AccessibilityDisconnected()) }
            try {
                ensureActive()
                call()
            } finally {
                listener.dispose()
            }
        }
    } catch (_: AccessibilityDisconnected) {
        // 仅取消本次调用，保留父请求的超时、撤权和 Bridge 断线语义。
        currentCoroutineContext().ensureActive()
        throw AccessibilityState.DISCONNECTED_DURING_OPERATION.failure(outcomeUnknown = operation)
    }
}
