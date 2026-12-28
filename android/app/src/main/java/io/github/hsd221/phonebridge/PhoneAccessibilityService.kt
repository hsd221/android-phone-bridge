package io.github.hsd221.phonebridge

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.KeyguardManager
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.Display
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class PhoneAccessibilityService : AccessibilityService() {
    companion object { @Volatile var instance: PhoneAccessibilityService? = null; private set }
    private val prefs by lazy { BridgePrefs(this) }
    internal val deniedApps = DeniedApps()
    @Volatile private var uiEpoch = 0L
    private var windowEpoch = 0L
    private var snapshotEpoch = -1L
    private var snapshotWindow = -1
    private data class NodePath(val indices: List<Int>, val clickDepth: Int?)
    private val paths = mutableMapOf<String, NodePath>()
    internal lateinit var session: AccessibilitySession
        private set

    override fun onServiceConnected() {
        instance?.disconnect()
        session = AccessibilitySession()
        instance = this
    }
    private fun disconnect() {
        if (instance !== this) return
        instance = null
        invalidate()
        session.disconnect()
    }
    override fun onUnbind(intent: Intent): Boolean {
        disconnect()
        return super.onUnbind(intent)
    }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) invalidate()
        else if (event.windowId == snapshotWindow) { uiEpoch++; paths.clear(); snapshotEpoch = -1 }
    }
    override fun onInterrupt() { invalidate() }
    override fun onDestroy() { disconnect(); super.onDestroy() }
    fun invalidate() { uiEpoch++; windowEpoch++; paths.clear(); snapshotEpoch = -1 }

    private fun authorizePackage(name: String, operation: Boolean, source: String? = null, policy: AccessPolicy = prefs.policy()) {
        try {
            if (name == packageName) throw ToolFailure("APP_DENIED", text(R.string.err_app_local_only))
            policy.requireApp(name, operation)
        } catch (failure: ToolFailure) {
            if (failure.code == "APP_DENIED") deniedApps.record(name)
            if (source == null) throw failure
            throw ToolFailure(failure.code, text(R.string.err_error_with_source, failure.message, source), failure.outcomeUnknown)
        }
    }
    /** No event-package filtering: inspect every interactive window and fail closed. */
    fun authorizedRoot(tool: String, expectedPackage: String? = null): AccessibilityNodeInfo =
        authorizedRoot(tool, expectedPackage, null)

    private fun authorizedRoot(tool: String, expectedPackage: String?, windowOwners: MutableMap<Int, String>?): AccessibilityNodeInfo {
        val policy = prefs.policy()
        policy.requireTool(tool)
        if (getSystemService(KeyguardManager::class.java).isKeyguardLocked) throw ToolFailure("DEVICE_LOCKED", text(R.string.err_device_locked))
        val operation = tool in BridgeTools.operations
        val root = rootInActiveWindow ?: throw ToolFailure("UI_UNAVAILABLE", text(R.string.err_ui_unavailable))
        val target = root.packageName?.toString() ?: throw ToolFailure("UI_UNAVAILABLE", text(R.string.err_foreground_app_unknown))
        if (expectedPackage != null && expectedPackage != target) throw ToolFailure("APP_CHANGED", text(R.string.err_app_mismatch))
        authorizePackage(target, operation, text(R.string.err_active_window))
        val visible = windows.filter { it.displayId == Display.DEFAULT_DISPLAY && Rect().also(it::getBoundsInScreen).let { bounds -> !bounds.isEmpty } }
        if (visible.isEmpty()) throw ToolFailure("UI_UNAVAILABLE", text(R.string.err_windows_unverifiable))
        for (window in visible) {
            val windowRoot = window.root ?: throw ToolFailure("WINDOW_UNAVAILABLE", text(R.string.err_window_unverifiable, target, window.type))
            val owner = windowRoot.packageName?.toString() ?: throw ToolFailure("WINDOW_UNAVAILABLE", text(R.string.err_window_owner_unknown))
            authorizePackage(owner, operation, text(R.string.err_additional_window_context, target, window.type, window.isActive, window.isFocused, windowRoot.isVisibleToUser))
            windowOwners?.put(windowRoot.windowId, owner)
        }
        return root
    }

    private fun acceptedAction() = JSONObject().put("accepted", true).put("path", "accessibility")

    fun lock(ensure: () -> Unit): JSONObject {
        ensure()
        prefs.policy().requireTool("phone_lock")
        if (getSystemService(KeyguardManager::class.java).isKeyguardLocked) {
            return JSONObject().put("accepted", true).put("alreadyLocked", true).put("path", "none")
        }
        if (systemActions.none { it.id == GLOBAL_ACTION_LOCK_SCREEN }) {
            throw ToolFailure("ACTION_UNAVAILABLE", text(R.string.err_lock_unavailable))
        }
        authorizedRoot("phone_lock")
        ensure()
        val accepted = performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
        invalidate()
        if (!accepted) throw ToolFailure("ACTION_REJECTED", text(R.string.err_lock_rejected))
        return acceptedAction().put("alreadyLocked", false)
    }

    fun readUi(maxNodes: Int): JSONObject = readUi(UiQuery(JSONObject().put("maxNodes", maxNodes)))

    internal suspend fun queryUi(query: UiQuery, ensure: () -> Unit): JSONObject =
        query.await(ensure, { uiEpoch }) { readUi(query) }

    /** 条件本身只读。目标定位或绑定 Shizuku 可能再次挂起，派发前仍须核验这次观察。 */
    internal suspend fun awaitCondition(query: UiQuery, ensure: () -> Unit): () -> Unit {
        val observed = session.guard(operation = false) {
            val context = currentCoroutineContext()
            queryUi(query) { context.ensureActive(); ensure() }
            uiEpoch
        }
        return {
            ensure()
            if (instance !== this || observed != uiEpoch) throw ToolFailure("UI_CHANGED", text(R.string.err_ui_changed))
        }
    }

    private fun readUi(query: UiQuery): JSONObject {
        val access = UiReadPolicy(prefs::policy)
        val root = authorizedRoot("phone_ui", query.expectedPackage)
        val rootPackage = root.packageName.toString()
        val ownerContext = text(R.string.err_control_context, rootPackage)
        val ancestors = if (query.allowClickableParent) ClickableAncestors(rootPackage, root.windowId) else null
        val epoch = uiEpoch
        val nonce = UUID.randomUUID()
        val snapshot = if (query.compact) nonce.leastSignificantBits.toULong().toString(36) else nonce.toString()
        snapshotEpoch = -1
        paths.clear()
        val nodes = JSONArray()
        val reasons = traverseUi(root, query.maxNodes, { it.childCount }, { node, i -> node.getChild(i) }) { node, path ->
            // 不可见的容器仍可能包含可见控件。
            if (!node.isVisibleToUser) return@traverseUi false
            val owner = node.packageName?.toString() ?: throw ToolFailure("UI_UNAVAILABLE", text(R.string.err_control_owner_unknown))
            authorizePackage(owner, false, ownerContext, access.policy)
            val checked = node.checkedState()
            val row = JSONObject().put("packageName", owner)
                .put("className", node.className?.toString()).put("viewId", node.viewIdResourceName)
                .put("text", if (node.isPassword) "[redacted]" else node.text?.take(2000)?.toString())
                .put("description", if (node.isPassword) "[redacted]" else node.contentDescription?.take(2000)?.toString())
                .put("password", node.isPassword).put("clickable", node.isClickable).put("longClickable", node.isLongClickable).put("editable", node.isEditable)
                .put("enabled", node.isEnabled).put("focused", node.isFocused).put("scrollable", node.isScrollable)
                .put("selected", node.isSelected).put("checkable", node.isCheckable)
                .put("checked", checked == AccessibilityNodeInfo.CHECKED_STATE_TRUE)
                .put("partiallyChecked", checked == AccessibilityNodeInfo.CHECKED_STATE_PARTIAL)
            val plainContainer = node.childCount > 0 && !node.isFocusable && !node.isAccessibilityFocused &&
                !node.isHeading && node.stateDescription.isNullOrBlank()
            val clickDepth = ancestors?.record(path, row, node.windowId)
            if (ancestors != null && clickDepth == null) return@traverseUi false
            if (!query.matches(row, plainContainer, rootPackage)) return@traverseUi false
            val bounds = Rect().also(node::getBoundsInScreen)
            val id = "$snapshot:${nodes.length()}"
            paths[id] = NodePath(path, clickDepth)
            row.put("nodeId", id).put("bounds", JSONArray(listOf(bounds.left, bounds.top, bounds.right, bounds.bottom)))
            nodes.put(query.project(row, rootPackage))
            true
        }
        access.verify()
        if (epoch != uiEpoch) throw ToolFailure("UI_CHANGED", text(R.string.err_ui_changed))
        snapshotEpoch = epoch
        snapshotWindow = root.windowId
        return JSONObject().put("packageName", root.packageName).put("snapshotId", snapshot)
            .put("capturedAt", System.currentTimeMillis()).put("nodes", nodes).put("truncated", reasons.isNotEmpty())
            .apply { if (reasons.isNotEmpty()) put("truncationReasons", JSONArray(reasons)) }
    }

    @Suppress("DEPRECATION")
    private fun AccessibilityNodeInfo.checkedState(): Int = when {
        !isCheckable -> AccessibilityNodeInfo.CHECKED_STATE_FALSE
        Build.VERSION.SDK_INT >= 36 -> getChecked()
        isChecked -> AccessibilityNodeInfo.CHECKED_STATE_TRUE
        else -> AccessibilityNodeInfo.CHECKED_STATE_FALSE
    }

    private suspend fun targetId(tool: String, args: JSONObject, ensure: () -> Unit): String? {
        if (!args.has("target")) return args.opt("nodeId") as? String
        return queryUi(UiQuery(args, tool), ensure).getJSONArray("nodes").getJSONObject(0).getString("nodeId")
    }

    private fun resolveNode(root: AccessibilityNodeInfo, nodeId: String, target: String?): AccessibilityNodeInfo {
        if (snapshotEpoch != uiEpoch || snapshotWindow != root.windowId) throw ToolFailure("STALE_NODE", text(R.string.err_controls_changed))
        val path = paths[nodeId] ?: throw ToolFailure("STALE_NODE", text(R.string.err_control_id_invalid))
        var node = root
        var parent: AccessibilityNodeInfo? = null
        val clickDepth = path.clickDepth
        for ((depth, index) in path.indices.withIndex()) {
            // 先前匹配的是文字子节点，派发前重新检查它到目标容器之间的每一层。
            if (clickDepth != null && depth >= clickDepth) {
                if (!node.refresh() || !node.isVisibleToUser || !node.isEnabled || node.isPassword ||
                    node.packageName != root.packageName || node.windowId != root.windowId || node.isClickable != (depth == clickDepth)) {
                    throw ToolFailure("STALE_NODE", text(R.string.err_controls_changed))
                }
                if (depth == clickDepth) parent = node
            }
            node = node.getChild(index) ?: throw ToolFailure("STALE_NODE", text(R.string.err_control_disappeared))
        }
        if (!node.refresh() || !node.isVisibleToUser || !node.isEnabled || node.packageName != root.packageName) throw ToolFailure("STALE_NODE", text(R.string.err_control_unavailable))
        if (target != null && (node.isPassword || target !in listOf(node.text?.toString(), node.contentDescription?.toString(), node.viewIdResourceName))) {
            throw ToolFailure("STALE_NODE", text(R.string.err_controls_changed))
        }
        if (clickDepth != null && (target == null || node.windowId != root.windowId || node.isClickable != (parent == null))) {
            throw ToolFailure("STALE_NODE", text(R.string.err_controls_changed))
        }
        return parent ?: node
    }

    suspend fun tap(args: JSONObject, ensure: () -> Unit, onNode: (Rect) -> Unit = {}): JSONObject {
        val nodeId = targetId("phone_tap", args, ensure)
        ensure()
        val root = authorizedRoot("phone_tap", args.getString("packageName"))
        val duration = args.optLong("durationMs", 50)
        if (nodeId != null) {
            val node = resolveNode(root, nodeId, args.opt("target") as? String)
            val longPress = duration >= 500
            if (longPress && !node.isLongClickable) throw ToolFailure("ACTION_UNAVAILABLE", text(R.string.err_control_not_long_clickable))
            if (!longPress && !node.isClickable) throw ToolFailure("ACTION_UNAVAILABLE", text(R.string.err_control_not_clickable))
            onNode(Rect().also(node::getBoundsInScreen))
            ensure()
            val accepted = node.performAction(if (longPress) AccessibilityNodeInfo.ACTION_LONG_CLICK else AccessibilityNodeInfo.ACTION_CLICK)
            invalidate()
            if (!accepted) throw ToolFailure("ACTION_REJECTED", text(if (longPress) R.string.err_long_click_rejected else R.string.err_click_rejected))
            return acceptedAction()
        }
        val x = args.getInt("x"); val y = args.getInt("y")
        checkPoint(root, x, y)
        return gesture(Path().apply { moveTo(x.toFloat(), y.toFloat()) }, duration, ensure)
    }
    suspend fun swipe(args: JSONObject, ensure: () -> Unit): JSONObject {
        ensure()
        val root = authorizedRoot("phone_swipe", args.getString("packageName"))
        val fromX = args.getInt("fromX"); val fromY = args.getInt("fromY")
        val toX = args.getInt("toX"); val toY = args.getInt("toY")
        checkPoint(root, fromX, fromY); checkPoint(root, toX, toY)
        return gesture(Path().apply { moveTo(fromX.toFloat(), fromY.toFloat()); lineTo(toX.toFloat(), toY.toFloat()) }, args.optLong("durationMs", 400), ensure)
    }
    internal suspend fun trace(expectedPackage: String, plan: TouchGesture, ensure: () -> Unit): JSONObject {
        var windowId: Int? = null
        fun verify() {
            ensure()
            val root = authorizedRoot("phone_gesture", expectedPackage)
            if (windowId != null && root.windowId != windowId) throw ToolFailure("APP_CHANGED", text(R.string.err_app_mismatch))
            windowId = root.windowId
            val display = getSystemService(WindowManager::class.java).currentWindowMetrics.bounds
            val window = Rect().also(root::getBoundsInScreen)
            if (plan.paths.any { path -> path.any { !display.contains(it.x, it.y) || !window.contains(it.x, it.y) } }) {
                throw ToolFailure("INVALID_ARGUMENT", text(R.string.err_coordinates_outside_window))
            }
            ensure()
        }
        val starts = plan.paths.map { points -> Path().apply { moveTo(points.first().x.toFloat(), points.first().y.toFloat()) } }
        val paths = plan.paths.mapIndexed { i, points ->
            Path(starts[i]).apply { points.drop(1).forEach { lineTo(it.x.toFloat(), it.y.toFloat()) } }
        }
        val holds = if (plan.holdMs > 0) starts.map { GestureDescription.StrokeDescription(it, 0, plan.holdMs, true) } else emptyList()
        runTouchGesture(holds.isNotEmpty(), ::verify) { phase, complete ->
            try {
                val gesture = GestureDescription.Builder()
                for (i in paths.indices) {
                    val stroke = when (phase) {
                        TouchPhase.HOLD -> holds[i]
                        TouchPhase.MOVE -> holds.getOrNull(i)?.continueStroke(paths[i], 0, plan.durationMs, false)
                            ?: GestureDescription.StrokeDescription(paths[i], 0, plan.durationMs)
                        TouchPhase.RELEASE -> holds[i].continueStroke(starts[i], 0, 1, false)
                    }
                    gesture.addStroke(stroke)
                }
                val accepted = dispatchGesture(gesture.build(), object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) = complete(true)
                    override fun onCancelled(gestureDescription: GestureDescription?) = complete(false)
                }, null)
                if (accepted) invalidate()
                else if (phase == TouchPhase.RELEASE) android.util.Log.w("PhoneGesture", "Android rejected pointer release")
                accepted
            } catch (error: RuntimeException) {
                if (phase != TouchPhase.RELEASE) throw error
                android.util.Log.w("PhoneGesture", "Pointer release failed: ${error.javaClass.simpleName}")
                false
            }
        }
        return acceptedAction()
    }
    private fun checkPoint(root: AccessibilityNodeInfo, x: Int, y: Int) {
        if (!Rect().also(root::getBoundsInScreen).contains(x, y)) throw ToolFailure("INVALID_ARGUMENT", text(R.string.err_coordinates_outside_window))
    }
    private suspend fun gesture(path: Path, duration: Long, ensure: () -> Unit): JSONObject = suspendCancellableCoroutine { continuation ->
        ensure()
        val accepted = dispatchGesture(GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, duration)).build(),
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) { if (continuation.isActive) continuation.resume(acceptedAction()) }
                override fun onCancelled(gestureDescription: GestureDescription?) { if (continuation.isActive) continuation.resumeWithException(ToolFailure("GESTURE_CANCELLED", text(R.string.err_gesture_cancelled), outcomeUnknown = true)) }
            }, null)
        invalidate()
        if (!accepted && continuation.isActive) continuation.resumeWithException(ToolFailure("ACTION_REJECTED", text(R.string.err_gesture_rejected)))
    }
    suspend fun input(args: JSONObject, ensure: () -> Unit, onNode: (Rect) -> Unit = {}): JSONObject {
        val nodeId = targetId("phone_input", args, ensure)
        ensure()
        val root = authorizedRoot("phone_input", args.getString("packageName"))
        val node = if (nodeId != null) resolveNode(root, nodeId, args.opt("target") as? String) else root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (node == null || !node.isEditable || node.packageName != root.packageName) throw ToolFailure("ACTION_UNAVAILABLE", text(R.string.err_editable_control_missing))
        if (node.isPassword) throw ToolFailure("ACTION_UNAVAILABLE", text(R.string.err_password_input_unsupported))
        onNode(Rect().also(node::getBoundsInScreen))
        ensure()
        val accepted = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, args.getString("text")) })
        invalidate()
        if (!accepted) throw ToolFailure("ACTION_REJECTED", text(R.string.err_text_input_rejected))
        return acceptedAction()
    }
    fun back(args: JSONObject, ensure: () -> Unit): JSONObject {
        ensure(); authorizedRoot("phone_back", args.getString("packageName")); ensure()
        val accepted = performGlobalAction(GLOBAL_ACTION_BACK)
        invalidate()
        if (!accepted) throw ToolFailure("ACTION_REJECTED", text(R.string.err_back_rejected))
        return acceptedAction()
    }
    fun key(args: JSONObject, ensure: () -> Unit): JSONObject {
        ensure()
        val root = authorizedRoot("phone_key", args.optString("packageName").takeIf { args.has("packageName") })
        val key = args.getString("key")
        val focus = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        val target = when (key) {
            "ENTER" -> focus?.takeIf { it.isEditable && !it.isPassword && it.isVisibleToUser && it.isEnabled && it.packageName == root.packageName }
            "TAB" -> (focus ?: root).focusSearch(View.FOCUS_FORWARD)?.takeIf { it.isVisibleToUser && it.isEnabled && it.packageName == root.packageName }
            else -> null
        }
        if (key in setOf("ENTER", "TAB") && target == null) throw ToolFailure("ACTION_UNAVAILABLE", text(R.string.err_key_unavailable, key))
        ensure()
        val accepted = when (key) {
            "HOME" -> performGlobalAction(GLOBAL_ACTION_HOME)
            "BACK" -> performGlobalAction(GLOBAL_ACTION_BACK)
            "ENTER" -> target!!.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            "TAB" -> target!!.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            else -> throw ToolFailure("INVALID_ARGUMENT", text(R.string.err_argument_invalid, "key"))
        }
        invalidate()
        if (!accepted) throw ToolFailure("ACTION_REJECTED", text(R.string.err_key_rejected, key))
        return acceptedAction().put("key", key)
    }
    suspend fun screenshot(args: JSONObject, ensure: () -> Unit, onApp: (String) -> Unit = {}): JSONObject {
        val retry = args.optBoolean("retryOnUiChange")
        fun window(): ScreenshotWindow {
            ensure()
            val owners = if (retry) mutableMapOf<Int, String>() else null
            val root = authorizedRoot("phone_screenshot", null, owners)
            return ScreenshotWindow(root.packageName.toString(), root.windowId, windowEpoch, owners.orEmpty())
        }
        return captureScreenshot(retry, ::window, onApp) { checkWindow ->
            captureFrame(args, ensure, checkWindow)
        }
    }

    private suspend fun captureFrame(args: JSONObject, ensure: () -> Unit, checkWindow: () -> Unit): JSONObject {
        var captured: Bitmap? = null
        try {
            suspendCancellableCoroutine<Unit> { continuation ->
                takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
                    override fun onFailure(errorCode: Int) {
                        if (continuation.isActive) continuation.resumeWithException(ToolFailure("SCREENSHOT_UNAVAILABLE", text(R.string.err_screenshot_rejected, errorCode)))
                    }
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        val buffer = screenshot.hardwareBuffer
                        try {
                            if (!continuation.isActive) return
                            checkWindow()
                            val hardware = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                                ?: throw ToolFailure("SCREENSHOT_UNAVAILABLE", text(R.string.err_screenshot_unavailable))
                            try { captured = hardware.copy(Bitmap.Config.ARGB_8888, false) }
                            finally { hardware.recycle() }
                            continuation.resume(Unit)
                        } catch (error: Exception) { if (continuation.isActive) continuation.resumeWithException(error) }
                        finally { buffer.close() }
                    }
                })
            }
            val source = captured ?: throw ToolFailure("SCREENSHOT_UNAVAILABLE", text(R.string.err_screenshot_conversion_failed))
            // 压缩期间保留主线程处理暂停、撤权和窗口事件的能力。
            return withContext(Dispatchers.Default) { encodeScreenshot(source, args, ensure) }
        } finally { captured?.recycle() }
    }
}
