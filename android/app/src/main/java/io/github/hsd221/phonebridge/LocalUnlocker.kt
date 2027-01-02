package io.github.hsd221.phonebridge

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.app.KeyguardManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.os.UserManager
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONObject
import kotlin.coroutines.resume

internal enum class RevealPhase { WAKE_READY, BEFORE_SWIPE, AFTER_SWIPE, FOUND_BOUNCER }

private fun missingBouncer(): Nothing = throw ToolFailure("UNLOCK_UI_UNAVAILABLE", text(R.string.err_unlock_keyboard_missing))

internal enum class BouncerState {
    UNLOCKED, VISIBLE, UNVERIFIED, NOT_OBSERVED;

    // 只有上滑后始终没看到验证控件，才可交给 Shizuku 的独立窗口列表预检。
    fun afterReveal(swiped: Boolean, shizukuEnabled: Boolean): BouncerState = when (this) {
        UNLOCKED, VISIBLE -> this
        UNVERIFIED -> missingBouncer()
        NOT_OBSERVED -> if (swiped && shizukuEnabled) this else missingBouncer()
    }
}

// 密码框可能早于输入法窗口出现。只比较窗口状态，不保留节点或输入内容。
internal class PasswordWindowStability {
    private var windowId: Int? = null
    private var imeVisible = false
    private var sinceMs = 0L

    fun observe(windowId: Int?, imeVisible: Boolean, nowMs: Long): Boolean {
        if (this.windowId != windowId || this.imeVisible != imeVisible) {
            this.windowId = windowId
            this.imeVisible = imeVisible
            sinceMs = nowMs
        }
        return windowId != null && nowMs - sinceMs >= 200
    }
}

/** All credential handling stays inside the APK; remote tools cannot inspect this tree. */
class LocalUnlocker internal constructor(
    private val context: Context,
    private val prefs: BridgePrefs,
    private val onReveal: suspend (RevealPhase) -> Unit = {},
) {
    companion object {
        fun screenState(context: Context): JSONObject {
            val keyguard = context.getSystemService(KeyguardManager::class.java)
            return JSONObject().put("interactive", context.getSystemService(PowerManager::class.java).isInteractive)
                .put("keyguardLocked", keyguard.isKeyguardLocked).put("deviceLocked", keyguard.isDeviceLocked)
                .put("secure", keyguard.isDeviceSecure).put("userUnlocked", context.getSystemService(UserManager::class.java).isUserUnlocked)
        }
    }
    private val keyguard = context.getSystemService(KeyguardManager::class.java)
    private val store = LocalUnlockStore(context)

    suspend fun unlock(ensure: () -> Unit): JSONObject {
        var activity: UnlockActivity? = null
        var input: LocalCredentialInput? = null
        var accessibilityInfo: Pair<PhoneAccessibilityService, Int>? = null
        fun checkAccess() {
            ensure()
            prefs.policy().requireTool("phone_unlock")
            activity?.ensureNotCancelled()
            val original = accessibilityInfo?.first
            if (original != null && PhoneAccessibilityService.instance !== original) {
                throw AccessibilityState.DISCONNECTED_DURING_OPERATION.failure(outcomeUnknown = true)
            }
        }
        checkAccess()
        UnlockDiagnostics.begin()
        var attempted = false
        try {
            if (!context.getSystemService(UserManager::class.java).isUserUnlocked) {
                throw ToolFailure("USER_UNLOCK_REQUIRED", text(R.string.err_initial_unlock_required))
            }
            if (!keyguard.isKeyguardLocked && !keyguard.isDeviceLocked && context.getSystemService(PowerManager::class.java).isInteractive) return success("already_unlocked")
            if (keyguard.isKeyguardLocked && store.retryBlocked) {
                throw ToolFailure("UNLOCK_RETRY_BLOCKED", text(R.string.err_unlock_retry_blocked))
            }
            val accessibility = requireAccessibility(context)
            accessibilityInfo = accessibility to accessibility.serviceInfo.flags
            accessibility.serviceInfo = accessibility.serviceInfo.apply {
                flags = flags or AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
            }
            val credential: UnlockCredential
            val bouncer: BouncerState
            if (context.getSystemService(PowerManager::class.java).isInteractive && bouncerPresent(accessibility)) {
                // Opening a show-when-locked activity can hide an existing bouncer
                // and clear a user's partial entry. Do not disturb that surface.
                credential = store.read() ?: throw ToolFailure("USER_UNLOCK_REQUIRED", text(R.string.err_current_unlock_required))
                val root = systemRoot(accessibility, allowInputMethod = credential.kind == UnlockKind.PASSWORD)
                    ?: (if (credential.kind == UnlockKind.PASSWORD && prefs.shizukuEnabled) {
                        ui.colorOsPasswordRoot(keyguardWindows(accessibility))
                    } else null)
                    ?: unsupported()
                if (entry(root, credential.kind) == null) unsupported()
                UnlockDiagnostics.stage(UnlockDiagnostics.Stage.WAITING_FOR_BOUNCER)
                bouncer = BouncerState.VISIBLE
            } else {
                // OEMs can cancel a system-dismiss request while hiding its bouncer.
                // Configured local credentials use the verified reveal path directly;
                // phones without a local credential retain Android's system dismissal.
                val systemDismiss = !store.configured
                UnlockDiagnostics.waking(systemDismiss)
                val opened = UnlockActivity.open(accessibility, ::checkAccess, systemDismiss)
                activity = opened
                onReveal(RevealPhase.WAKE_READY)
                checkAccess()
                // Give Android time to wake or complete a trusted/system dismissal.
                repeat(10) {
                    checkAccess()
                    if (!keyguard.isKeyguardLocked && !keyguard.isDeviceLocked && context.getSystemService(PowerManager::class.java).isInteractive) return success("system")
                    delay(100)
                }
                credential = store.read()
                    ?: throw ToolFailure("USER_UNLOCK_REQUIRED", text(R.string.err_local_credential_required))
                bouncer = awaitBouncer(accessibility, opened, credential.kind, ::checkAccess)
                if (bouncer == BouncerState.UNLOCKED) return success("system")
            }
            if (bouncer == BouncerState.VISIBLE) onReveal(RevealPhase.FOUND_BOUNCER)
            checkAccess()
            UnlockDiagnostics.stage(UnlockDiagnostics.Stage.PREFLIGHT)
            val prepared = prepareCredentialInput(
                openPreferred = { if (prefs.shizukuEnabled) ShizukuCredentialInput.open(context, ::checkAccess) else null },
                credential = credential,
                ensure = ::checkAccess,
                // A disconnected preparation may have taken time. Always acquire
                // a fresh system surface before the accessibility fallback.
                fallbackPreflight = {
                    val fresh = systemRoot(accessibility, credential.kind == UnlockKind.PASSWORD)
                        ?: if (bouncer == BouncerState.NOT_OBSERVED) missingBouncer() else unsupported()
                    preflight(fresh, credential)
                },
            )
            input = prepared.input
            val pinSubmission = prepared.submission
            if (bouncer == BouncerState.NOT_OBSERVED) onReveal(RevealPhase.FOUND_BOUNCER)
            checkAccess()
            store.beginAttempt()
            attempted = true
            UnlockDiagnostics.enteringCredential()
            if (input != null) {
                input.enter(credential, pinSubmission, ensure = {
                    checkAccess()
                    if (!prefs.shizukuEnabled) throw ToolFailure("UNLOCK_INTERRUPTED", text(R.string.err_shizuku_disabled))
                }, isUnlocked = { !keyguard.isKeyguardLocked && !keyguard.isDeviceLocked })
            } else {
                when (credential.kind) {
                    UnlockKind.PIN -> enterPin(accessibility, credential.value, checkNotNull(pinSubmission), ::checkAccess)
                    UnlockKind.PASSWORD -> enterPassword(accessibility, credential.value, ::checkAccess)
                    UnlockKind.PATTERN -> enterPattern(accessibility, credential.value, ::checkAccess)
                }
            }
            UnlockDiagnostics.stage(UnlockDiagnostics.Stage.VERIFYING)
            repeat(60) {
                checkAccess()
                if (!keyguard.isKeyguardLocked && !keyguard.isDeviceLocked) {
                    store.allowNextAttempt()
                    return success(if (input == null) "local_credential" else "shizuku")
                }
                delay(100)
            }
            throw ToolFailure("UNLOCK_FAILED", text(R.string.err_unlock_unconfirmed), true)
        } catch (failure: ToolFailure) {
            UnlockDiagnostics.finish(failure.code)
            throw if (attempted) failure.withUnknownOutcome() else failure
        } catch (failure: CancellationException) {
            UnlockDiagnostics.finish(if (failure is AccessibilityDisconnected) "ACCESSIBILITY_UNAVAILABLE" else "CANCELLED")
            throw failure
        } catch (failure: Exception) {
            UnlockDiagnostics.finish("EXECUTION_FAILED")
            throw failure
        } finally {
            input?.close()
            accessibilityInfo?.let { (service, flags) ->
                runCatching { service.serviceInfo = service.serviceInfo.apply { this.flags = flags } }
            }
            activity?.finishAndRemoveTask()
            PhoneAccessibilityService.instance?.invalidate()
        }
    }

    private fun success(path: String): JSONObject {
        UnlockDiagnostics.finish("SUCCESS")
        return JSONObject().put("unlocked", true).put("path", path).put("screen", screenState(context))
    }

    private val ui = KeyguardUi(context)
    private fun keyguardWindows(accessibility: PhoneAccessibilityService): List<AccessibilityWindowInfo> {
        // 唤醒窗口退出和系统键盘出现时，窗口变更通知可能晚于手势完成回调。
        if (Build.VERSION.SDK_INT >= 33) accessibility.clearCache()
        return accessibility.windows
    }
    private fun systemRoot(accessibility: PhoneAccessibilityService, allowInputMethod: Boolean = false) =
        ui.systemRoot(keyguardWindows(accessibility), allowInputMethod)
    private fun node(root: AccessibilityNodeInfo, id: String) = ui.node(root, id)
    private fun entry(root: AccessibilityNodeInfo, kind: UnlockKind) = ui.entry(root, kind)

    private suspend fun waitForBouncer(accessibility: PhoneAccessibilityService, kind: UnlockKind, timeoutMs: Long, ensure: () -> Unit): BouncerState {
        var deadline = SystemClock.elapsedRealtime() + timeoutMs
        var unverifiedGraceUsed = false
        val passwordWindow = if (kind == UnlockKind.PASSWORD) PasswordWindowStability() else null
        var state = BouncerState.NOT_OBSERVED
        while (true) {
            ensure()
            if (!keyguard.isKeyguardLocked && !keyguard.isDeviceLocked) return BouncerState.UNLOCKED
            val windows = keyguardWindows(accessibility)
            val root = ui.systemRoot(windows, allowInputMethod = kind == UnlockKind.PASSWORD)
                ?: if (kind == UnlockKind.PASSWORD && prefs.shizukuEnabled) ui.colorOsPasswordRoot(windows) else null
            val field = root?.let { entry(it, kind) }
            if (passwordWindow == null) {
                if (field != null) return BouncerState.VISIBLE
            } else {
                if (field?.isPassword == true && !field.text.isNullOrEmpty()) ui.existingInput()
                val imeVisible = windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
                if (passwordWindow.observe(field?.windowId, imeVisible, SystemClock.elapsedRealtime())) return BouncerState.VISIBLE
            }
            // 曾看见未通过校验的控件，后续空快照不能把它变回“没看见”。
            if (state == BouncerState.NOT_OBSERVED && (root != null || ui.bouncerPresent(windows))) state = BouncerState.UNVERIFIED
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0) {
                // Controls were seen but no verifiable field yet: on a slow
                // surface the reveal animation may still be settling. Poll
                // one bounded grace period before failing closed; the field
                // checks above still gate any VISIBLE return.
                if (state == BouncerState.UNVERIFIED && !unverifiedGraceUsed) {
                    unverifiedGraceUsed = true
                    deadline = SystemClock.elapsedRealtime() + 2000
                    continue
                }
                return state
            }
            delay(minOf(100, remaining))
        }
    }

    private fun bouncerPresent(accessibility: PhoneAccessibilityService) = ui.bouncerPresent(keyguardWindows(accessibility))

    private suspend fun awaitBouncer(accessibility: PhoneAccessibilityService, activity: UnlockActivity, kind: UnlockKind, ensure: () -> Unit): BouncerState {
        UnlockDiagnostics.stage(UnlockDiagnostics.Stage.WAITING_FOR_BOUNCER)
        val initial = waitForBouncer(accessibility, kind, 1500, ensure)
        if (initial == BouncerState.VISIBLE || initial == BouncerState.UNLOCKED) return initial
        if (UnlockActivity.dismissStatus == "cancelled") throw ToolFailure("USER_UNLOCK_REQUIRED", text(R.string.err_system_unlock_cancelled))
        // Existing controls may belong to another lock method or be obstructed. A
        // swipe could submit a partial pattern, so never swipe in that state.
        if (initial == BouncerState.UNVERIFIED || bouncerPresent(accessibility)) unsupported()

        // Some OEMs wake the phone without showing credentials in response to
        // requestDismissKeyguard. Remove our helper, then reveal the real keyguard.
        activity.releaseToKeyguard()
        delay(300)
        ensure()
        if (!keyguard.isKeyguardLocked && !keyguard.isDeviceLocked) return BouncerState.UNLOCKED
        val reveal = awaitRevealWindow(accessibility, ensure)
        if (reveal) {
            onReveal(RevealPhase.BEFORE_SWIPE)
            ensure()
            // Notifications intercept the reveal swipe on ColorOS
            // (device-verified 2027-01-02: swipe alone expands the shade;
            // the accessibility dismiss-shade global action does not
            // collapse the ColorOS keyguard shade; shell collapse plus an
            // accessibility swipe still did not reveal, while shell
            // collapse plus a shell-injected swipe reveals reliably).
            // Obstruction is verified before any reveal action, and
            // waitForBouncer must still verify the bouncer before any
            // credential step, whichever reveal path runs.
            revealBounds(accessibility)
            UnlockDiagnostics.revealing()
            val shellDispatched = prefs.shizukuEnabled &&
                ShizukuCredentialInput.revealBouncer(context, ensure)
            if (shellDispatched) {
                // Dispatch success is not reveal success: on AOSP the shell
                // swipe can be ignored (API 35 emulator, CI 2027-01-02), so
                // verify the bouncer actually appeared before trusting it.
                // Only a clean NOT_OBSERVED with no bouncer controls present
                // may fall back; UNVERIFIED could be a partial pattern, and
                // a second swipe there is never safe.
                when (val state = waitForBouncer(accessibility, kind, 3000, ensure)) {
                    BouncerState.VISIBLE, BouncerState.UNLOCKED -> {
                        UnlockDiagnostics.revealPath(UnlockDiagnostics.Reveal.SHIZUKU)
                        onReveal(RevealPhase.AFTER_SWIPE)
                        ensure()
                        return state.afterReveal(reveal, prefs.shizukuEnabled)
                    }
                    BouncerState.UNVERIFIED -> missingBouncer()
                    BouncerState.NOT_OBSERVED -> {
                        if (bouncerPresent(accessibility)) unsupported()
                        UnlockDiagnostics.revealPath(
                            UnlockDiagnostics.Reveal.SHIZUKU_FAILED_ACCESSIBILITY,
                        )
                        accessibilityReveal(accessibility, ensure)
                    }
                }
            } else {
                if (prefs.shizukuEnabled) {
                    UnlockDiagnostics.revealPath(UnlockDiagnostics.Reveal.SHIZUKU_FAILED)
                } else {
                    UnlockDiagnostics.revealPath(UnlockDiagnostics.Reveal.ACCESSIBILITY)
                }
                accessibilityReveal(accessibility, ensure)
            }
            onReveal(RevealPhase.AFTER_SWIPE)
            ensure()
        }
        return waitForBouncer(accessibility, kind, 8000, ensure).afterReveal(reveal, prefs.shizukuEnabled)
    }

    private suspend fun accessibilityReveal(accessibility: PhoneAccessibilityService, ensure: () -> Unit) {
        if (Build.VERSION.SDK_INT >= 31) {
            accessibility.performGlobalAction(
                AccessibilityService.GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE,
            )
            delay(300)
        }
        ensure()
        // Obstruction re-verified immediately before the gesture, including
        // after a failed shell reveal attempt.
        val bounds = revealBounds(accessibility)
        val x = bounds.exactCenterX()
        val path = Path().apply {
            moveTo(x, bounds.top + bounds.height() * .72f)
            lineTo(x, bounds.top + bounds.height() * .28f)
        }
        dispatchLocalGesture(accessibility, path, 500, ensure)
    }

    private suspend fun awaitRevealWindow(accessibility: PhoneAccessibilityService, ensure: () -> Unit): Boolean {
        UnlockDiagnostics.stage(UnlockDiagnostics.Stage.WAITING_FOR_KEYGUARD)
        // Finishing the helper can briefly leave windows with null roots. Wait for
        // a verifiable system surface; never substitute guessed coordinates.
        val deadline = SystemClock.elapsedRealtime() + 2000
        var refusal: ToolFailure? = null
        while (SystemClock.elapsedRealtime() < deadline) {
            ensure()
            if ((!keyguard.isKeyguardLocked && !keyguard.isDeviceLocked) || bouncerPresent(accessibility)) return false
            try { revealBounds(accessibility); return true }
            catch (failure: ToolFailure) {
                if (failure.code != "UNLOCK_UNSUPPORTED") throw failure
                refusal = failure
            }
            delay(100)
        }
        throw refusal ?: ToolFailure("UNLOCK_UNSUPPORTED", text(R.string.err_lock_screen_unconfirmed))
    }

    private fun revealBounds(accessibility: PhoneAccessibilityService): Rect {
        val windows = keyguardWindows(accessibility).filter { it.displayId == Display.DEFAULT_DISPLAY }
        if (!keyguard.isKeyguardLocked || !keyguard.isDeviceLocked || !context.getSystemService(PowerManager::class.java).isInteractive || ui.bouncerPresent(windows)) {
            throw ToolFailure("UNLOCK_INTERRUPTED", text(R.string.err_keyguard_reveal_stopped))
        }
        val metrics = accessibility.resources.displayMetrics
        val target = windows.firstOrNull { window ->
            val root = window.root ?: return@firstOrNull false
            val owner = root.packageName?.toString() ?: return@firstOrNull false
            val bounds = Rect().also(window::getBoundsInScreen)
            owner in ui.keyguardPackages && root.isVisibleToUser && window.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY &&
                bounds.width() >= metrics.widthPixels * .8f && bounds.height() >= metrics.heightPixels * .8f
        } ?: throw ToolFailure("UNLOCK_UNSUPPORTED", text(R.string.err_keyguard_wallpaper_unverified))
        val owner = target.root?.packageName?.toString() ?: unsupported()
        val info = context.packageManager.getApplicationInfo(owner, 0)
        if (info.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0) unsupported()
        val bounds = Rect().also(target::getBoundsInScreen)
        val swipeBounds = Rect(
            (bounds.exactCenterX() - 2).toInt(), (bounds.top + bounds.height() * .28f).toInt(),
            (bounds.exactCenterX() + 2).toInt(), (bounds.top + bounds.height() * .72f).toInt(),
        )
        if (windows.any { window ->
                window.layer > target.layer && Rect.intersects(swipeBounds, Rect().also(window::getBoundsInScreen)) &&
                    window.root?.packageName?.toString() !in ui.keyguardPackages
            }) throw ToolFailure("UNLOCK_UNSUPPORTED", text(R.string.err_keyguard_swipe_obstructed))
        return bounds
    }

    private fun preflight(root: AccessibilityNodeInfo, credential: UnlockCredential) =
        ui.preflight(root, credential.kind, credential.value.toSet())
    private fun unsupported(reason: UnlockDiagnostics.Reason = UnlockDiagnostics.Reason.UNRECOGNIZED): Nothing = ui.unsupported(reason)

    private fun currentRoot(accessibility: PhoneAccessibilityService, ensure: () -> Unit, allowInputMethod: Boolean = false): AccessibilityNodeInfo {
        ensure()
        return systemRoot(accessibility, allowInputMethod) ?: throw ToolFailure("UNLOCK_INTERRUPTED", text(R.string.err_local_input_stopped))
    }

    private suspend fun enterPin(accessibility: PhoneAccessibilityService, value: String, submission: PinSubmission, ensure: () -> Unit) {
        var entered = false
        enterPinOnce(value, submission, ensure,
            isUnlocked = { !keyguard.isKeyguardLocked && !keyguard.isDeviceLocked },
            clickDigit = { digit ->
                val root = currentRoot(accessibility, ensure)
                if (entry(root, UnlockKind.PIN)?.isPassword != true) unsupported(UnlockDiagnostics.Reason.ENTRY_NOT_PROTECTED)
                if (submission == PinSubmission.AUTO_CONFIRM) {
                    if (!entered) {
                        // Recheck emptiness at the first action, after the latch
                        // was saved. Do not append to a user's intervening input.
                        if (preflight(root, UnlockCredential(UnlockKind.PIN, value)) != PinSubmission.AUTO_CONFIRM) {
                            throw ToolFailure("UNLOCK_INTERRUPTED", text(R.string.err_local_input_stopped))
                        }
                    } else {
                        val deleteActionable = node(root, "delete_button")?.isClickable == true
                        if (!PinAutoConfirmPolicy.canContinue(ui.pinEmptyControls(root), deleteActionable)) {
                            throw ToolFailure("UNLOCK_INTERRUPTED", text(R.string.err_local_input_stopped))
                        }
                    }
                }
                val key = node(root, "key$digit") ?: unsupported(UnlockDiagnostics.Reason.DIGIT_CONTROL_UNAVAILABLE)
                if (!key.isClickable || (submission == PinSubmission.AUTO_CONFIRM && key.contentDescription?.toString() != digit.toString())) {
                    unsupported(UnlockDiagnostics.Reason.DIGIT_CONTROL_UNAVAILABLE)
                }
                ensure()
                if (!key.performAction(AccessibilityNodeInfo.ACTION_CLICK)) throw ToolFailure("UNLOCK_INTERRUPTED", text(R.string.err_pin_input_rejected))
                entered = true
            },
            confirm = {
                val root = currentRoot(accessibility, ensure)
                if (entry(root, UnlockKind.PIN) == null) unsupported(UnlockDiagnostics.Reason.ENTRY_UNAVAILABLE)
                ensure()
                if (node(root, "key_enter")?.performAction(AccessibilityNodeInfo.ACTION_CLICK) != true) throw ToolFailure("UNLOCK_INTERRUPTED", text(R.string.err_pin_confirm_rejected))
            },
        )
    }

    private fun enterPassword(accessibility: PhoneAccessibilityService, value: String, ensure: () -> Unit) {
        ensure()
        if (!keyguard.isKeyguardLocked && !keyguard.isDeviceLocked) return
        val root = currentRoot(accessibility, ensure, allowInputMethod = true)
        val field = entry(root, UnlockKind.PASSWORD) ?: unsupported()
        ensure()
        if (!field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
            })) throw ToolFailure("UNLOCK_INTERRUPTED", text(R.string.err_password_input_rejected))
        ensure()
        if (!keyguard.isKeyguardLocked && !keyguard.isDeviceLocked) return
        val fresh = entry(currentRoot(accessibility, ensure, allowInputMethod = true), UnlockKind.PASSWORD) ?: unsupported()
        ensure()
        if (!fresh.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)) throw ToolFailure("UNLOCK_INTERRUPTED", text(R.string.err_password_confirm_rejected))
    }

    private suspend fun enterPattern(accessibility: PhoneAccessibilityService, value: String, ensure: () -> Unit) {
        ensure()
        if (!keyguard.isKeyguardLocked && !keyguard.isDeviceLocked) return
        val field = entry(currentRoot(accessibility, ensure), UnlockKind.PATTERN) ?: unsupported()
        val bounds = Rect().also(field::getBoundsInScreen)
        val path = Path()
        value.forEachIndexed { index, char ->
            val point = char - '1'
            val x = bounds.left + bounds.width() * ((point % 3 + .5f) / 3)
            val y = bounds.top + bounds.height() * ((point / 3 + .5f) / 3)
            if (index == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        val gesture = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, (value.length * 120L).coerceAtLeast(600))).build()
        dispatchLocalGesture(accessibility, gesture, ensure)
    }

    private suspend fun dispatchLocalGesture(accessibility: PhoneAccessibilityService, path: Path, durationMs: Long, ensure: () -> Unit) {
        val gesture = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, durationMs)).build()
        dispatchLocalGesture(accessibility, gesture, ensure)
    }

    private suspend fun dispatchLocalGesture(accessibility: PhoneAccessibilityService, gesture: GestureDescription, ensure: () -> Unit) {
        ensure()
        val completed = suspendCancellableCoroutine { continuation ->
            val accepted = accessibility.dispatchGesture(gesture, object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) { if (continuation.isActive) continuation.resume(true) }
                override fun onCancelled(gestureDescription: GestureDescription?) { if (continuation.isActive) continuation.resume(false) }
            }, null)
            if (!accepted && continuation.isActive) continuation.resume(false)
        }
        if (!completed) throw ToolFailure("UNLOCK_INTERRUPTED", text(R.string.err_unlock_gesture_cancelled))
    }
}
