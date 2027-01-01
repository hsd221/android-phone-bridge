package io.github.hsd221.phonebridge

import android.app.KeyguardManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.graphics.Rect
import android.os.PowerManager
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo

/**
 * Credential control IDs per OEM profile. AOSP IDs come first; ColorOS
 * (Oplus) password bouncer IDs were verified on a realme P1 5G,
 * Android 16/ColorOS. PIN and pattern stay AOSP-only until a ColorOS
 * device provides evidence for those surfaces.
 */
internal object KeyguardIds {
    fun entryIds(kind: UnlockKind): List<String> = when (kind) {
        UnlockKind.PIN -> listOf("pinEntry")
        // ColorOS reuses pwd_input_layout for both the wrapper layout and
        // the password EditText inside it; entry selection below prefers
        // the password node so the duplicate ID stays unambiguous.
        UnlockKind.PASSWORD -> listOf("passwordEntry", "pwd_input_layout")
        UnlockKind.PATTERN -> listOf("lockPatternView")
    }

    fun containerIds(kind: UnlockKind): List<String> = when (kind) {
        UnlockKind.PIN -> listOf("keyguard_pin_view")
        UnlockKind.PASSWORD -> listOf("keyguard_password_view", "oplusos_kgd_security_password_view")
        UnlockKind.PATTERN -> listOf("keyguard_pattern_view")
    }

    // Presence markers only: entry IDs plus the ColorOS password container,
    // whose entry ID is duplicated on a wrapper and so is not unique alone.
    val bouncerIds: List<String> =
        UnlockKind.entries.flatMap { entryIds(it) } + "oplusos_kgd_security_password_view"
}

/** The same trust, overlap and empty-entry checks protect both local input transports. */
internal class KeyguardUi(private val context: Context) {
    private val keyguard = context.getSystemService(KeyguardManager::class.java)
    val keyguardPackages = setOf("com.android.systemui", "com.android.keyguard")
    fun bouncerPresent(windows: List<AccessibilityWindowInfo>): Boolean = windows.any { window ->
        if (window.displayId != Display.DEFAULT_DISPLAY) return@any false
        val root = window.root ?: return@any false
        val owner = root.packageName?.toString() ?: return@any false
        if (owner !in keyguardPackages) return@any false
        // 只看控件标识和可见性。即使控件被禁用或遮挡，也不能视作键盘不存在。
        KeyguardIds.bouncerIds.any { id ->
            root.findAccessibilityNodeInfosByViewId("$owner:id/$id").any { it.isVisibleToUser }
        }
    }

    fun systemRoot(windows: List<AccessibilityWindowInfo>, allowInputMethod: Boolean = false): AccessibilityNodeInfo? {
        if (!keyguard.isKeyguardLocked || !context.getSystemService(PowerManager::class.java).isInteractive) return null
        // UnlockActivity wakes the device and, without a local credential, lets
        // Android dismiss keyguard. It can therefore become rootInActiveWindow;
        // resolve the actual keyguard from the window list instead of trusting focus.
        val visibleWindows = windows.filter { it.displayId == Display.DEFAULT_DISPLAY }
        val target = visibleWindows.firstOrNull { window ->
            val root = window.root ?: return@firstOrNull false
            val owner = root.packageName?.toString()
            owner in keyguardPackages && root.isVisibleToUser && !Rect().also(window::getBoundsInScreen).isEmpty &&
                UnlockKind.entries.any { entry(root, it) != null }
        } ?: return null
        val root = target.root ?: return null
        val owner = root.packageName?.toString() ?: return null
        val info = context.packageManager.getApplicationInfo(owner, 0)
        if (info.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0) return null
        val inputBounds = Rect()
        UnlockKind.entries.mapNotNull { entry(root, it) }.forEach { inputBounds.union(Rect().also(it::getBoundsInScreen)) }
        if (entry(root, UnlockKind.PIN) != null) {
            (('0'..'9').map { "key$it" } + "key_enter").mapNotNull { node(root, it) }
                .forEach { inputBounds.union(Rect().also(it::getBoundsInScreen)) }
        }
        if (inputBounds.isEmpty) return null
        // Navigation/gesture bars may be owned by the launcher and sit above keyguard.
        // Only windows intersecting the actual credential controls can intercept input;
        // never whitelist the entire launcher or any other third-party application.
        if (visibleWindows.any { window ->
                window.layer > target.layer && Rect.intersects(inputBounds, Rect().also(window::getBoundsInScreen)) &&
                    !(allowInputMethod && window.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) &&
                    window.root?.packageName?.toString() !in keyguardPackages &&
                    window.root?.packageName?.toString() != context.packageName
            }) return null
        return root
    }

    fun node(root: AccessibilityNodeInfo, id: String): AccessibilityNodeInfo? {
        val owner = root.packageName?.toString() ?: return null
        return root.findAccessibilityNodeInfosByViewId("$owner:id/$id").singleOrNull {
            it.packageName?.toString() == owner && it.isVisibleToUser && it.isEnabled
        }
    }
    fun entry(root: AccessibilityNodeInfo, kind: UnlockKind): AccessibilityNodeInfo? {
        val owner = root.packageName?.toString() ?: return null
        val candidates = KeyguardIds.entryIds(kind).flatMap { id ->
            root.findAccessibilityNodeInfosByViewId("$owner:id/$id")
                .filter { it.packageName?.toString() == owner && it.isVisibleToUser && it.isEnabled }
        }
        // ColorOS duplicates the entry ID on a non-password wrapper layout;
        // the actual credential field is the password node. Ambiguity among
        // password nodes still fails closed via singleOrNull. A field that
        // is not password-protected is returned as-is so preflight can
        // refuse it explicitly instead of treating it as absent.
        val pool = if (kind == UnlockKind.PATTERN) candidates
            else candidates.filter { it.isPassword }.ifEmpty { candidates }
        return pool.singleOrNull()
    }

    fun pinEmptyControls(root: AccessibilityNodeInfo): List<PinEmptyControl> {
        val owner = root.packageName?.toString() ?: return emptyList()
        return PinAutoConfirmPolicy.emptyControlIds.flatMap { id ->
            root.findAccessibilityNodeInfosByViewId("$owner:id/$id")
                .filter { it.packageName?.toString() == owner }
                .map { PinEmptyControl(id, it.isVisibleToUser, it.isEnabled, it.isClickable) }
        }
    }

    fun preflight(root: AccessibilityNodeInfo, kind: UnlockKind, pinDigits: Set<Char> = ('0'..'9').toSet()): PinSubmission? {
        if (KeyguardIds.containerIds(kind).none { node(root, it) != null }) {
            unsupported(UnlockDiagnostics.Reason.CONTAINER_UNAVAILABLE)
        }
        val field = entry(root, kind) ?: unsupported(UnlockDiagnostics.Reason.ENTRY_UNAVAILABLE)
        when (kind) {
            UnlockKind.PIN -> {
                if (!field.isPassword) unsupported(UnlockDiagnostics.Reason.ENTRY_NOT_PROTECTED)
                if (!field.text.isNullOrEmpty()) existingInput()
                if (pinDigits.any { node(root, "key$it")?.isClickable != true }) unsupported(UnlockDiagnostics.Reason.DIGIT_CONTROL_UNAVAILABLE)
                if (node(root, "key_enter")?.isClickable == true) return PinSubmission.EXPLICIT_ENTER
                val owner = root.packageName?.toString() ?: unsupported()
                // Do not reinterpret a disabled/ambiguous confirmation control as
                // auto-confirm. The supported MIUI profile has no Enter control.
                if (root.findAccessibilityNodeInfosByViewId("$owner:id/key_enter").isNotEmpty()) {
                    unsupported(UnlockDiagnostics.Reason.CONFIRM_CONTROL_UNAVAILABLE)
                }
                val keys = ('0'..'9').map { digit ->
                    val key = node(root, "key$digit")
                    PinDigitKey(digit, key?.contentDescription?.toString(), key?.isClickable == true)
                }
                val emptyControls = pinEmptyControls(root)
                val deleteVisible = root.findAccessibilityNodeInfosByViewId("$owner:id/delete_button").any { it.isVisibleToUser }
                when (PinAutoConfirmPolicy.check(keys, emptyControls, deleteVisible)) {
                    PinAutoConfirmCheck.SUPPORTED -> return PinSubmission.AUTO_CONFIRM
                    PinAutoConfirmCheck.INPUT_PRESENT -> existingInput()
                    PinAutoConfirmCheck.EMPTY_STATE_UNKNOWN -> {
                        UnlockDiagnostics.refused(when (PinAutoConfirmPolicy.emptyControlCheck(emptyControls)) {
                            PinEmptyControlCheck.MISSING -> UnlockDiagnostics.Reason.BACK_CONTROL_MISSING
                            PinEmptyControlCheck.HIDDEN -> UnlockDiagnostics.Reason.BACK_CONTROL_HIDDEN
                            PinEmptyControlCheck.DISABLED -> UnlockDiagnostics.Reason.BACK_CONTROL_DISABLED
                            PinEmptyControlCheck.AMBIGUOUS -> UnlockDiagnostics.Reason.BACK_CONTROL_AMBIGUOUS
                            else -> UnlockDiagnostics.Reason.BACK_CONTROL_NOT_ACTIONABLE
                        })
                        throw ToolFailure("USER_UNLOCK_REQUIRED", text(R.string.err_pin_field_unverified))
                    }
                    PinAutoConfirmCheck.KEYPAD_UNVERIFIED -> unsupported(UnlockDiagnostics.Reason.AUTO_CONFIRM_UNVERIFIED)
                }
            }
            UnlockKind.PASSWORD -> {
                if (!field.isPassword) unsupported(UnlockDiagnostics.Reason.ENTRY_NOT_PROTECTED)
                if (!field.isEditable) unsupported(UnlockDiagnostics.Reason.ENTRY_NOT_EDITABLE)
                if (!field.text.isNullOrEmpty()) existingInput()
                if (field.actionList.none { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT } ||
                    field.actionList.none { it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id }) unsupported(UnlockDiagnostics.Reason.PASSWORD_ACTION_UNAVAILABLE)
            }
            UnlockKind.PATTERN -> {
                val bounds = Rect().also(field::getBoundsInScreen)
                if (bounds.width() < 90 || bounds.height() < 90) unsupported(UnlockDiagnostics.Reason.PATTERN_BOUNDS_INVALID)
            }
        }
        return null
    }
    fun existingInput(): Nothing {
        UnlockDiagnostics.refused(UnlockDiagnostics.Reason.ENTRY_NOT_EMPTY)
        throw ToolFailure("USER_UNLOCK_REQUIRED", text(R.string.err_lock_field_not_empty))
    }
    fun unsupported(reason: UnlockDiagnostics.Reason = UnlockDiagnostics.Reason.UNRECOGNIZED): Nothing {
        UnlockDiagnostics.refused(reason)
        throw ToolFailure("UNLOCK_UNSUPPORTED", text(R.string.err_unlock_unsupported))
    }

}
