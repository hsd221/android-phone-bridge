package io.github.hsd221.phonebridge

import org.json.JSONObject

internal fun invalidArgument(key: String): Nothing = throw ToolFailure("INVALID_ARGUMENT", text(R.string.err_argument_invalid, key))

internal fun boundedInt(key: String, value: Any?, range: IntRange): Int {
    // 先检查数值范围，避免超大的 JSON 数字转为 Long 时溢出后落入合法区间。
    val number = (value as? Number)?.toDouble() ?: invalidArgument(key)
    if (number < range.first || number > range.last || number % 1.0 != 0.0) invalidArgument(key)
    return number.toInt()
}

internal fun JSONObject.requireOnly(keys: Set<String>) {
    if (keys().asSequence().any { it !in keys }) throw ToolFailure("INVALID_ARGUMENT", text(R.string.err_unknown_parameter))
}

private val packagePattern = Regex("[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z0-9_]+)+")
private val invalidFileCharacters = Regex("""[<>:"/\\|?*\x00-\x1f\x7f]""")
private val reservedFileName = Regex("""^(con|prn|aux|nul|com[1-9¹²³]|lpt[1-9¹²³])(\.|$)""", RegexOption.IGNORE_CASE)
internal fun validFileName(name: String): Boolean =
    name.length in 1..255 && name.last() !in ". " && !name.startsWith(".phone-bridge-") &&
        !invalidFileCharacters.containsMatchIn(name) && !reservedFileName.containsMatchIn(name) &&
        name.toByteArray(Charsets.UTF_8).toString(Charsets.UTF_8) == name

private fun requirePath(value: Any?, key: String) {
    if (value !is String || value.length !in 1..1024 || value.count { it == '/' } >= 32 ||
        !value.split('/').all(::validFileName)) invalidArgument(key)
}

private val imageOptions = setOf("maxBytes", "onOversize", "thumbnailMaxDimension")
// 系统窗口还可能由单段包名 android 持有，远程工具的入参仍要求完整包名。
internal fun isAppPackage(name: String) = name == "android" || (name.length <= 255 && packagePattern.matches(name))

internal fun requirePackage(value: Any?) {
    if (value !is String || value.length > 255 || !packagePattern.matches(value)) {
        throw ToolFailure("INVALID_ARGUMENT", text(R.string.err_package_name_invalid))
    }
}

internal fun validateSelector(args: JSONObject, key: String) {
    if (!args.has(key)) return
    val value = args.opt(key)
    if (value !is String || value.length > 200 || value.all { it.isWhitespace() || it == '\uFEFF' }) invalidArgument(key)
}

internal fun validateUiTiming(args: JSONObject) {
    val wait = boundedInt("waitMs", args.opt("waitMs") ?: 5000, 0..5000)
    if (args.has("waitForStableMs")) {
        val stable = boundedInt("waitForStableMs", args.opt("waitForStableMs"), 1..4999)
        if (stable >= wait) invalidArgument("waitForStableMs")
    }
}

/** 单次调用和批量预检共用同一套手机端校验，不能依赖 Bridge 已经检查过。 */
internal fun validateToolArguments(tool: String, args: JSONObject) {
    fun range(key: String, min: Int, max: Int, required: Boolean = false) {
        if (required || args.has(key)) boundedInt(key, args.opt(key), min..max)
    }
    fun imageLimits(thumbnailAllowed: Boolean) {
        if (tool == "phone_file_transfer") {
            val limit = args.opt("maxBytes")
            if (limit !is Number || limit.toDouble() % 1.0 != 0.0 || limit.toLong() !in 1L..9007199254740991L) invalidArgument("maxBytes")
        } else range("maxBytes", 1, MAX_INLINE_BYTES)
        val mode = args.opt("onOversize") ?: "error"
        if (mode != "error" && (mode != "thumbnail" || !thumbnailAllowed)) invalidArgument("onOversize")
        if (args.has("thumbnailMaxDimension") && mode != "thumbnail") invalidArgument("thumbnailMaxDimension")
        range("thumbnailMaxDimension", 1, 2048)
    }
    val keys = when (tool) {
        "phone_status" -> setOf("compact")
        "phone_device_info", "phone_clipboard", "phone_unlock", "phone_lock" -> emptySet()
        "phone_apps" -> setOf("includeSystem", "query", "compact", "limit", "offset").also {
            validateSelector(args, "query"); range("limit", 1, 200); range("offset", 0, 100000)
        }
        "phone_notifications" -> setOf("maxItems", "compact").also { range("maxItems", 1, 100) }
        "phone_set_clipboard" -> setOf("text")
        "phone_media" -> setOf("kind", "limit", "compact").also {
            if (args.has("kind") && args.optString("kind") !in setOf("images", "videos", "all")) invalidArgument("kind")
            range("limit", 1, 100)
        }
        "phone_media_read" -> (imageOptions + "uri").also {
            val ref = (args.opt("uri") as? String)?.let(::parseMediaUri) ?: invalidArgument("uri")
            imageLimits(ref.kind == "images")
        }
        "phone_file_list" -> setOf("side", "path", "limit", "offset").also {
            if (args.opt("side") !in setOf("phone", "bridge")) invalidArgument("side")
            if (args.has("path")) requirePath(args.opt("path"), "path")
            range("limit", 1, 100); range("offset", 0, 100000)
        }
        "phone_file_transfer" -> (setOf("direction", "phonePath", "bridgePath") + imageOptions).also {
            if (args.opt("direction") !in setOf("phone_to_bridge", "bridge_to_phone")) invalidArgument("direction")
            for (key in listOf("phonePath", "bridgePath")) requirePath(args.opt(key), key)
            imageLimits(args.getString("direction") == "phone_to_bridge")
        }
        "phone_location" -> setOf("timeoutMs").also { range("timeoutMs", 1000, 20000) }
        "phone_ui" -> setOf("maxNodes", "query", "compact", "actionableOnly", "collapseContainers", "waitMs", "waitForStableMs").also {
            validateSelector(args, "query"); range("maxNodes", 1, 500)
            if (args.has("waitMs") && !args.has("query") && !args.has("waitForStableMs")) invalidArgument("waitMs")
        }
        "phone_screenshot" -> (imageOptions + setOf("maxDimension", "retryOnUiChange")).also {
            range("maxDimension", 256, 1440); imageLimits(true)
        }
        "phone_open_app", "phone_back" -> setOf("packageName")
        "phone_key" -> setOf("key", "packageName").also {
            if (args.opt("key") !is String || args.getString("key") !in setOf("HOME", "BACK", "ENTER", "TAB")) invalidArgument("key")
        }
        "phone_tap" -> setOf("packageName", "nodeId", "target", "waitMs", "waitForStableMs", "allowClickableParent", "x", "y", "durationMs").also {
            range("durationMs", 50, 2000)
            if (args.has("allowClickableParent") && (args.opt("allowClickableParent") !is Boolean ||
                !args.has("target") || args.optInt("durationMs") >= 500)) invalidArgument("allowClickableParent")
            if (args.has("nodeId") || args.has("target")) {
                if (args.has("x") || args.has("y")) throw ToolFailure("INVALID_ARGUMENT", text(R.string.err_node_coordinate_conflict))
            } else { range("x", 0, 16384, true); range("y", 0, 16384, true) }
        }
        "phone_swipe" -> setOf("packageName", "fromX", "fromY", "toX", "toY", "durationMs").also {
            listOf("fromX", "fromY", "toX", "toY").forEach { range(it, 0, 16384, true) }
            range("durationMs", 100, 2000)
        }
        "phone_gesture" -> setOf("packageName", "path", "secondPath", "holdMs", "durationMs").also { TouchGesture.parse(args) }
        "phone_input" -> setOf("packageName", "text", "nodeId", "target", "waitMs", "waitForStableMs")
        else -> throw ToolFailure("UNKNOWN_TOOL", text(R.string.err_unknown_tool))
    }
    args.requireOnly(keys)
    for (key in listOf("compact", "includeSystem", "actionableOnly", "collapseContainers", "retryOnUiChange")) {
        if (args.has(key) && args.opt(key) !is Boolean) invalidArgument(key)
    }
    if ("packageName" in keys && (tool != "phone_key" || args.has("packageName"))) requirePackage(args.opt("packageName"))
    if ("text" in keys && (args.opt("text") !is String || args.getString("text").length > 10000)) {
        throw ToolFailure("INVALID_ARGUMENT", text(R.string.err_input_text_invalid))
    }
    if ("waitMs" in keys) validateUiTiming(args)
    if ("target" in keys) {
        validateSelector(args, "target")
        if (!args.has("target") && (args.has("waitMs") || args.has("waitForStableMs"))) invalidArgument("target")
        if (args.has("target") && args.has("nodeId")) invalidArgument("target")
    }
    if (args.has("nodeId") && (args.opt("nodeId") !is String || args.getString("nodeId").length !in 1..100)) {
        throw ToolFailure("INVALID_ARGUMENT", text(R.string.err_node_id_invalid))
    }
}
