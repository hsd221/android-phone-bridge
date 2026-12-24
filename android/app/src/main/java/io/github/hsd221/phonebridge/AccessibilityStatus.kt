package io.github.hsd221.phonebridge

import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import org.json.JSONObject

internal enum class AccessibilityState(val messageId: Int) {
    DISABLED(R.string.err_accessibility_required),
    ENABLED_BUT_DISCONNECTED(R.string.permission_allowed_disconnected),
    SETTING_UNREADABLE(R.string.err_accessibility_unavailable),
    CONNECTED(R.string.permission_allowed_connected),
    DISCONNECTED_DURING_OPERATION(R.string.err_accessibility_interrupted);

    fun failure(outcomeUnknown: Boolean = false): ToolFailure {
        check(this != CONNECTED)
        return ToolFailure("ACCESSIBILITY_UNAVAILABLE", text(messageId), outcomeUnknown, reason = name)
    }
}

// 系统可保存完整或缩写的组件名。读取失败时保留未知状态，避免提示用户重复授权。
internal fun accessibilityEnabled(full: String, short: String, read: () -> String?): Boolean? {
    val services = try { read() } catch (_: RuntimeException) { return null }
    return services?.splitToSequence(':')?.any { it == full || it == short }
}

internal class AccessibilityStatus(val enabled: Boolean?, val connected: Boolean) {
    val state = when {
        connected -> AccessibilityState.CONNECTED
        enabled == true -> AccessibilityState.ENABLED_BUT_DISCONNECTED
        enabled == false -> AccessibilityState.DISABLED
        else -> AccessibilityState.SETTING_UNREADABLE
    }
    val messageId get() = if (connected && enabled != true) R.string.connected else state.messageId

    fun toJson(): JSONObject = JSONObject().put("state", state.name)
        .put("enabled", enabled ?: JSONObject.NULL).put("connected", connected)

    companion object {
        fun read(context: Context, connected: Boolean = PhoneAccessibilityService.instance != null): AccessibilityStatus {
            val service = ComponentName(context, PhoneAccessibilityService::class.java)
            val enabled = accessibilityEnabled(service.flattenToString(), service.flattenToShortString()) {
                Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            }
            return AccessibilityStatus(enabled, connected)
        }
    }
}

internal fun requireAccessibility(context: Context): PhoneAccessibilityService =
    PhoneAccessibilityService.instance ?: throw AccessibilityStatus.read(context, connected = false).state.failure()
