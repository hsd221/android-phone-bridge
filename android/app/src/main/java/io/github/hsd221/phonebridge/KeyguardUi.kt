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
    // Container and entry IDs are paired per profile; preflight only
    // accepts an entry under its own profile's container. ColorOS reuses
    // pwd_input_layout for both the wrapper layout and the password
    // EditText inside it, so that profile alone disambiguates by
    // isPassword; duplicate AOSP pinEntry/passwordEntry nodes keep
    // failing closed via singleOrNull.
    fun profiles(kind: UnlockKind): List<KeyguardProfile> = when (kind) {
        UnlockKind.PIN -> listOf(KeyguardProfile("keyguard_pin_view", "pinEntry"))
        UnlockKind.PASSWORD -> listOf(
            KeyguardProfile("keyguard_password_view", "passwordEntry"),
            KeyguardProfile(
                "oplusos_kgd_security_password_view",
                "pwd_input_layout",
                disambiguateByPassword = true,
            ),
        )
        UnlockKind.PATTERN -> listOf(KeyguardProfile("keyguard_pattern_view", "lockPatternView"))
    }

    fun entryIds(kind: UnlockKind): List<String> = profiles(kind).map { it.entryId }

    fun containerIds(kind: UnlockKind): List<String> = profiles(kind).map { it.containerId }

    // Presence markers only: bouncerPresent() checks whether any marker is
    // visible, not that it is unique, so the duplicated ColorOS entry ID
    // is fine here. The ColorOS container is included as well in case it
    // is visible before its entry is.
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
    private fun entryCandidates(
        searchRoot: AccessibilityNodeInfo,
        owner: String,
        profile: KeyguardProfile,
    ): List<AccessibilityNodeInfo> =
        searchRoot.findAccessibilityNodeInfosByViewId("$owner:id/${profile.entryId}")
            .filter {
                it.packageName?.toString() == owner && it.isVisibleToUser && it.isEnabled
            }

    fun entry(root: AccessibilityNodeInfo, kind: UnlockKind): AccessibilityNodeInfo? {
        val owner = root.packageName?.toString() ?: return null
        // No container check here (preflight pairs container and entry);
        // selection is still per profile, so isPassword disambiguation
        // applies only to the ColorOS pwd_input_layout candidates and
        // candidates under two profiles stay ambiguous.
        val observations = KeyguardIds.profiles(kind).map { profile ->
            KeyguardProfileObservation(
                profile,
                containerPresent = true,
                candidates = entryCandidates(root, owner, profile),
            )
        }
        return KeyguardEntrySelection.matchedEntry(observations) { it.isPassword }
    }

    /**
     * Whether [root]'s matched password profile is the ColorOS one.
     * Derived from the matched (container, entry) profile only, so every
     * caller agrees regardless of which root helper returned the root.
     */
    fun isColorOsPassword(root: AccessibilityNodeInfo): Boolean {
        val owner = root.packageName?.toString() ?: return false
        val observations = KeyguardIds.profiles(UnlockKind.PASSWORD).map { profile ->
            val container = node(root, profile.containerId)
            KeyguardProfileObservation(
                profile,
                containerPresent = container != null,
                candidates = container?.let { entryCandidates(it, owner, profile) } ?: emptyList(),
            )
        }
        val field = KeyguardEntrySelection.matchedEntry(observations) { it.isPassword } ?: return false
        return observations.any {
            it.profile.disambiguateByPassword && it.containerPresent && it.candidates.contains(field)
        }
    }

    /**
     * Root of a ready ColorOS password bouncer, or null. Enforces the
     * same checks as [systemRoot] — keyguard package + system app,
     * single container, entry searched inside that container's subtree,
     * field visible/enabled/focused with non-empty bounds, window bounds
     * non-empty, and no higher-layer window obstructing the field — so
     * falling back to it after a [systemRoot] obstruction rejection
     * cannot bypass that rejection. [requireEmpty] is dropped only for
     * the confirm re-check after credential entry.
     */
    fun colorOsPasswordRoot(
        windows: List<AccessibilityWindowInfo>,
        requireEmpty: Boolean = true,
    ): AccessibilityNodeInfo? {
        if (!keyguard.isKeyguardLocked || !context.getSystemService(PowerManager::class.java).isInteractive) return null
        val profile = KeyguardIds.profiles(UnlockKind.PASSWORD).first { it.disambiguateByPassword }
        val visibleWindows = windows.filter { it.displayId == Display.DEFAULT_DISPLAY }
        // Unlike systemRoot's firstOrNull, every window is tried: the
        // ColorOS container may sit in a later keyguard window than the
        // first entry-bearing one, and each candidate window must pass
        // the full container/focus/obstruction checks before returning.
        for (window in visibleWindows) {
            val root = window.root ?: continue
            val owner = root.packageName?.toString() ?: continue
            if (owner !in keyguardPackages || !root.isVisibleToUser) continue
            if (Rect().also(window::getBoundsInScreen).isEmpty) continue
            val info = context.packageManager.getApplicationInfo(owner, 0)
            if (info.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0) continue
            val containers = root.findAccessibilityNodeInfosByViewId("$owner:id/${profile.containerId}")
                .filter { it.packageName?.toString() == owner && it.isVisibleToUser && it.isEnabled }
            val container = containers.singleOrNull() ?: continue
            val candidates = container.findAccessibilityNodeInfosByViewId("$owner:id/${profile.entryId}")
                .filter { it.packageName?.toString() == owner }
                .map { field ->
                    val bounds = Rect().also(field::getBoundsInScreen)
                    ColorOsFieldObservation(
                        isPassword = field.isPassword,
                        isVisible = field.isVisibleToUser,
                        isEmpty = field.text.isNullOrEmpty(),
                        isEnabled = field.isEnabled,
                        isFocused = field.isFocused,
                        boundsNonEmpty = !bounds.isEmpty,
                        obstructed = !bounds.isEmpty && visibleWindows.any { other ->
                            other.layer > window.layer &&
                                Rect.intersects(bounds, Rect().also(other::getBoundsInScreen)) &&
                                other.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD &&
                                other.root?.packageName?.toString() !in keyguardPackages &&
                                other.root?.packageName?.toString() != context.packageName
                        },
                    )
                }
            val ready = if (requireEmpty) {
                ColorOsBouncer.ready(containers.size, candidates)
            } else {
                ColorOsBouncer.confirmReady(containers.size, candidates)
            }
            if (ready) return root
        }
        return null
    }

    fun pinEmptyControls(root: AccessibilityNodeInfo): List<PinEmptyControl> {
        val owner = root.packageName?.toString() ?: return emptyList()
        return PinAutoConfirmPolicy.emptyControlIds.flatMap { id ->
            root.findAccessibilityNodeInfosByViewId("$owner:id/$id")
                .filter { it.packageName?.toString() == owner }
                .map { PinEmptyControl(id, it.isVisibleToUser, it.isEnabled, it.isClickable) }
        }
    }

    fun preflight(root: AccessibilityNodeInfo, kind: UnlockKind, pinDigits: Set<Char> = ('0'..'9').toSet(), keyEventInjection: Boolean = false): PinSubmission? {
        val owner = root.packageName?.toString()
            ?: unsupported(UnlockDiagnostics.Reason.CONTAINER_UNAVAILABLE)
        // Pair container and entry per profile: candidates are searched in
        // the matched container's subtree, so an entry is only accepted
        // under its own profile's container, never mixed across profiles.
        val observations = KeyguardIds.profiles(kind).map { profile ->
            val container = node(root, profile.containerId)
            KeyguardProfileObservation(
                profile,
                containerPresent = container != null,
                candidates = container?.let { entryCandidates(it, owner, profile) } ?: emptyList(),
            )
        }
        if (observations.none { it.containerPresent }) {
            unsupported(UnlockDiagnostics.Reason.CONTAINER_UNAVAILABLE)
        }
        // Null here covers absent, ambiguous and duplicated non-password
        // ColorOS candidates: all ENTRY_UNAVAILABLE. A single non-password
        // field is selected and refused below as ENTRY_NOT_PROTECTED.
        val field = KeyguardEntrySelection.matchedEntry(observations) { it.isPassword }
            ?: unsupported(UnlockDiagnostics.Reason.ENTRY_UNAVAILABLE)
        val colorOs = observations.any {
            it.profile.disambiguateByPassword && it.containerPresent && it.candidates.contains(field)
        }
        when (kind) {
            UnlockKind.PIN -> {
                if (!field.isPassword) unsupported(UnlockDiagnostics.Reason.ENTRY_NOT_PROTECTED)
                if (!field.text.isNullOrEmpty()) existingInput()
                if (pinDigits.any { node(root, "key$it")?.isClickable != true }) unsupported(UnlockDiagnostics.Reason.DIGIT_CONTROL_UNAVAILABLE)
                if (node(root, "key_enter")?.isClickable == true) return PinSubmission.EXPLICIT_ENTER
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
                if (!field.text.isNullOrEmpty()) existingInput()
                // Only the Shizuku key-event transport may skip the
                // editable/SET_TEXT/IME_ENTER contract, and only on the
                // ColorOS profile whose field is pre-selected (device
                // evidence: enabled/focused/bounds pass; editable/action
                // exposure was never proven either way). The accessibility
                // transport keeps the full contract and fails closed here
                // rather than later at entry time.
                if (colorOs && keyEventInjection && !field.isFocused) {
                    // Key events go to the focused window only; an unfocused
                    // ColorOS field would silently swallow the credential.
                    unsupported(UnlockDiagnostics.Reason.ENTRY_NOT_FOCUSED)
                }
                if (!(colorOs && keyEventInjection)) {
                    if (!field.isEditable) unsupported(UnlockDiagnostics.Reason.ENTRY_NOT_EDITABLE)
                    if (field.actionList.none { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT } ||
                        field.actionList.none { it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id }) unsupported(UnlockDiagnostics.Reason.PASSWORD_ACTION_UNAVAILABLE)
                }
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
