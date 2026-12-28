package io.github.hsd221.phonebridge

import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject

internal data class LaunchableApp(val packageName: String, val label: String, val enabled: Boolean, val system: Boolean)

/** 只为本页需要展示版本的应用读取版本信息。 */
internal fun appPage(
    args: JSONObject,
    apps: Sequence<LaunchableApp>,
    launchable: (String) -> Boolean,
    version: (String) -> Pair<String?, Long>?,
): JSONObject {
    val query = args.optString("query")
    val compact = args.optBoolean("compact")
    val system = args.optBoolean("includeSystem")
    val offset = args.optInt("offset", 0)
    val paged = compact || args.has("query") || args.has("limit") || args.has("offset")
    val limit = args.optInt("limit", if (paged) 50 else Int.MAX_VALUE)
    val matches = apps.filter { system || !it.system }
        .filter { it.label.contains(query, ignoreCase = true) || it.packageName.contains(query, ignoreCase = true) }
        .filter { launchable(it.packageName) }
        .sortedWith(compareBy<LaunchableApp> { it.label.lowercase() }.thenBy { it.packageName }).toList()
    val items = JSONArray()
    for (app in matches.asSequence().drop(offset).take(limit)) {
        val row = JSONObject().put("packageName", app.packageName).put("label", app.label)
        if (!compact || !app.enabled) row.put("enabled", app.enabled)
        if (!compact) {
            val info = version(app.packageName)
            row.put("system", app.system).put("launchable", true)
                .put("versionName", info?.first ?: JSONObject.NULL).put("versionCode", info?.second ?: JSONObject.NULL)
        }
        items.put(row)
    }
    val result = JSONObject().put("apps", items).put("count", items.length()).put("includeSystem", system)
    if (paged) {
        result.put("total", matches.size)
        if (offset + items.length() < matches.size) result.put("nextOffset", offset + items.length())
    }
    return result
}

internal fun recentMedia(items: List<JSONObject>, kind: String, limit: Int, compact: Boolean): JSONObject {
    val page = items.sortedByDescending { it.getLong("dateAdded") }.take(limit)
    if (compact) page.forEach { it.remove("relativePath"); it.remove("type") }
    return JSONObject().put("items", JSONArray(page)).put("count", page.size).put("kind", kind)
}

private val labels = listOf("text", "description", "viewId")
private val actions = listOf("clickable", "longClickable", "editable", "scrollable")
private val defaultFalse = actions + listOf("focused", "password", "selected", "checkable", "checked", "partiallyChecked")
private val layoutClasses = setOf("android.view.View", "android.view.ViewGroup", "android.widget.FrameLayout",
    "android.widget.LinearLayout", "android.widget.RelativeLayout")
private val stableFields = labels + defaultFalse + listOf("packageName", "className", "enabled")

/** 遍历先访问父节点。只沿同一窗口中连续可见、可用的路径继承最近可点击层级。 */
internal class ClickableAncestors(private val app: String, private val windowId: Int) {
    private val depths = mutableMapOf<List<Int>, Int>()

    fun record(path: List<Int>, row: JSONObject, window: Int): Int? {
        if (window != windowId || row.optString("packageName") != app || !row.optBoolean("enabled") ||
            row.optBoolean("password")) return null
        val depth = when {
            row.optBoolean("clickable") -> path.size
            path.isEmpty() -> return null
            else -> depths[path.dropLast(1)] ?: return null
        }
        depths[path] = depth
        return depth
    }
}

/** 只保留上一帧。每次读取都会产生新的编号和时间戳，不能把它们当作界面变化。 */
internal class UiStability(private val durationMs: Long) {
    private var previous: JSONObject? = null
    private var revision = 0L
    private var since = 0L

    fun remaining(snapshot: JSONObject?, epoch: Long, now: Long): Long {
        val last = previous
        if (last == null || snapshot == null || epoch != revision || !sameUi(last, snapshot)) since = now
        previous = snapshot
        revision = epoch
        return (durationMs - (now - since)).coerceAtLeast(0L)
    }

    private fun sameUi(first: JSONObject, second: JSONObject): Boolean {
        if (first.opt("packageName") != second.opt("packageName") || first.opt("truncated") != second.opt("truncated")) return false
        val a = first.getJSONArray("nodes")
        val b = second.getJSONArray("nodes")
        if (a.length() != b.length()) return false
        return (0 until a.length()).all { i ->
            val left = a.getJSONObject(i)
            val right = b.getJSONObject(i)
            stableFields.all { left.opt(it) == right.opt(it) } && left.optString("bounds") == right.optString("bounds")
        }
    }
}

/** 一次遍历只解析一次授权表，提交快照前重新加载，任何授权变化都使本次读取作废。 */
internal class UiReadPolicy(private val load: () -> AccessPolicy) {
    val policy = load().also { it.requireTool("phone_ui") }

    fun verify() {
        if (load() != policy) throw ToolFailure("CANCELLED", text(R.string.connection_or_auth_changed))
    }
}

/** 广度优先遍历。过滤只影响返回条数，已入队的节点也占遍历预算。 */
internal inline fun <T : Any> traverseUi(
    root: T,
    maxNodes: Int,
    childCount: (T) -> Int,
    childAt: (T, Int) -> T?,
    visit: (T, List<Int>) -> Boolean,
): Set<String> {
    val reasons = linkedSetOf<String>()
    val queue = ArrayDeque<Pair<T, List<Int>>>()
    queue.add(root to emptyList())
    var visited = 0
    var matches = 0
    while (queue.isNotEmpty() && matches < maxNodes) {
        val (node, path) = queue.removeFirst()
        visited++
        val count = childCount(node)
        val remaining = 2000 - visited - queue.size
        if (count > 500) reasons.add("childLimit")
        if (minOf(count, 500) > remaining) reasons.add("traversalLimit")
        for (index in 0 until minOf(count, 500, remaining)) {
            val child = childAt(node, index)
            if (child == null) reasons.add("missingChild") else queue.add(child to (path + index))
        }
        if (visit(node, path)) matches++
    }
    if (queue.isNotEmpty()) reasons.add("maxNodes")
    return reasons
}

/** 精确定位和模糊读屏共用遍历与授权检查。只在唯一、完整的精确匹配上执行动作。 */
internal class UiQuery(
    val args: JSONObject,
    tool: String = "phone_ui",
    val expectedPackage: String? = args.opt("packageName") as? String,
) {
    val target = args.opt("target") as? String
    val allowClickableParent = tool == "phone_tap" && target != null && args.optInt("durationMs") < 500 &&
        args.optBoolean("allowClickableParent")
    private val condition = tool == "phone_batch"
    val compact = args.optBoolean("compact")
    val maxNodes = when {
        target != null -> 2
        condition && !args.has("waitForStableMs") -> 1
        else -> args.optInt("maxNodes", 300)
    }
    private val query = args.opt("query") as? String
    private val action = when {
        tool == "phone_input" -> "editable"
        args.optInt("durationMs") >= 500 -> "longClickable"
        else -> "clickable"
    }

    fun matches(node: JSONObject, plainContainer: Boolean = false, rootPackage: String? = expectedPackage): Boolean {
        if (condition && (node.optString("packageName") != rootPackage || node.optBoolean("password"))) return false
        if (target != null) {
            return (condition || (node.optString("packageName") == expectedPackage && (allowClickableParent || node.optBoolean(action)))) &&
                node.optBoolean("enabled") && !node.optBoolean("password") && labels.any { node.opt(it) == target }
        }
        if (args.optBoolean("actionableOnly") && (!node.optBoolean("enabled") || actions.none { node.optBoolean(it) })) return false
        if (plainContainer && args.optBoolean("collapseContainers") && node.optString("className") in layoutClasses &&
            node.optBoolean("enabled") && labels.all { (node.opt(it) as? String).isNullOrBlank() } &&
            defaultFalse.none { node.optBoolean(it) }) return false
        return query == null || (!node.optBoolean("password") && labels.any {
            (node.opt(it) as? String)?.contains(query, ignoreCase = true) == true
        })
    }

    fun project(node: JSONObject, rootPackage: String): JSONObject {
        if (!compact) return node
        if (node.optString("packageName") == rootPackage) node.remove("packageName")
        if (node.optBoolean("enabled")) node.remove("enabled")
        for (key in defaultFalse) if (!node.optBoolean(key)) node.remove(key)
        for (key in labels) if (node.isNull(key) || node.optString(key).isEmpty()) node.remove(key)
        if (node.opt("description") == node.opt("text")) node.remove("description")
        return node
    }

    suspend fun await(ensure: () -> Unit, revision: () -> Long = { 0L }, read: () -> JSONObject): JSONObject {
        val stable = if (args.has("waitForStableMs")) UiStability(args.getLong("waitForStableMs")) else null
        val waitMs = args.optLong("waitMs", if (stable == null) 0L else 5000L)
        val start = System.nanoTime()
        while (true) {
            ensure()
            val snapshot = try { read() } catch (failure: ToolFailure) {
                // 等待启动或界面切换时只重读，不重试操作，也不忽略授权失败。
                if (waitMs == 0L || failure.code !in setOf("APP_CHANGED", "UI_CHANGED", "UI_UNAVAILABLE")) throw failure
                null
            }
            val count = snapshot?.getJSONArray("nodes")?.length() ?: 0
            if (target != null && snapshot != null) {
                if (count > 1) throw ToolFailure("AMBIGUOUS_TARGET", text(R.string.err_target_ambiguous))
                if (snapshot.optBoolean("truncated")) throw ToolFailure("UI_TRUNCATED", text(R.string.err_target_truncated))
            }
            if (snapshot != null && stable == null && (count > 0 || (!condition && target == null && waitMs == 0L))) return snapshot
            val elapsed = (System.nanoTime() - start) / 1_000_000
            val remaining = waitMs - elapsed
            val settling = stable?.remaining(snapshot?.takeIf { count > 0 }, revision(), elapsed)
            if (snapshot != null && settling == 0L && remaining >= 0) return snapshot
            if (remaining <= 0) {
                if (count > 0) throw ToolFailure("UI_UNSTABLE", text(R.string.err_ui_unstable))
                throw ToolFailure("UI_NOT_FOUND", text(R.string.err_target_missing))
            }
            delay(minOf(150L, remaining, settling?.takeIf { count > 0 } ?: 150L))
        }
    }
}
