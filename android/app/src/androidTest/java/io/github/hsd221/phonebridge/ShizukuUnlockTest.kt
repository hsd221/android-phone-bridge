package io.github.hsd221.phonebridge

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.KeyguardManager
import android.app.UiAutomation
import android.content.ComponentName
import android.content.ServiceConnection
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.RemoteException
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.Rule
import org.junit.runner.RunWith
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuRemoteProcess
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.UUID

/** Dedicated emulator only. Real shell Binder, system lockscreen and synthetic local credentials. */
@RunWith(AndroidJUnit4::class)
class ShizukuUnlockTest {
    @get:Rule val appUpdates = AppUpdateFixture()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val prefs = BridgePrefs(context)
    private val store = LocalUnlockStore(context)
    private val keyguard = context.getSystemService(KeyguardManager::class.java)
    private val power = context.getSystemService(PowerManager::class.java)
    private var activeCredential: UnlockCredential? = null
    private val component get() = "${context.packageName}/.PhoneAccessibilityService"

    private fun note(value: String) = instrumentation.sendStatus(0, Bundle().apply { putString("stream", "$value\n") })
    private fun shell(command: String): String {
        if (ShizukuSupport(context).status().optBoolean("available")) {
            // Test APK only: use this library's legacy process API to configure
            // and remove synthetic emulator credentials locally. No automation
            // connection exists in instrumentation while the product owns one.
            val method = Shizuku::class.java.getDeclaredMethod("newProcess", Array<String>::class.java, Array<String>::class.java, String::class.java)
                .apply { isAccessible = true }
            val process = method.invoke(null, arrayOf("/system/bin/sh", "-c", command), null, null) as ShizukuRemoteProcess
            check(process.waitForTimeout(10, TimeUnit.SECONDS)) { "Synthetic emulator shell command timed out" }
            val result = process.inputStream.use { it.readBytes().toString(Charsets.UTF_8).trim() }
            check(process.exitValue() == 0) { "Synthetic emulator shell command failed" }
            return result
        }
        // The test stops its own Shizuku server only after all product shell
        // sessions have closed. Ordinary UiAutomation is first created here,
        // for the subsequent accessibility-only fallback and local cleanup.
        return instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
            .executeShellCommand(command).use {
                android.os.ParcelFileDescriptor.AutoCloseInputStream(it).readBytes().toString(Charsets.UTF_8).trim()
            }
    }
    private suspend fun eventually(message: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 10000
        while (SystemClock.elapsedRealtime() < deadline) {
            if (withContext(Dispatchers.Main) { condition() }) return
            delay(100)
        }
        fail(message)
    }
    private suspend fun authorizeShizuku() {
        val support = ShizukuSupport(context)
        eventually("A real non-root Shizuku server is required") { support.status().optBoolean("running") }
        eventually("Test harness did not grant the Shizuku runtime permission") { support.status().optBoolean("available") }
        assertTrue("Shizuku is not authorized as shell UID 2000", support.status().optBoolean("available"))
    }
    // 手动交错回调和取消，保证旧连接的通知确实在新绑定建立后才到达。
    private suspend fun verifyBindingCallbacks() = withContext(Dispatchers.Main) {
        val attempts = mutableListOf<ServiceConnection>()
        val removed = mutableListOf<Pair<ServiceConnection, Boolean>>()
        val connection = ShizukuConnection(context,
            bind = { _, callback -> attempts.add(callback) },
            unbind = { _, callback, remove -> removed.add(callback to remove) },
            idleMs = 200)
        fun request() = async(start = CoroutineStart.UNDISPATCHED) {
            connection.call(5000, {}, { it.asBinder() }) { it }
        }
        val abandoned = request()
        abandoned.cancelAndJoin()
        val old = attempts.single()
        assertEquals(listOf(old to true, old to false), removed)

        val first = request()
        val cancelled = request()
        val second = request()
        assertEquals("Concurrent requests must share a single bind", 2, attempts.size)
        cancelled.cancelAndJoin()
        old.onServiceConnected(null, Binder())
        old.onServiceDisconnected(null)
        assertTrue(first.isActive && second.isActive)
        assertEquals(2, removed.size)
        val live = Binder()
        attempts.last().onServiceConnected(null, live)
        assertSame(live, first.await())
        assertSame(live, second.await())

        val started = CompletableDeferred<Unit>()
        val finish = CountDownLatch(1)
        val held = async {
            connection.call(5000, {}, { it.asBinder() }) {
                started.complete(Unit)
                check(finish.await(5, TimeUnit.SECONDS))
                it
            }
        }
        try {
            started.await()
            assertSame(live, request().await())
            delay(350)
            assertEquals("Idle timer fired during another request", 2, removed.size)
        } finally { finish.countDown() }
        assertSame(live, held.await())
        eventually("Last release did not start idle cleanup") { removed.size == 4 }
        assertEquals(listOf(attempts.last() to true, attempts.last() to false), removed.takeLast(2))
        assertEquals(2, attempts.size)

        val interrupted = async(start = CoroutineStart.UNDISPATCHED) {
            try {
                connection.call(5000, {}, { it.asBinder() }, operation = true) { error("Stale dispatch") }
            } catch (failure: ToolFailure) { failure }
        }
        connection.close()
        attempts.last().onServiceConnected(null, Binder())
        assertEquals("CANCELLED", interrupted.await().code)
    }

    private suspend fun verifyUserServiceCleanup(serverPid: String) {
        val support = ShizukuSupport(context)
        val fixture = ComponentName(instrumentation.context, DesignControlsFixture::class.java)
        fun helpers() = shell("ps -A -o PID,NAME").lineSequence().map { it.trim() }
            .filter { it.substringAfterLast(' ').startsWith("${context.packageName}:") }.toList()
        assertTrue("Status checks started a helper", helpers().isEmpty())
        verifyBindingCallbacks()
        withContext(Dispatchers.Main) {
            fun pendingInput() = launch(start = CoroutineStart.UNDISPATCHED) {
                support.input({ error("Cancelled input was dispatched") }) {}
            }
            // 取消唯一等待者后立即重绑，不等待上一次启动或死亡通知。
            val abandoned = pendingInput()
            assertTrue(abandoned.isActive)
            abandoned.cancelAndJoin()
            // 权限页和工具先后加入同一次冷绑定，取消最初的请求不能中断其余两个。
            val pending = pendingInput()
            val catalog = async(start = CoroutineStart.UNDISPATCHED) { ShizukuSupport(context.applicationContext).installedApps(prefs) }
            val launch = async(start = CoroutineStart.UNDISPATCHED) { support.launch(fixture) {} }
            assertTrue("Expected a pending Shizuku binding", pending.isActive)
            pending.cancelAndJoin()
            assertNotNull(catalog.await())
            assertEquals("shizuku", launch.await().getString("path"))
            val helper = helpers().single()
            assertTrue(helper.endsWith(" ${context.packageName}:bridge"))
            repeat(2) { assertEquals("shizuku", support.launch(fixture) {}.getString("path")) }
            repeat(8) {
                val result = support.input({ remote ->
                    assertEquals(helper, helpers().single())
                    remote.key("TAB")
                }) {}
                assertEquals("adb", result?.getString("path"))
            }
            repeat(2) { assertNotNull(support.installedApps(prefs)) }
            repeat(2) {
                // 在绑定后、读取前取消，不接触剪贴板内容。
                val cancelled = CancellationException("Cancelled after binding")
                try {
                    support.readClipboard { throw cancelled }
                    fail("Clipboard request was not cancelled")
                } catch (error: CancellationException) { assertSame(cancelled, error) }
            }
            assertEquals(helper, helpers().single())

            var dispatched = 0
            val failure = try {
                support.input({ remote ->
                    dispatched++
                    assertEquals(0, remote.key("TAB"))
                    remote.destroy()
                    remote.uid()
                }) {}
                null
            } catch (error: ToolFailure) { error }
            assertEquals("SHIZUKU_UNAVAILABLE", failure?.code)
            assertTrue("Lost reply could cause a duplicate input", failure!!.outcomeUnknown)
            assertEquals(1, dispatched)
            eventually("Unexpected helper death was not observed") { helpers().isEmpty() }
            assertNotNull(support.installedApps(prefs))
            assertNotEquals("Next request did not rebind", helper, helpers().single())
            (context.applicationContext as BridgeApplication).shizukuConnection.close()
        }
        // 必须在原服务端仍存活时检查，停止 Shizuku 会掩盖未退出的进程。
        val deadline = SystemClock.elapsedRealtime() + 5000
        var remaining = helpers()
        while (remaining.isNotEmpty() && SystemClock.elapsedRealtime() < deadline) {
            delay(100)
            remaining = helpers()
        }
        assertEquals(serverPid, shell("pidof shizuku_server"))
        assertTrue("Shizuku helpers still running after unbind: $remaining", remaining.isEmpty())
        note("PASS: shared cold bind, cancellation, stale callbacks, idle expiry, one helper PID, no input replay, rebind and zero helpers after close.")
    }
    private suspend fun verifyAdbControls() {
        val fixturePackage = instrumentation.context.packageName
        listOf(fixturePackage, "com.android.systemui").forEach {
            prefs.setApp(it, AppAccess(read = true, operate = true))
        }
        val homePackage = context.packageManager.resolveActivity(
            android.content.Intent(android.content.Intent.ACTION_MAIN).addCategory(android.content.Intent.CATEGORY_HOME),
            android.content.pm.PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName
            ?: error("Dedicated emulator has no resolvable HOME activity")
        prefs.setApp(homePackage, AppAccess(read = true, operate = true))
        android.content.ComponentName.unflattenFromString(android.provider.Settings.Secure.getString(
            context.contentResolver, android.provider.Settings.Secure.DEFAULT_INPUT_METHOD).orEmpty())?.packageName?.let {
            prefs.setApp(it, AppAccess(read = true, operate = true))
        }
        prefs.setTools(true)
        val launch = shell("am start -W -n $fixturePackage/${DesignControlsFixture::class.java.name}")
        val launchOk = launch.lineSequence().any { it.trim() == "Status: ok" }
        fun nodes(): List<JSONObject> {
            val data = PhoneAccessibilityService.instance!!.readUi(300)
            assertEquals(fixturePackage, data.getString("packageName"))
            val values = data.getJSONArray("nodes")
            return (0 until values.length()).map(values::getJSONObject)
        }
        suspend fun input(action: (IAdbTools) -> Int) {
            val result = withContext(Dispatchers.Main) {
                ShizukuSupport(context).input({ remote -> assertEquals(2000, remote.uid()); action(remote) }) {}
            }
            assertNotNull("Real Shizuku input unexpectedly fell back", result)
            assertEquals("adb", result!!.getString("path"))
            delay(150)
        }
        suspend fun point(description: String): Pair<Int, Int> {
            var target: JSONObject? = null
            eventually("ADB fixture control was unavailable: $description") {
                target = nodes().firstOrNull { it.optString("text") == description || it.optString("description") == description }
                target != null
            }
            val bounds = target!!.getJSONArray("bounds")
            return (bounds.getInt(0) + bounds.getInt(2)) / 2 to (bounds.getInt(1) + bounds.getInt(3)) / 2
        }
        fun status() = context.contentResolver.query(android.net.Uri.parse("content://io.github.hsd221.phonebridge.test.design-state/state"), null, null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null }
        var active = "none"
        try {
            eventually("ADB fixture did not become active") {
                val service = PhoneAccessibilityService.instance
                if (Build.VERSION.SDK_INT >= 33) service?.clearCache()
                val owner = service?.rootInActiveWindow?.packageName?.toString()
                active = when (owner) {
                    null -> "none"
                    fixturePackage -> "fixture"
                    homePackage -> "home"
                    context.packageName -> "bridge"
                    "com.android.systemui" -> "system"
                    else -> "other"
                }
                owner == fixturePackage
            }
        } catch (failure: AssertionError) {
            note("ADB fixture: launchOk=$launchOk, bound=${PhoneAccessibilityService.instance != null}, " +
                "active=$active, interactive=${power.isInteractive}, locked=${keyguard.isKeyguardLocked}")
            throw failure
        }
        input { remote ->
            assertEquals(-3, remote.key("POWER"))
            assertEquals(-3, remote.key("BACK; input keyevent 26"))
            assertEquals(-3, remote.tap(-1, 0))
            assertEquals(-3, remote.swipe(0, 0, 1, 1, 99))
            assertEquals(-3, remote.inputText("invalid\ninput"))
            0
        }
        assertTrue("Rejected keys changed screen power", power.isInteractive)
        val button = point("fixture coordinate control")
        input { it.swipe(button.first, button.second, button.first, button.second, 700) }
        eventually("ADB same-point swipe did not trigger a long click") { status() == "coordinate long pressed" }
        assertNotEquals("Long press also dispatched an ordinary click", "coordinate clicked", status())
        input { it.tap(button.first, button.second) }
        eventually("ADB ordinary tap did not click") { status() == "coordinate clicked" }
        val first = point("fixture first input")
        input { it.tap(first.first, first.second) }
        input { it.key("ENTER") }
        eventually("ADB ENTER did not submit the fixture editor") { status() == "editor submitted" }
        input { it.tap(first.first, first.second) }
        eventually("ADB fixture did not focus its first input before TAB") {
            val focus = PhoneAccessibilityService.instance!!.rootInActiveWindow
                ?.findFocus(android.view.accessibility.AccessibilityNodeInfo.FOCUS_INPUT)
            focus?.contentDescription?.toString() == "fixture first input"
        }
        input { it.key("TAB") }
        eventually("ADB TAB did not move focus forward") {
            nodes().any { it.optString("description") == "fixture second input" && it.optBoolean("focused") }
        }
        input { it.key("BACK") }
        eventually("IME windows did not settle after ADB BACK") {
            if (PhoneAccessibilityService.instance!!.windows.any {
                    it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD
                }) return@eventually false
            try {
                PhoneAccessibilityService.instance!!.authorizedRoot("phone_key")
                true
            } catch (failure: ToolFailure) {
                if (failure.code !in setOf("WINDOW_UNAVAILABLE", "UI_UNAVAILABLE")) throw failure
                false
            }
        }
        input { it.key("HOME") }
        eventually("ADB HOME did not activate the launcher") {
            PhoneAccessibilityService.instance?.rootInActiveWindow?.packageName?.toString() == homePackage
        }
        shell("am start -n $fixturePackage/${DesignControlsFixture::class.java.name} --ez close true")
        note("PASS: real shell UID 2000 whitelist, HOME/BACK/ENTER/TAB, and same-point long press.")
    }
    private fun setSystemCredential(credential: UnlockCredential) {
        val command = when (credential.kind) {
            UnlockKind.PIN -> "set-pin"
            UnlockKind.PASSWORD -> "set-password"
            UnlockKind.PATTERN -> "set-pattern"
        }
        check(credential.value.matches(Regex("[A-Za-z0-9]+")))
        val old = activeCredential?.let { " --old ${it.value}" }.orEmpty()
        assertTrue("Cannot configure the synthetic emulator credential", shell("cmd lock_settings $command$old ${credential.value}").contains("set to"))
        activeCredential = credential
        store.save(credential)
    }
    private fun clearSystemCredential() {
        activeCredential?.let {
            assertTrue("Cannot remove the synthetic emulator credential", shell("cmd lock_settings clear --old ${it.value}").contains("cleared"))
            activeCredential = null
        }
    }
    private suspend fun sleepAndLock() {
        shell("input keyevent KEYCODE_SLEEP")
        eventually("Synthetic device did not reach both locked states with screen off") {
            keyguard.isKeyguardLocked && keyguard.isDeviceLocked && !power.isInteractive
        }
    }
    private suspend fun revealPin() {
        shell("input keyevent KEYCODE_WAKEUP")
        shell("wm dismiss-keyguard")
        eventually("Synthetic PIN keyboard was not shown") { pinRoot() != null }
    }
    private fun pinRoot() = if (!keyguard.isKeyguardLocked || !keyguard.isDeviceLocked || !power.isInteractive) null
        else PhoneAccessibilityService.instance?.windows.orEmpty().asSequence().mapNotNull { it.root }
            .firstOrNull { it.refresh() && it.packageName?.toString() == "com.android.systemui" &&
                it.findAccessibilityNodeInfosByViewId("com.android.systemui:id/pinEntry").any { node -> node.refresh() && node.isVisibleToUser } }
    private fun pinField() = pinRoot()?.findAccessibilityNodeInfosByViewId("com.android.systemui:id/pinEntry")
        ?.singleOrNull { it.refresh() && it.isVisibleToUser }
    private suspend fun localUnlock(onReveal: suspend (RevealPhase) -> Unit = {}): JSONObject {
        val originalFlags = withContext(Dispatchers.Main) { PhoneAccessibilityService.instance!!.serviceInfo.flags }
        return withContext(Dispatchers.Main) {
            try { LocalUnlocker(context, prefs, onReveal).unlock {} }
            finally {
                assertEquals("Unlock retained temporary accessibility flags", originalFlags, PhoneAccessibilityService.instance!!.serviceInfo.flags)
            }
        }.also { delay(300) } // The shell UserService exits after its unbind transaction.
    }
    private suspend fun recoverPinLocally(credential: UnlockCredential) {
        shell("input keyevent KEYCODE_SLEEP")
        delay(200)
        revealPin()
        // Test setup/recovery uses shell key events, so it does not depend on
        // the product's temporary INCLUDE_NOT_IMPORTANT_VIEWS flag being set.
        // This synthetic credential stays inside the dedicated emulator.
        repeat(20) {
            if (pinField()?.text?.isNotEmpty() == true) shell("input keyevent KEYCODE_DEL")
        }
        assertTrue("Synthetic recovery could not clear partial input", pinField()?.text.isNullOrEmpty())
        shell("input keyevent ${credential.value.map { "KEYCODE_$it" }.joinToString(" ")} KEYCODE_ENTER")
        eventually("Synthetic local recovery did not unlock") { !keyguard.isKeyguardLocked && !keyguard.isDeviceLocked }
    }

    @Test fun recoverStoredSyntheticCredential() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("shizukuUnlockRecovery") == "true")
        assertTrue("Recovery requires a dedicated emulator", Build.HARDWARE in setOf("ranchu", "goldfish"))
        assertNull("Recovery refuses a paired app", prefs.identity)
        val credential = store.read() ?: return
        assertTrue("Recovery failed to clear the stored synthetic lock",
            shell("cmd lock_settings clear --old ${credential.value}").contains("cleared"))
        store.clear()
        prefs.unlockEnabled = false
        prefs.shizukuEnabled = false
        note("PASS: stored synthetic emulator credential cleared locally.")
    }

    @Test fun realShellInputAndDisconnection() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("shizukuUnlockTest") == "true")
        assertTrue("This test only runs on the dedicated emulator", Build.HARDWARE in setOf("ranchu", "goldfish"))
        assertNull("Refusing to replace a paired identity", prefs.identity)
        assertNull(prefs.pendingRevocation)
        assertFalse("Refusing an existing secure lock", keyguard.isDeviceSecure)
        authorizeShizuku() // No instrumentation UiAutomation may precede product shell sessions.
        val serverPid = InstrumentationRegistry.getArguments().getString("shizukuUnlockServerPid").orEmpty()
        assertTrue("The harness must identify its own Shizuku server", serverPid.matches(Regex("[1-9][0-9]*")))
        assertEquals("The harness PID does not match the running server", serverPid, shell("pidof shizuku_server"))
        // ART can rename the main thread independently of the process argv[0].
        assertEquals("shizuku_server", shell("cat /proc/$serverPid/cmdline").substringBefore('\u0000'))
        assertTrue("The harness server must retain non-root shell UID 2000",
            Regex("""(?m)^Uid:\s+2000\s+2000\s+2000\s+2000$""").containsMatchIn(shell("cat /proc/$serverPid/status")))
        val previousAccessibility = shell("settings get secure enabled_accessibility_services")
        val previousEnabled = shell("settings get secure accessibility_enabled")
        val previousDisabled = shell("cmd lock_settings get-disabled")
        val previousTimeout = shell("settings get secure lock_screen_lock_after_timeout")
        val previousInstant = shell("settings get secure lockscreen.power_button_instantly_locks")
        val random = SecureRandom()
        val pin = UnlockCredential(UnlockKind.PIN, (0 until 6).joinToString("") { random.nextInt(10).toString() })
        val password = UnlockCredential(UnlockKind.PASSWORD, "Test" + UUID.randomUUID().toString().replace("-", "").take(12))
        val pattern = UnlockCredential(UnlockKind.PATTERN, "12589")
        var primaryFailure: Throwable? = null
        try {
            assertTrue(prefs.preferences.edit().clear().commit())
            store.clear()
            shell("settings put secure lock_screen_lock_after_timeout 0")
            shell("settings put secure lockscreen.power_button_instantly_locks 1")
            shell("input keyevent KEYCODE_WAKEUP")
            shell("wm dismiss-keyguard")
            ActivityScenario.launch(MainActivity::class.java).close()
            shell("settings delete secure enabled_accessibility_services")
            delay(500)
            shell("settings put secure enabled_accessibility_services $component")
            shell("settings put secure accessibility_enabled 1")
            eventually("Accessibility did not bind") { PhoneAccessibilityService.instance != null }
            prefs.setCapabilities(true)
            prefs.unlockEnabled = true
            prefs.shizukuEnabled = true
            authorizeShizuku()
            verifyUserServiceCleanup(serverPid)
            verifyAdbControls()

            for (credential in listOf(pin, password, pattern)) {
                setSystemCredential(credential)
                eventually("Synthetic credential has not settled") { keyguard.isDeviceSecure }
                delay(400)
                sleepAndLock()
                val before = LocalUnlocker.screenState(context)
                assertTrue("Synthetic ${credential.kind} keyguard is not locked", before.getBoolean("keyguardLocked"))
                assertTrue("Synthetic ${credential.kind} device is not locked", before.getBoolean("deviceLocked"))
                val result = localUnlock()
                assertEquals("Expected a real Shizuku path, not accessibility fallback", "shizuku", result.getString("path"))
                assertTrue(result.getBoolean("unlocked"))
                assertFalse(keyguard.isKeyguardLocked)
                assertFalse(keyguard.isDeviceLocked)
                assertFalse("Confirmed shell success retained retry block", store.retryBlocked)
                assertTrue("Shell did not record credential attempt", UnlockDiagnostics.snapshot()!!.getBoolean("credentialAttempted"))
                note("PASS: real Shizuku ${credential.kind} unlocked the synthetic system keyguard.")
            }

            setSystemCredential(pin)
            sleepAndLock()
            var swipes = 0
            val loseWindows: suspend (RevealPhase) -> Unit = { phase ->
                if (phase == RevealPhase.AFTER_SWIPE) {
                    swipes++
                    // 模拟上滑后无障碍取不到新窗口。解锁流程结束时应恢复原服务标志。
                    val service = PhoneAccessibilityService.instance!!
                    service.serviceInfo = service.serviceInfo.apply {
                        flags = flags and AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS.inv()
                    }
                    assertTrue("Synthetic window loss was not reproduced", service.windows.isEmpty())
                }
            }
            val revealed = localUnlock(loseWindows)
            assertEquals(1, swipes)
            assertEquals("shizuku", revealed.getString("path"))
            assertFalse(keyguard.isKeyguardLocked)
            assertFalse(keyguard.isDeviceLocked)
            assertFalse(store.retryBlocked)
            note("PASS: Shizuku independently verified the PIN keypad after accessibility lost its window list.")

            sleepAndLock()
            revealPin()
            shell("input keyevent KEYCODE_1")
            eventually("Synthetic partial PIN did not settle") { pinField()?.text?.isNotEmpty() == true }
            val beforePartial = withContext(Dispatchers.Main) { pinField()?.text?.toString() }
            val failure = try { localUnlock(); null } catch (caught: ToolFailure) { caught }
            assertNotNull("Shell appended to existing input", failure)
            assertEquals("USER_UNLOCK_REQUIRED", failure!!.code)
            assertFalse(failure.outcomeUnknown)
            assertFalse("Partial input refusal persisted the attempt latch", store.retryBlocked)
            assertTrue("Shell changed existing input", beforePartial == withContext(Dispatchers.Main) { pinField()?.text?.toString() })
            delay(300)
            recoverPinLocally(pin)
            note("PASS: real Shizuku refuses an existing partial PIN before the durable latch.")

            sleepAndLock()
            revealPin()
            val input = ShizukuCredentialInput.open(context) {}!!
            try {
                val submission = input.preflight(pin) {}
                store.beginAttempt()
                val field = input.javaClass.getDeclaredField("remote").apply { isAccessible = true }
                val remote = field.get(input) as ILocalKeyguard
                var destroyed = false
                val disconnected = try {
                    input.enter(pin, submission, ensure = {
                        if (!destroyed && pinField()?.text?.isNotEmpty() == true) {
                            destroyed = true
                            try { remote.destroy() } catch (_: RemoteException) { }
                            val deadline = SystemClock.elapsedRealtime() + 2000
                            while (remote.asBinder().isBinderAlive && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(20)
                            assertFalse("Real shell Binder did not die", remote.asBinder().isBinderAlive)
                        }
                    }, isUnlocked = { !keyguard.isKeyguardLocked && !keyguard.isDeviceLocked })
                    null
                } catch (caught: ToolFailure) { caught }
                assertTrue("The test never interrupted actual PIN input", destroyed)
                assertNotNull("Shell disconnection was not reported", disconnected)
                assertEquals("UNLOCK_INTERRUPTED", disconnected!!.code)
                assertTrue("In-flight shell disconnection is an unknown outcome", disconnected.outcomeUnknown)
                assertTrue("Shell disconnection cleared the durable retry latch", LocalUnlockStore(context).retryBlocked)
                assertTrue("Shell disconnection unexpectedly unlocked", keyguard.isKeyguardLocked)
                val retry = try { localUnlock(); null } catch (caught: ToolFailure) { caught }
                assertEquals("UNLOCK_RETRY_BLOCKED", retry?.code)
            } finally { input.close() }
            delay(300)
            recoverPinLocally(pin)
            store.save(pin)
            note("PASS: a real Binder death after input stops the sequence and blocks automatic retry.")

            // This server was started by the emulator-only harness. Stop it to
            // validate actual unavailable-service fallback with the enhancement on.
            // Shizuku.exit() is manager-only. Return this test's remote shell
            // process before its detached child stops the harness-owned server.
            assertFalse("Synthetic recovery must unlock before stopping Shizuku", keyguard.isDeviceLocked)
            shell("(sleep 1; kill $serverPid) </dev/null >/dev/null 2>&1 &")
            eventually("Shizuku server did not stop") { !ShizukuSupport(context).status().optBoolean("running") }
            sleepAndLock()
            swipes = 0
            val missing = try { localUnlock(loseWindows); null } catch (failure: ToolFailure) { failure }
            assertEquals("UNLOCK_UI_UNAVAILABLE", missing?.code)
            assertEquals(1, swipes)
            assertFalse(missing!!.outcomeUnknown)
            assertFalse(UnlockDiagnostics.snapshot()!!.getBoolean("credentialAttempted"))
            assertFalse(store.retryBlocked)
            assertTrue(keyguard.isDeviceLocked)
            note("PASS: without either verified window list, no credential is attempted.")

            sleepAndLock()
            val fallback = localUnlock()
            assertEquals("Disconnected Shizuku did not select accessibility", "local_credential", fallback.getString("path"))
            assertTrue(fallback.getBoolean("unlocked"))
            assertTrue("Fallback changed the user's enhancement setting", prefs.shizukuEnabled)
            assertFalse(store.retryBlocked)
            note("PASS: a disconnected Shizuku server falls back to accessibility before credential input.")
        } catch (failure: Throwable) {
            primaryFailure = failure
            note("FAIL: shell suite stopped before cleanup (${failure.javaClass.simpleName}).")
            throw failure
        } finally {
            // Preserve the original test failure if environment cleanup also fails.
            try {
            delay(300)
            clearSystemCredential()
            shell("cmd lock_settings set-disabled $previousDisabled")
            if (previousAccessibility == "null" || previousAccessibility.isEmpty()) shell("settings delete secure enabled_accessibility_services")
            else shell("settings put secure enabled_accessibility_services $previousAccessibility")
            shell("settings put secure accessibility_enabled ${if (previousEnabled == "null") "0" else previousEnabled}")
            if (previousTimeout == "null") shell("settings delete secure lock_screen_lock_after_timeout")
            else shell("settings put secure lock_screen_lock_after_timeout $previousTimeout")
            if (previousInstant == "null") shell("settings delete secure lockscreen.power_button_instantly_locks")
            else shell("settings put secure lockscreen.power_button_instantly_locks $previousInstant")
            store.clear()
            prefs.unlockEnabled = false
            prefs.shizukuEnabled = false
            shell("input keyevent KEYCODE_SLEEP")
            delay(200)
            shell("input keyevent KEYCODE_WAKEUP")
            shell("wm dismiss-keyguard")
            } catch (cleanup: Throwable) {
                if (primaryFailure != null) primaryFailure.addSuppressed(cleanup) else throw cleanup
            }
        }
    }
}
