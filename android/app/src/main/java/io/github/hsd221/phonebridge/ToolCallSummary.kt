package io.github.hsd221.phonebridge

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Rect
import android.view.WindowManager
import org.json.JSONObject

/** 仅在本次调用内使用。控件在操作后可能已经消失，不能事后再查当前窗口。 */
internal class CallTarget {
    var app: String? = null
    var node: Rect? = null

    /** 仅在工具校验和执行成功后生成摘要。通知不持有参数、节点、坐标或返回值。 */
    fun summary(context: Context, tool: String, args: JSONObject): CallSummary {
        val action = when {
            tool == "phone_tap" && args.optInt("durationMs") >= 500 -> R.string.call_hold
            tool == "phone_gesture" && args.has("secondPath") -> R.string.call_two_fingers
            tool == "phone_gesture" && args.optInt("holdMs") > 0 -> R.string.call_drag
            tool == "phone_key" -> when (args.optString("key")) {
                "HOME" -> R.string.call_home
                "BACK" -> R.string.call_back
                "ENTER" -> R.string.call_enter
                "TAB" -> R.string.call_tab
                else -> R.string.call_key
            }
            else -> actionName(tool)
        }
        val label = app?.let { appLabel(context, it) }
        if (node == null && tool != "phone_tap" && tool != "phone_swipe" && tool != "phone_gesture") return CallSummary(tool, action, label)
        val screen = context.getSystemService(WindowManager::class.java).currentWindowMetrics.bounds
        fun region(x: Int, y: Int) = screenRegion(x - screen.left, y - screen.top, screen.width(), screen.height())
        if (tool == "phone_gesture") {
            val path = args.getJSONArray("path")
            fun at(index: Int) = path.getJSONArray(index).let { region(it.getInt(0), it.getInt(1)) }
            return CallSummary(tool, action, label, at(0), at(path.length() - 1))
        }
        val start = when {
            node != null -> node?.takeUnless { it.isEmpty }?.let { region(it.centerX(), it.centerY()) }
            tool == "phone_swipe" -> region(args.optInt("fromX", -1), args.optInt("fromY", -1))
            else -> region(args.optInt("x", -1), args.optInt("y", -1))
        }
        val end = if (tool == "phone_swipe") region(args.optInt("toX", -1), args.optInt("toY", -1)) else null
        return CallSummary(tool, action, label, start, end)
    }
}

private fun appLabel(context: Context, name: String): String? = try {
    val pm = context.packageManager
    val label = pm.getApplicationLabel(pm.getApplicationInfo(name, 0)).toString()
    label.replace(Regex("[\\p{C}\\p{Z}]+"), " ").trim().take(24).ifBlank { null }
} catch (_: PackageManager.NameNotFoundException) {
    null
} catch (_: SecurityException) {
    null
}

/** 按屏幕九宫格从左上到右下编号，屏幕外的点不猜测位置。 */
internal fun screenRegion(x: Int, y: Int, width: Int, height: Int): Int? {
    if (x !in 0 until width || y !in 0 until height) return null
    return (y * 3L / height * 3 + x * 3L / width).toInt()
}

internal enum class CallOutcome(val text: Int) {
    RUNNING(R.string.tool_call_running),
    FINISHED(R.string.call_finished),
    FAILED(R.string.call_failed),
    CANCELLED(R.string.call_cancelled),
    UNKNOWN(R.string.call_unknown);

    companion object {
        fun fromResult(result: JSONObject): CallOutcome {
            if (result.optBoolean("ok")) return FINISHED
            val error = result.optJSONObject("error")
            return when {
                error?.optBoolean("outcomeUnknown") == true -> UNKNOWN
                error?.optString("code") == "CANCELLED" -> CANCELLED
                else -> FAILED
            }
        }
    }
}

internal data class CallSummary(
    val tool: String,
    val action: Int = actionName(tool),
    val app: String? = null,
    val start: Int? = null,
    val end: Int? = null,
    val outcome: CallOutcome = CallOutcome.RUNNING,
) {
    fun title(context: Context): String {
        val regions = context.resources.getStringArray(R.array.call_regions)
        val location = when {
            start == null -> null
            end == null || end == start -> regions[start]
            else -> "${regions[start]} → ${regions[end]}"
        }
        return listOfNotNull(context.getString(action), location, app).joinToString(" · ")
    }

    fun chip(context: Context): String {
        when (outcome) {
            CallOutcome.FAILED -> return context.getString(R.string.call_short_failed)
            CallOutcome.CANCELLED -> return context.getString(R.string.call_short_cancelled)
            CallOutcome.UNKNOWN -> return context.getString(R.string.call_short_unknown)
            else -> Unit
        }
        val verb = context.getString(when (action) {
            R.string.call_open -> R.string.call_chip_open
            R.string.call_screenshot -> R.string.call_chip_screenshot
            else -> action
        })
        val region = start ?: return verb
        val areas = context.resources.getStringArray(R.array.call_regions)
        val detail = if (end != null && end != region) "${areas[region]}→${areas[end]}" else areas[region]
        return context.getString(R.string.call_chip_position, verb, detail).takeIf { it.length <= 7 } ?: verb
    }
}

private fun actionName(tool: String) = when (tool) {
    "phone_status" -> R.string.call_status
    "phone_device_info" -> R.string.call_device
    "phone_apps" -> R.string.call_apps
    "phone_notifications" -> R.string.call_notifications
    "phone_clipboard" -> R.string.call_clipboard
    "phone_set_clipboard" -> R.string.call_set_clipboard
    "phone_media" -> R.string.call_media
    "phone_media_read" -> R.string.call_media_read
    "phone_file_list" -> R.string.call_file_list
    "phone_file_transfer" -> R.string.call_file_transfer
    "phone_location" -> R.string.call_location
    "phone_ui" -> R.string.call_ui
    "phone_screenshot" -> R.string.call_screenshot
    "phone_open_app" -> R.string.call_open
    "phone_tap" -> R.string.call_tap
    "phone_swipe" -> R.string.call_swipe
    "phone_gesture" -> R.string.call_gesture
    "phone_input" -> R.string.call_input
    "phone_back" -> R.string.call_back
    "phone_key" -> R.string.call_key
    "phone_unlock" -> R.string.call_unlock
    "phone_lock" -> R.string.call_lock
    else -> R.string.tool_call_short
}
