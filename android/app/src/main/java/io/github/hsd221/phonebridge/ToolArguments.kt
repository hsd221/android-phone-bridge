package io.github.hsd221.phonebridge

import org.json.JSONObject

internal fun invalidArgument(key: String): Nothing = throw ToolFailure("INVALID_ARGUMENT", text(R.string.err_argument_invalid, key))

internal fun boundedInt(key: String, value: Any?, range: IntRange): Int {
    if (value !is Number || value.toDouble() % 1.0 != 0.0 ||
        value.toLong() !in range.first.toLong()..range.last.toLong()) invalidArgument(key)
    return value.toInt()
}

internal fun JSONObject.requireOnly(keys: Set<String>) {
    if (keys().asSequence().any { it !in keys }) throw ToolFailure("INVALID_ARGUMENT", text(R.string.err_unknown_parameter))
}

private val packagePattern = Regex("[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z0-9_]+)+")
// 系统窗口还可能由单段包名 android 持有，远程工具的入参仍要求完整包名。
internal fun isAppPackage(name: String) = name == "android" || (name.length <= 255 && packagePattern.matches(name))

internal fun requirePackage(value: Any?) {
    if (value !is String || value.length > 255 || !packagePattern.matches(value)) {
        throw ToolFailure("INVALID_ARGUMENT", text(R.string.err_package_name_invalid))
    }
}

/** 单次调用和批量预检共用同一套手机端校验，不能依赖 Bridge 已经检查过。 */
internal fun validateToolArguments(tool: String, args: JSONObject) {
    fun range(key: String, min: Int, max: Int, required: Boolean = false) {
        if (required || args.has(key)) boundedInt(key, args.opt(key), min..max)
    }
    fun filter(key: String) {
        if (args.has(key)) {
            val value = args.opt(key)
            if (value !is String || value.length > 200 || value.all { it.isWhitespace() || it == '\uFEFF' }) invalidArgument(key)
        }
        if (args.has("waitMs")) {
            if (!args.has(key)) invalidArgument("waitMs")
            range("waitMs", 0, 5000)
        }
    }
    val keys = when (tool) {
        "phone_status" -> setOf("compact")
        "phone_device_info", "phone_clipboard", "phone_unlock", "phone_lock" -> emptySet()
        "phone_apps" -> setOf("includeSystem", "query", "compact", "limit", "offset").also {
            filter("query"); range("limit", 1, 200); range("offset", 0, 100000)
        }
        "phone_notifications" -> setOf("maxItems", "compact").also { range("maxItems", 1, 100) }
        "phone_set_clipboard" -> setOf("text")
        "phone_media" -> setOf("kind", "limit", "compact").also {
            if (args.has("kind") && args.optString("kind") !in setOf("images", "videos", "all")) invalidArgument("kind")
            range("limit", 1, 100)
        }
        "phone_media_read" -> setOf("uri", "maxBytes").also {
            if (args.opt("uri") !is String || parseMediaUri(args.getString("uri")) == null) invalidArgument("uri")
            range("maxBytes", 1, 4194304)
        }
        "phone_location" -> setOf("timeoutMs").also { range("timeoutMs", 1000, 20000) }
        "phone_ui" -> setOf("maxNodes", "query", "compact", "actionableOnly", "waitMs").also {
            filter("query"); range("maxNodes", 1, 500)
        }
        "phone_screenshot" -> setOf("maxDimension").also { range("maxDimension", 256, 1440) }
        "phone_open_app", "phone_back" -> setOf("packageName")
        "phone_key" -> setOf("key", "packageName").also {
            if (args.opt("key") !is String || args.getString("key") !in setOf("HOME", "BACK", "ENTER", "TAB")) invalidArgument("key")
        }
        "phone_tap" -> setOf("packageName", "nodeId", "target", "waitMs", "x", "y", "durationMs").also {
            range("durationMs", 50, 2000)
            if (args.has("nodeId") || args.has("target")) {
                if (args.has("x") || args.has("y")) throw ToolFailure("INVALID_ARGUMENT", text(R.string.err_node_coordinate_conflict))
            } else { range("x", 0, 16384, true); range("y", 0, 16384, true) }
        }
        "phone_swipe" -> setOf("packageName", "fromX", "fromY", "toX", "toY", "durationMs").also {
            listOf("fromX", "fromY", "toX", "toY").forEach { range(it, 0, 16384, true) }
            range("durationMs", 100, 2000)
        }
        "phone_gesture" -> setOf("packageName", "path", "secondPath", "holdMs", "durationMs").also { TouchGesture.parse(args) }
        "phone_input" -> setOf("packageName", "text", "nodeId", "target", "waitMs")
        else -> throw ToolFailure("UNKNOWN_TOOL", text(R.string.err_unknown_tool))
    }
    args.requireOnly(keys)
    for (key in listOf("compact", "includeSystem", "actionableOnly")) {
        if (args.has(key) && args.opt(key) !is Boolean) invalidArgument(key)
    }
    if ("packageName" in keys && (tool != "phone_key" || args.has("packageName"))) requirePackage(args.opt("packageName"))
    if ("text" in keys && (args.opt("text") !is String || args.getString("text").length > 10000)) {
        throw ToolFailure("INVALID_ARGUMENT", text(R.string.err_input_text_invalid))
    }
    if ("target" in keys) {
        filter("target")
        if (args.has("target") && args.has("nodeId")) invalidArgument("target")
    }
    if (args.has("nodeId") && (args.opt("nodeId") !is String || args.getString("nodeId").length !in 1..100)) {
        throw ToolFailure("INVALID_ARGUMENT", text(R.string.err_node_id_invalid))
    }
}
