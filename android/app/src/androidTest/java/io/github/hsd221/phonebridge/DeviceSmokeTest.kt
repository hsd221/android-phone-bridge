package io.github.hsd221.phonebridge

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.UiAutomation
import android.content.Intent
import android.widget.Button
import android.widget.EditText
import android.widget.Switch
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ConnectionPool
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.TimeUnit

/** Dedicated device/emulator only. Run using scripts/android-smoke.ts, never a personal phone implicitly. */
@RunWith(AndroidJUnit4::class)
class DeviceSmokeTest {
    @get:Rule val appUpdates = AppUpdateFixture()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val arguments = InstrumentationRegistry.getArguments()
    private val base = arguments.getString("bridgeUrl")!!
    private val token = arguments.getString("harnessToken")!!
    private val prefs = BridgePrefs(context)
    private val demo = "io.github.hsd221.phonebridge.demo"
    private val homePackage get() = context.packageManager.resolveActivity(
        Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), android.content.pm.PackageManager.MATCH_DEFAULT_ONLY)
        ?.activityInfo?.packageName ?: error("Dedicated emulator has no resolvable HOME activity")
    private val requestId = AtomicInteger()
    private val harnessClient = BridgeNetwork.client.newBuilder().connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS)).build()
    private fun note(message: String) = instrumentation.sendStatus(0, android.os.Bundle().apply { putString("stream", "$message\n") })
    private suspend fun onStableMain(scenario: ActivityScenario<MainActivity>, phase: String, action: (MainActivity) -> Unit) {
        val deadline = android.os.SystemClock.elapsedRealtime() + 15000
        var previous: MainActivity? = null
        var stableSince = 0L
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            var current: MainActivity? = null
            instrumentation.runOnMainSync {
                current = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                    .filterIsInstance<MainActivity>().singleOrNull { !it.isDestroyed && !it.isFinishing && it.hasWindowFocus() }
            }
            val now = android.os.SystemClock.elapsedRealtime()
            if (current != null && current === previous && scenario.state == Lifecycle.State.RESUMED) {
                if (now - stableSince >= 300) {
                    note("Smoke UI phase: $phase; stable resumed MainActivity")
                    // Invoke exactly once. Lifecycle or action failures remain failures; never
                    // relaunch the screen or replay pairing/unpairing to hide a destroyed Activity.
                    scenario.onActivity { activity -> assertSame("MainActivity changed before $phase", current, activity); action(activity) }
                    return
                }
            } else { previous = current; stableSince = now }
            delay(100)
        }
        fail("MainActivity did not stably resume before $phase; scenario=${scenario.state}")
    }
    private fun activeWindowState(): Pair<String?, Boolean> {
        val accessibility = PhoneAccessibilityService.instance ?: error("Accessibility service disconnected during navigation")
        return accessibility.rootInActiveWindow?.packageName?.toString() to accessibility.windows.any {
            it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD
        }
    }
    private suspend fun awaitForeground(expected: String, phase: String) {
        val deadline = android.os.SystemClock.elapsedRealtime() + 15000
        var stableSince = 0L
        var last: Pair<String?, Boolean>? = null
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            last = activeWindowState()
            val now = android.os.SystemClock.elapsedRealtime()
            if (last == (expected to false)) {
                if (stableSince == 0L) stableSince = now
                if (now - stableSince >= 300) {
                    note("PASS: $phase settled at $expected with no IME.")
                    return
                }
            } else stableSince = 0L
            delay(100)
        }
        fail("$phase did not settle at expected=$expected with no IME, observed=$last")
    }
    private fun mcp(tool: String, args: JSONObject = JSONObject()): JSONObject {
        val request = JSONObject().put("jsonrpc", "2.0").put("id", requestId.incrementAndGet()).put("method", "tools/call")
            .put("params", JSONObject().put("name", tool).put("arguments", args))
        harnessClient.newCall(Request.Builder().url("$base/mcp").header("Authorization", "Bearer $token")
            .header("Accept", "application/json, text/event-stream").post(request.toString().toRequestBody("application/json".toMediaType())).build()).execute().use {
            assertEquals(200, it.code)
            val envelope = JSONObject(it.body!!.string())
            assertFalse(envelope.toString(), envelope.has("error"))
            val result = envelope.getJSONObject("result")
            val content = result.getJSONArray("content").getJSONObject(0)
            if (content.getString("type") == "image") return JSONObject(result.getJSONArray("content").getJSONObject(1).getString("text"))
                .apply { getJSONObject("data").put("data", content.getString("data")) }
            return JSONObject(content.getString("text"))
        }
    }
    private fun ok(tool: String, args: JSONObject = JSONObject()): JSONObject {
        val result = mcp(tool, args); assertTrue(result.toString(), result.getBoolean("ok")); return result.getJSONObject("data")
    }
    private fun denied(code: String, tool: String, args: JSONObject = JSONObject()) {
        val result = mcp(tool, args); assertFalse(result.toString(), result.getBoolean("ok")); assertEquals(code, result.getJSONObject("error").getString("code"))
    }
    private suspend fun awaitConnection(description: String) {
        val deadline = android.os.SystemClock.elapsedRealtime() + 60000
        var last: JSONObject? = null
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            if (!BridgeService.connected) { delay(250); continue }
            last = mcp("phone_status")
            if (last.optBoolean("ok")) {
                if (last.getJSONObject("data").optBoolean("connected")) return
            } else assertTrue(last.toString(), last.getJSONObject("error").getString("code") in setOf("PHONE_OFFLINE", "CONNECTION_REPLACED", "TIMEOUT"))
            delay(250)
        }
        fail("$description: $last; linkStatus=${BridgeService.linkStatus}")
    }
    private fun app() = JSONObject().put("packageName", demo)
    private fun fullStatus() = ok("phone_status", JSONObject().put("compact", false))
    private fun containsUiText(view: View, value: String): Boolean =
        (view is TextView && view.text.contains(value)) ||
            (view is ViewGroup && (0 until view.childCount).any { containsUiText(view.getChildAt(it), value) })
    private fun awaitUi(expectedText: String? = null): JSONObject {
        var last: JSONObject? = null
        repeat(30) {
            last = mcp("phone_ui")
            if (last!!.optBoolean("ok")) {
                val data = last!!.getJSONObject("data")
                val nodes = data.getJSONArray("nodes")
                val observed = expectedText == null || (0 until nodes.length()).any { nodes.getJSONObject(it).optString("text") == expectedText }
                if (data.getString("packageName") == demo && observed) return data
            }
            Thread.sleep(300)
        }
        val windows = PhoneAccessibilityService.instance?.windows?.joinToString { window ->
            val bounds = android.graphics.Rect().also(window::getBoundsInScreen)
            "${window.root?.packageName}:type=${window.type},layer=${window.layer},active=${window.isActive},focused=${window.isFocused},visible=${window.root?.isVisibleToUser},bounds=$bounds"
        }
        fail("Demo UI unavailable (expected text=$expectedText): $last; windows=$windows"); throw IllegalStateException()
    }
    private fun node(ui: JSONObject, key: String, value: String): JSONObject {
        val nodes = ui.getJSONArray("nodes")
        return (0 until nodes.length()).map(nodes::getJSONObject).first { it.optString(key) == value }
    }
    private suspend fun awaitTapNotification() {
        val manager = context.getSystemService(NotificationManager::class.java)
        val regions = context.resources.getStringArray(R.array.call_regions)
        val deadline = android.os.SystemClock.elapsedRealtime() + 5000
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            val extras = manager.activeNotifications.firstOrNull { it.id == BridgeNotificationChannels.TOOL_CALL_ID }
                ?.notification?.extras
            val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
            if (title.contains(context.getString(R.string.call_tap)) && title.contains("工具桥测试页") && regions.any { it in title }) {
                assertTrue(extras?.getCharSequence(Notification.EXTRA_TEXT).toString().contains("phone_tap"))
                assertFalse(extras.toString().contains("bridge smoke"))
                assertFalse(extras.toString().contains("确认测试"))
                return
            }
            delay(100)
        }
        fail("Node tap notification did not identify the action, screen area and demo app")
    }
    private fun actOnFreshNode(tool: String, key: String, value: String, args: JSONObject) {
        repeat(8) {
            val target = node(awaitUi(), key, value)
            val result = mcp(tool, JSONObject(args.toString()).put("nodeId", target.getString("nodeId")))
            if (result.optBoolean("ok")) {
                assertAccessibilityAction(result.getJSONObject("data"))
                return
            }
            val error = result.getJSONObject("error")
            // Only a confirmed pre-dispatch stale-node refusal permits a newly observed action.
            assertEquals(result.toString(), "STALE_NODE", error.getString("code"))
            assertFalse(error.optBoolean("outcomeUnknown"))
            Thread.sleep(300)
        }
        fail("UI never stabilized for $tool")
    }
    private fun assertAccessibilityAction(data: JSONObject) {
        assertTrue(data.getBoolean("accepted"))
        assertEquals("accessibility", data.getString("path"))
    }
    private fun verifyTargetBatch() {
        val steps = JSONArray()
        fun step(tool: String, args: JSONObject) {
            steps.put(JSONObject().put("tool", tool).put("args", args))
        }
        step("phone_input", JSONObject().put("target", "测试输入框").put("text", "batch smoke").put("waitMs", 3000))
        step("phone_tap", JSONObject().put("target", "确认测试").put("waitMs", 3000))
        step("phone_ui", JSONObject().put("query", "已确认：batch smoke").put("waitMs", 3000).put("textOnly", true))
        val results = ok("phone_batch", app().put("steps", steps)).getJSONArray("results")
        assertEquals(3, results.length())
        for (i in 0..1) assertAccessibilityAction(results.getJSONObject(i).getJSONObject("data"))
        val read = results.getJSONObject(2).getJSONObject("data")
        assertEquals(demo, read.getString("packageName"))
        assertFalse(read.has("nodes"))
        assertEquals("已确认：batch smoke", read.getJSONArray("texts").getString(0))
        note("PASS: one MCP batch set text, tapped by target and verified a filtered text-only result.")
    }
    private fun shell(command: String): String = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES).executeShellCommand(command)
        .use { android.os.ParcelFileDescriptor.AutoCloseInputStream(it).readBytes().toString(Charsets.UTF_8) }
    private suspend fun chooseDialogAction(label: String) {
        repeat(40) {
            var target = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES).rootInActiveWindow
                ?.findAccessibilityNodeInfosByText(label)?.firstOrNull { it.text?.toString() == label }
            while (target != null && !target.isClickable) target = target.parent
            if (target?.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK) == true) {
                instrumentation.waitForIdleSync(); return
            }
            delay(100)
        }
        fail("Dialog action was unavailable: $label")
    }
    private suspend fun authorizeShizuku() {
        val support = ShizukuSupport(context)
        assertTrue("Start non-root Shizuku before the enhanced smoke test", support.status().optBoolean("running"))
        if (!support.status().optBoolean("available")) {
            instrumentation.runOnMainSync { support.requestPermission() }
            repeat(40) {
                if (support.status().optBoolean("available")) return
                val root = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES).rootInActiveWindow
                val allow = root?.findAccessibilityNodeInfosByText("Allow all the time")?.firstOrNull()
                if (allow != null) {
                    var button = allow
                    while (button != null && !button.isClickable) button = button.parent
                    button?.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)
                }
                delay(200)
            }
        }
        assertTrue("Shizuku was not authorized as UID 2000", support.status().optBoolean("available"))
    }

    @Test fun endToEnd() = runBlocking {
        assertNull("Smoke test refuses to replace an existing phone identity", prefs.identity)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                onStableMain(scenario, "submit pairing") { activity ->
                    activity.findViewById<EditText>(R.id.pair_address).setText(base)
                    activity.findViewById<EditText>(R.id.pair_code).setText(arguments.getString("pairCode")!!)
                    activity.findViewById<Switch>(R.id.pair_allow_http).performClick()
                    activity.findViewById<Button>(R.id.pair_submit).performClick()
                }
                note("Smoke UI phase: recreate after pairing submission")
                scenario.recreate()
                repeat(150) { if (prefs.identity == null) delay(100) }
                assertNotNull("Pairing through the connection page did not save an identity", prefs.identity)
                onStableMain(scenario, "verify paired HTTP warning after recreation") { activity ->
                    assertTrue("The real HTTP connection is missing its plaintext notice", containsUiText(activity.window.decorView, "此连接使用 HTTP 明文"))
                }
            }
            instrumentation.waitForIdleSync()
            // Instrumentation restarts the target process; rebind the test service after that restart.
            shell("settings delete secure enabled_accessibility_services")
            delay(700) // Let AccessibilityManager observe disable before enabling again.
            shell("settings put secure enabled_accessibility_services ${context.packageName}/.PhoneAccessibilityService")
            shell("settings put secure accessibility_enabled 1")
            repeat(40) { if (PhoneAccessibilityService.instance == null) delay(100) }
            instrumentation.runOnMainSync { BridgeService.start(context) }
            repeat(60) { if (!BridgeService.connected) delay(250) }
            assertTrue("Phone did not connect", BridgeService.connected)
            denied("CAPABILITY_DENIED", "phone_ui")
            prefs.setFlag("pausedAll", false)
            Capability.entries.forEach { prefs.setFlag("cap_${it.name}", true) }
            prefs.setApp(demo, AppAccess(read = true, operate = true))
            // API 35 exposes navigation and status bars as real, visible windows.
            // Explicitly authorize those test-system packages, rather than bypassing the policy.
            prefs.setApp("com.android.launcher3", AppAccess(read = true, operate = true))
            prefs.setApp("com.android.systemui", AppAccess(read = true, operate = true))
            delay(200)
            val compact = ok("phone_status")
            assertTrue(compact.has("screen"))
            assertFalse(compact.has("apps") || compact.has("permissions") || compact.has("bridge"))
            val initialStatus = fullStatus()
            assertEquals("allowlist", initialStatus.getString("appMode"))
            assertTrue(initialStatus.toString(), initialStatus.getJSONObject("permissions").getBoolean("accessibility"))
            assertEquals("accessibility", ok("phone_open_app", app()).getString("path"))
            var ui = awaitUi()
            assertFalse(ui.getBoolean("truncated"))
            assertFalse(ui.has("truncationReasons"))
            val limited = ok("phone_ui", JSONObject().put("maxNodes", 1))
            assertTrue(limited.getBoolean("truncated"))
            assertEquals("maxNodes", limited.getJSONArray("truncationReasons").getString(0))
            actOnFreshNode("phone_input", "description", "测试输入框", app().put("text", "bridge smoke"))
            ui = awaitUi("bridge smoke")
            val button = node(ui, "text", "确认测试")
            actOnFreshNode("phone_tap", "text", "确认测试", app())
            awaitTapNotification()
            ui = awaitUi("已确认：bridge smoke")
            assertTrue(ui.toString().contains("已确认：bridge smoke"))
            val image = ok("phone_screenshot", JSONObject().put("maxDimension", 720))
            assertEquals("image/png", image.getString("mimeType"))
            assertTrue(image.getString("data").length > 100)
            assertTrue(image.getInt("displayWidth") >= image.getInt("width"))
            assertTrue(image.getInt("displayHeight") >= image.getInt("height"))
            delay(600) // 两次系统截图需留出频率限制间隔。
            val preview = ok("phone_screenshot", JSONObject().put("maxDimension", 720).put("retryOnUiChange", true)
                .put("maxBytes", 4096).put("onOversize", "thumbnail").put("thumbnailMaxDimension", 96))
            assertTrue(preview.getBoolean("thumbnail"))
            assertEquals("image/jpeg", preview.getString("mimeType"))
            assertTrue(preview.getInt("sizeBytes") in 1..4096)
            for (axis in listOf("Width" to "X", "Height" to "Y")) {
                val actual = preview.getInt(axis.first.lowercase())
                assertTrue(actual in 1..96)
                assertEquals(actual.toDouble() / preview.getInt("display" + axis.first), preview.getDouble("scale" + axis.second), 1e-8)
            }
            val bounds = button.getJSONArray("bounds")
            assertAccessibilityAction(ok("phone_tap", app().put("x", (bounds.getInt(0) + bounds.getInt(2)) / 2)
                .put("y", (bounds.getInt(1) + bounds.getInt(3)) / 2)))
            verifyTargetBatch()
            val display = context.resources.displayMetrics
            fun swipe() = app().put("fromX", display.widthPixels / 2).put("toX", display.widthPixels / 2)
                .put("fromY", display.heightPixels * 3 / 4).put("toY", display.heightPixels / 3).put("durationMs", 400)
            assertAccessibilityAction(ok("phone_swipe", swipe()))
            awaitUi()
            ok("phone_location", JSONObject().put("timeoutMs", 20000))
            val settings = "com.android.settings"
            denied("APP_DENIED", "phone_open_app", JSONObject().put("packageName", settings))
            shell("am start -a android.settings.SETTINGS")
            // 先确认设置窗口就绪，再单次检查授权，避免把窗口切换中的暂时不可读当成拒绝访问。
            awaitForeground(settings, "Settings launch")
            denied("APP_DENIED", "phone_ui")
            denied("APP_DENIED", "phone_screenshot")
            denied("APP_DENIED", "phone_screenshot", JSONObject().put("retryOnUiChange", true))
            assertTrue(settings in PhoneAccessibilityService.instance!!.deniedApps.snapshot())
            assertFalse(fullStatus().getJSONObject("apps").has(settings))
            prefs.setPermissions(mapOf(settings to AppAccess(read = true)), mode = AppMode.BLOCKLIST)
            delay(200)
            val restricted = fullStatus()
            assertEquals("blocklist", restricted.getString("appMode"))
            assertEquals(1, restricted.getJSONObject("apps").length())
            assertFalse(restricted.getJSONObject("apps").getJSONObject(settings).getBoolean("operate"))
            assertEquals(settings, ok("phone_ui").getString("packageName"))
            denied("APP_DENIED", "phone_back", JSONObject().put("packageName", settings))
            prefs.setPermissions(mode = AppMode.YOLO)
            delay(200)
            val unrestricted = fullStatus()
            assertEquals("yolo", unrestricted.getString("appMode"))
            assertEquals(0, unrestricted.getJSONObject("apps").length())
            assertEquals(settings, ok("phone_ui").getString("packageName"))
            denied("APP_DENIED", "phone_open_app", JSONObject().put("packageName", context.packageName))
            prefs.setPermissions(mode = AppMode.ALLOWLIST)
            delay(200)
            denied("APP_DENIED", "phone_ui")
            ok("phone_open_app", app()); awaitUi()
            prefs.setFlag("pausedOperations", true); delay(200)
            denied("OPERATIONS_PAUSED", "phone_back", app())
            ok("phone_ui")
            prefs.setFlag("pausedOperations", false); delay(200)
            val longSwipe = async(Dispatchers.IO) { mcp("phone_swipe", swipe().put("durationMs", 2000)) }
            delay(300)
            val queuedInput = async(Dispatchers.IO) { mcp("phone_input", app().put("text", "must never execute")) }
            delay(100); prefs.setFlag("pausedOperations", true)
            assertFalse(longSwipe.await().getBoolean("ok"))
            assertFalse(queuedInput.await().getBoolean("ok"))
            prefs.setFlag("pausedAll", true); delay(200)
            denied("PAUSED", "phone_ui")
            ok("phone_status")
            prefs.setFlag("pausedAll", false); prefs.setFlag("pausedOperations", false); delay(200)
            shell("input keyevent KEYCODE_HOME") // Activity is closed; service remains available.
            assertTrue(ok("phone_status").getBoolean("connected"))
            // Interrupt actual Android networking, then restore it without opening the APK.
            val wifiWasOn = shell("settings get global wifi_on").trim() != "0"
            val dataWasOn = shell("settings get global mobile_data").trim() != "0"
            try {
                shell("svc data disable"); shell("svc wifi disable")
                repeat(60) { if (BridgeService.connected) delay(100) }
                assertFalse("Phone stayed connected after all Android networks were disabled", BridgeService.connected)
            } finally {
                shell("svc wifi ${if (wifiWasOn) "enable" else "disable"}")
                shell("svc data ${if (dataWasOn) "enable" else "disable"}")
            }
            awaitConnection("Phone did not reconnect after network recovery")
            instrumentation.runOnMainSync { BridgeService.start(context, "reconnect") }
            repeat(60) { if (BridgeService.connected) delay(100) }
            assertFalse("Reconnect did not close the previous session", BridgeService.connected)
            awaitConnection("Phone did not reconnect after an explicit reconnect")
            ok("phone_open_app", app()); awaitUi()
            val (active, ime) = activeWindowState()
            note("Smoke navigation before BACK: active=$active, ime=$ime")
            assertAccessibilityAction(ok("phone_back", app()))
            // GLOBAL_ACTION_BACK is only accepted at return. Observe its completion
            // before starting MainActivity, so the pending BACK cannot close that new screen.
            awaitForeground(homePackage, "Accepted BACK")
            if (arguments.getString("shizuku") == "true") {
                authorizeShizuku()
                prefs.shizukuEnabled = true; delay(200)
                val enhanced = fullStatus().getJSONObject("shizuku")
                assertTrue(enhanced.getBoolean("available")); assertEquals(2000, enhanced.getInt("uid"))
                assertEquals("shizuku", ok("phone_open_app", app()).getString("path"))
                awaitUi()
                prefs.shizukuEnabled = false
            }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                onStableMain(scenario, "open unpair confirmation for cancel") { it.findViewById<Button>(R.id.unpair).performClick() }
                chooseDialogAction("取消")
                assertNotNull("Cancelling unpair changed the connection identity", prefs.identity)
                onStableMain(scenario, "open unpair confirmation for revoke") { it.findViewById<Button>(R.id.unpair).performClick() }
                chooseDialogAction("解除配对")
                assertNull("Unpair did not stop local access immediately", prefs.identity)
                assertTrue("Unpair did not pause access", prefs.policy().pausedAll)
                repeat(150) { if (prefs.pendingRevocation != null) delay(100) }
                assertNull("Bridge did not acknowledge revocation", prefs.pendingRevocation)
            }
        } finally {
            try {
                prefs.identity?.let { identity ->
                    harnessClient.newCall(Request.Builder().url("${identity.url}/device/revoke")
                        .header("Authorization", "Bearer ${identity.token}").delete().build()).execute().use { response ->
                        assertTrue("Smoke fixture identity revocation was not acknowledged", response.code in setOf(200, 401))
                    }
                }
            } finally {
                prefs.identity = null
                prefs.setFlag("pausedAll", true)
            }
        }
    }
}
