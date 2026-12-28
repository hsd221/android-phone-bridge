package io.github.hsd221.phonebridge

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Retains automatic/manual checks and pending prompts across rotation without holding an Activity. */
internal class UpdateCheckRequest(
    currentVersion: String = BuildConfig.VERSION_NAME,
    private val load: suspend () -> AppRelease = { AppUpdates.latest() },
) {
    private val current = AppVersion.parse(currentVersion)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var canPrompt = false
    var busy = false; private set
    var checked = false; private set
    var error: String? = null; private set
    var release: AppRelease? = null; private set
    val pendingPrompt: AppRelease? get() = if (canPrompt) release else null
    var changed: (() -> Unit)? = null

    fun start(promptOnLaunch: Boolean = false) {
        if (busy) return
        busy = true; checked = false; error = null; release = null
        canPrompt = promptOnLaunch
        changed?.invoke()
        scope.launch {
            try {
                val installed = current ?: throw UpdateCheckException(text(R.string.err_version_unknown))
                release = load().takeIf { it.version > installed }
                checked = true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error = failure.message ?: text(R.string.err_update_check_failed)
            } finally {
                busy = false; changed?.invoke()
            }
        }
    }

    fun dismissPrompt() { canPrompt = false }
    fun close() { changed = null; scope.cancel() }
}
