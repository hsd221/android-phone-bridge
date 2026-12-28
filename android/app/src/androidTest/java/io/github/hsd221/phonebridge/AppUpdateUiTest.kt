package io.github.hsd221.phonebridge

import android.app.Activity
import android.app.AlertDialog
import android.app.Instrumentation
import android.app.UiAutomation
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Rect
import android.graphics.Typeface
import android.os.Build
import android.os.SystemClock
import android.text.Spanned
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.text.style.URLSpan
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.TextView
import androidx.core.view.OneShotPreDrawListener
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import androidx.lifecycle.Lifecycle
import io.github.hsd221.phonebridge.ui.BridgeUi
import io.github.hsd221.phonebridge.ui.UpdateNotes
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Runs only on an explicitly selected, unpaired test emulator; never contacts GitHub. */
@RunWith(AndroidJUnit4::class)
class AppUpdateUiTest {
    @get:Rule val appUpdates = AppUpdateFixture()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val prefs = BridgePrefs(instrumentation.targetContext)
    private val disclaimerPrefs = instrumentation.targetContext.getSharedPreferences("disclaimer", Context.MODE_PRIVATE)
    private val updatePrefs = instrumentation.targetContext.getSharedPreferences("app_updates", Context.MODE_PRIVATE)
    private var prepared = false

    @Before fun prepare() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("permissionUiTest") == "true")
        assertTrue("Update UI tests require a dedicated emulator", Build.HARDWARE in setOf("ranchu", "goldfish"))
        assertNull("Update UI tests refuse to replace a paired identity", prefs.identity)
        assertNull(prefs.pendingRevocation)
        assertTrue(prefs.preferences.edit().clear().commit())
        assertTrue(updatePrefs.edit().clear().commit())
        prepared = true
    }

    @After fun cleanup() {
        if (prepared) {
            assertTrue(prefs.preferences.edit().clear().commit())
            assertTrue(disclaimerPrefs.edit().clear().commit())
            assertTrue(updatePrefs.edit().clear().commit())
        }
    }

    private val chineseNotes = "新增检查更新与下载入口。"
    private fun release(tag: String = "v9.0.0-pre.10", zh: String = chineseNotes) = AppRelease(
        tag, requireNotNull(AppVersion.parse(tag)),
        "https://github.com/hsd221/android-phone-bridge/releases/download/$tag/phone-bridge-${tag.removePrefix("v")}.apk",
        "## 中文更新说明 ($tag)\n\n$zh\n\n---\n\n## Release Notes (EN) ($tag)\n\n### Added\n- **Check for updates**",
    )

    private fun dialog(activity: MainActivity, field: String = "updateDialog"): AlertDialog? =
        MainActivity::class.java.getDeclaredField(field).apply { isAccessible = true }.get(activity) as? AlertDialog

    private fun eventually(description: String, condition: () -> Boolean) {
        val deadline = android.os.SystemClock.elapsedRealtime() + 10000
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            if (condition()) return
            Thread.sleep(100)
        }
        fail(description)
    }

    @Test fun firstDisclaimerBlocksEarlyDismissalAndPrecedesTheUpdatePrompt() {
        appUpdates.acknowledgeDisclaimer = false
        assertTrue(disclaimerPrefs.edit().clear().commit())
        appUpdates.requestFactory = { UpdateCheckRequest(load = { release() }) }
        // 冷启动时 launch 返回可能已超过三秒，直接在弹窗首帧验证提前关闭。
        val firstFrame = AtomicReference<Result<Long>>()
        appUpdates.afterResume = { activity ->
            val notice = requireNotNull(dialog(activity, "disclaimerDialog"))
            val confirm = notice.getButton(AlertDialog.BUTTON_POSITIVE)
            OneShotPreDrawListener.add(confirm) {
                firstFrame.set(runCatching {
                    val started = SystemClock.uptimeMillis()
                    assertNull(dialog(activity))
                    assertFalse(confirm.isEnabled)
                    confirm.performClick()
                    notice.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK))
                    notice.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK))
                    val outside = MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN, -100f, -100f, 0)
                    try { notice.dispatchTouchEvent(outside) } finally { outside.recycle() }
                    assertTrue(notice.isShowing)
                    assertFalse(Disclaimer(activity).acknowledged)
                    started
                })
            }
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            eventually("Disclaimer did not draw") { firstFrame.get() != null }
            firstFrame.getAndSet(null).getOrThrow()
            scenario.recreate()
            eventually("Disclaimer did not unlock after recreation") {
                var enabled = false
                scenario.onActivity { activity ->
                    val notice = requireNotNull(dialog(activity, "disclaimerDialog"))
                    assertNull(dialog(activity))
                    enabled = notice.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled
                }
                enabled
            }
            val started = requireNotNull(firstFrame.get()).getOrThrow()
            assertTrue("Disclaimer unlocked too early", SystemClock.uptimeMillis() - started >= 3000)
            scenario.onActivity { activity ->
                val notice = requireNotNull(dialog(activity, "disclaimerDialog"))
                notice.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
                assertTrue(Disclaimer(activity).acknowledged)
            }
            eventually("Pending update did not follow the disclaimer") {
                var shown = false
                scenario.onActivity { shown = dialog(it)?.isShowing == true && dialog(it, "disclaimerDialog") == null }
                shown
            }
        }
    }

    @Test fun revisedDisclaimerPromptsAgainAndSettingsShowsTheSameText() {
        appUpdates.acknowledgeDisclaimer = false
        assertTrue(disclaimerPrefs.edit().putString("acknowledgedRevision", "older").commit())
        prefs.setPermissions(mode = AppMode.BLOCKLIST, tools = setOf("phone_ui"))
        val policy = prefs.policy()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            eventually("Updated disclaimer was not presented") {
                var ready = false
                scenario.onActivity {
                    val notice = requireNotNull(dialog(it, "disclaimerDialog"))
                    assertEquals(it.getString(R.string.disclaimer_message), notice.findViewById<TextView>(android.R.id.message).text.toString())
                    ready = notice.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled
                }
                ready
            }
            scenario.onActivity { requireNotNull(dialog(it, "disclaimerDialog")).getButton(AlertDialog.BUTTON_POSITIVE).performClick() }
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                assertNull(dialog(activity, "disclaimerDialog"))
                activity.findViewById<Button>(R.id.nav_settings).performClick()
                activity.findViewById<Button>(R.id.open_disclaimer).performClick()
                val notice = requireNotNull(dialog(activity, "disclaimerDialog"))
                assertEquals(activity.getString(R.string.disclaimer_message), notice.findViewById<TextView>(android.R.id.message).text.toString())
                assertTrue(notice.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled)
                notice.cancel()
                assertTrue(Disclaimer(activity).acknowledged)
                val english = activity.createConfigurationContext(Configuration().apply { setLocale(Locale.ENGLISH) })
                assertEquals("Disclaimer", english.getString(R.string.disclaimer_title))
                assertTrue("Language switch invalidated acknowledgement", Disclaimer(english).acknowledged)
                assertEquals(policy, prefs.policy())
            }
        }
    }

    @Test fun manualCheckSurvivesRecreationAndDownloadsOnlyAfterUserAction() {
        val calls = AtomicInteger()
        val result = CompletableDeferred<AppRelease>()
        val opened = AtomicReference<Intent>()
        val monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                if (intent.action != Intent.ACTION_VIEW) return null
                opened.set(Intent(intent))
                return Instrumentation.ActivityResult(Activity.RESULT_OK, null)
            }
        }
        appUpdates.requestFactory = {
            UpdateCheckRequest(load = {
                if (calls.incrementAndGet() == 1) AppUpdateFixture.currentRelease() else result.await()
            })
        }
        instrumentation.addMonitor(monitor)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    activity.findViewById<Button>(R.id.nav_settings).performClick()
                    assertTrue(activity.findViewById<TextView>(R.id.update_current_version).text.contains(BuildConfig.VERSION_NAME))
                    assertEquals("The initial opening must check automatically", 1, calls.get())
                    assertEquals(View.GONE, activity.findViewById<Button>(R.id.download_update).visibility)
                    val check = activity.findViewById<Button>(R.id.check_updates)
                    check.performClick()
                    check.performClick()
                    assertFalse(check.isEnabled)
                    assertTrue(activity.findViewById<TextView>(R.id.update_status).text.contains("正在检查"))
                    assertEquals(2, calls.get())
                    assertNull(opened.get())
                }
                scenario.recreate()
                scenario.onActivity { activity ->
                    assertTrue(activity.findViewById<Button>(R.id.nav_settings).isSelected)
                    assertFalse(activity.findViewById<Button>(R.id.check_updates).isEnabled)
                    assertEquals(2, calls.get())
                }
                val update = release()
                result.complete(update)
                eventually("Update result did not reach the recreated settings page") {
                    var shown = false
                    scenario.onActivity { activity -> shown = activity.findViewById<Button>(R.id.download_update).visibility == View.VISIBLE }
                    shown
                }
                scenario.onActivity { activity ->
                    assertTrue(activity.findViewById<TextView>(R.id.update_status).text.contains(update.tag))
                    assertEquals(chineseNotes, activity.findViewById<TextView>(R.id.update_notes).text.toString())
                    assertEquals(View.GONE, activity.findViewById<Button>(R.id.toggle_update_notes).visibility)
                    assertNull(dialog(activity))
                    assertTrue(activity.findViewById<Button>(R.id.check_updates).isEnabled)
                    assertNull("Checking updates must never start a download", opened.get())
                    activity.findViewById<Button>(R.id.download_update).performClick()
                    assertEquals(update.downloadUrl, opened.get().dataString)
                    assertTrue(opened.get().hasCategory(Intent.CATEGORY_BROWSABLE))
                    activity.findViewById<View>(R.id.open_releases).performClick()
                    assertEquals(AppUpdates.RELEASES_URL, opened.get().dataString)
                }
                scenario.recreate()
                scenario.onActivity { activity ->
                    assertEquals(2, calls.get())
                    assertEquals(View.VISIBLE, activity.findViewById<Button>(R.id.download_update).visibility)
                    assertTrue(activity.findViewById<TextView>(R.id.update_status).text.contains(update.tag))
                }
            }
        } finally { instrumentation.removeMonitor(monitor) }
    }

    @Test fun failuresRemainRetryableAndEqualVersionsDoNotOfferADownload() {
        val calls = AtomicInteger()
        appUpdates.requestFactory = {
            UpdateCheckRequest(currentVersion = "0.3.0-pre.7+installed", load = {
                if (calls.incrementAndGet() == 2) throw UpdateCheckException("测试网络暂时不可用，请重试。")
                release("v0.3.0-pre.7+other-build")
            })
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.findViewById<Button>(R.id.nav_settings).performClick()
                val check = activity.findViewById<Button>(R.id.check_updates)
                check.performClick()
                assertTrue(check.isEnabled)
                assertTrue(activity.findViewById<TextView>(R.id.update_status).text.contains("请重试"))
                assertEquals(View.GONE, activity.findViewById<Button>(R.id.download_update).visibility)
                check.performClick()
                assertEquals(3, calls.get())
                assertEquals("已是最新版本", activity.findViewById<TextView>(R.id.update_status).text.toString())
                assertEquals(View.GONE, activity.findViewById<Button>(R.id.download_update).visibility)
                assertEquals(View.GONE, activity.findViewById<TextView>(R.id.update_notes).visibility)
            }
            scenario.recreate()
            scenario.onActivity { activity ->
                assertEquals(3, calls.get())
                assertEquals("已是最新版本", activity.findViewById<TextView>(R.id.update_status).text.toString())
                assertTrue(activity.findViewById<Button>(R.id.check_updates).isEnabled)
            }
        }
    }

    @Test fun finishingTheActivityCancelsItsPendingCheck() {
        val cancelled = CountDownLatch(1)
        val result = CompletableDeferred<AppRelease>()
        lateinit var request: UpdateCheckRequest
        appUpdates.requestFactory = {
            UpdateCheckRequest(load = { try { result.await() } finally { cancelled.countDown() } }).also { request = it }
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.findViewById<Button>(R.id.nav_settings).performClick()
                assertTrue(request.busy)
            }
        }
        assertTrue("Finishing the Activity leaked the in-flight update check", cancelled.await(5, TimeUnit.SECONDS))
        assertNull(request.changed)
        assertNull(request.release)
        assertNull(prefs.identity)
    }

    @Test fun automaticCheckAndItsPromptSurviveRotationAndLaterDismissal() {
        val calls = AtomicInteger()
        val result = CompletableDeferred<AppRelease>()
        lateinit var request: UpdateCheckRequest
        appUpdates.requestFactory = {
            UpdateCheckRequest(load = { calls.incrementAndGet(); result.await() }).also { request = it }
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                assertEquals(1, calls.get())
                assertTrue(request.busy)
                assertNull(dialog(activity))
            }
            scenario.recreate()
            scenario.onActivity {
                assertEquals(1, calls.get())
                assertTrue(request.busy)
            }
            result.complete(release())
            eventually("Automatic check did not show its update prompt") {
                var shown = false
                scenario.onActivity { shown = dialog(it)?.isShowing == true }
                shown
            }
            scenario.recreate()
            scenario.onActivity { activity ->
                assertEquals(1, calls.get())
                val prompt = requireNotNull(dialog(activity))
                assertTrue(prompt.isShowing)
                assertEquals(chineseNotes, prompt.findViewById<TextView>(R.id.update_prompt_notes).text.toString())
                prompt.findViewById<Button>(R.id.update_prompt_later).performClick()
            }
            instrumentation.waitForIdleSync()
            scenario.recreate()
            scenario.onActivity { activity ->
                assertEquals(1, calls.get())
                assertNull(request.pendingPrompt)
                assertNull(dialog(activity))
            }
        }
    }

    @Test fun automaticPromptDownloadsOnlyWhenTheUserChoosesIt() {
        val update = release()
        val opened = AtomicReference<Intent>()
        appUpdates.requestFactory = { UpdateCheckRequest(load = { update }) }
        val monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                if (intent.action != Intent.ACTION_VIEW) return null
                opened.set(Intent(intent))
                return Instrumentation.ActivityResult(Activity.RESULT_OK, null)
            }
        }
        instrumentation.addMonitor(monitor)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    assertNull("Automatic checks must wait for a download choice", opened.get())
                    requireNotNull(dialog(activity)).findViewById<Button>(R.id.update_prompt_download).performClick()
                }
                eventually("The update choice did not open its download intent") { opened.get() != null }
                assertEquals(update.downloadUrl, opened.get().dataString)
                assertTrue(opened.get().hasCategory(Intent.CATEGORY_BROWSABLE))
            }
        } finally { instrumentation.removeMonitor(monitor) }
    }

    @Test fun leavingAnOpenPromptOrChoosingLaterOnlySilencesThisLaunch() {
        val calls = AtomicInteger()
        appUpdates.requestFactory = { UpdateCheckRequest(load = { calls.incrementAndGet(); release() }) }
        // 先测短暂失焦，再测完整后台切换，避免 AndroidX 两类过渡页面交错退出。
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var original: AlertDialog
            scenario.onActivity {
                original = requireNotNull(dialog(it))
                assertTrue(original.isShowing)
            }
            scenario.moveToState(Lifecycle.State.STARTED)
            scenario.moveToState(Lifecycle.State.RESUMED)
            scenario.onActivity { activity ->
                assertSame(original, dialog(activity))
                assertEquals(1, calls.get())
                original.findViewById<Button>(R.id.update_prompt_later).performClick()
            }
            instrumentation.waitForIdleSync()
            for (state in listOf(Lifecycle.State.STARTED, Lifecycle.State.CREATED)) {
                scenario.moveToState(state)
                scenario.moveToState(Lifecycle.State.RESUMED)
                scenario.onActivity {
                    assertNull(dialog(it))
                    assertEquals(1, calls.get())
                }
            }
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { assertTrue(requireNotNull(dialog(it)).isShowing) }
            scenario.moveToState(Lifecycle.State.CREATED)
            scenario.moveToState(Lifecycle.State.RESUMED)
            scenario.onActivity {
                assertNull(dialog(it))
                assertEquals(2, calls.get())
            }
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { assertTrue(requireNotNull(dialog(it)).isShowing) }
        }
        assertEquals(3, calls.get())
    }

    @Test fun skippingSurvivesRelaunchButStillAllowsManualDownloadAndNewerVersions() {
        var update = release()
        val calls = AtomicInteger()
        appUpdates.requestFactory = { UpdateCheckRequest(load = { calls.incrementAndGet(); update }) }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                requireNotNull(dialog(activity)).findViewById<Button>(R.id.update_prompt_skip).performClick()
            }
            instrumentation.waitForIdleSync()
            scenario.onActivity { assertNull(dialog(it)) }
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                assertNull(dialog(activity))
                activity.findViewById<Button>(R.id.nav_settings).performClick()
                assertEquals(View.VISIBLE, activity.findViewById<Button>(R.id.download_update).visibility)
                activity.findViewById<Button>(R.id.check_updates).performClick()
                assertEquals(3, calls.get())
                assertTrue(activity.findViewById<TextView>(R.id.update_status).text.contains(update.tag))
                assertEquals(View.VISIBLE, activity.findViewById<Button>(R.id.download_update).visibility)
                assertNull(dialog(activity))
            }
        }
        update = release("v9.0.0-pre.11")
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                assertEquals(4, calls.get())
                assertTrue(requireNotNull(dialog(activity)).isShowing)
            }
        }
    }

    @Test fun localizedMarkdownIsStyledAndOnlyOverflowingNotesCanBeExpanded() {
        val markdown = """
            ### 新增
            - **文件传输** 和 `phone_file_list`
              - *子项* [说明](javascript:alert)
            - ![图片说明](https://example.invalid/image)

            ### 修复
            1. 修复下载
            2. 保留权限
        """.trimIndent()
        appUpdates.requestFactory = { UpdateCheckRequest(load = { release(zh = markdown) }) }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val prompt = requireNotNull(dialog(activity))
                val notes = prompt.findViewById<TextView>(R.id.update_prompt_notes).text as Spanned
                assertTrue(notes.startsWith("新增\n"))
                assertTrue(notes.endsWith("2. 保留权限"))
                assertTrue(notes.contains("•  文件传输 和 phone_file_list"))
                assertTrue(notes.contains("子项 说明"))
                assertTrue(notes.contains("图片说明"))
                listOf("###", "**", "`", "javascript:", "example.invalid", "Release Notes", "Check for updates", "---")
                    .forEach { assertFalse("Unexpected raw markup or language: $it", notes.contains(it)) }
                assertTrue(notes.getSpans(0, notes.length, RelativeSizeSpan::class.java).isNotEmpty())
                val bold = notes.indexOf("文件传输")
                assertTrue(notes.getSpans(bold, bold + 1, StyleSpan::class.java).any { it.style == Typeface.BOLD })
                val code = notes.indexOf("phone_file_list")
                assertTrue(notes.getSpans(code, code + 1, TypefaceSpan::class.java).any { it.family == "monospace" })
                assertTrue(notes.getSpans(0, notes.length, URLSpan::class.java).isEmpty())
                assertEquals(notes.toString(), activity.findViewById<TextView>(R.id.update_notes).text.toString())
                prompt.findViewById<Button>(R.id.update_prompt_later).performClick()
            }
            scenario.onActivity { it.findViewById<Button>(R.id.nav_settings).performClick() }
            eventually("Missing expand action for long notes") {
                var ready = false
                scenario.onActivity {
                    val toggle = it.findViewById<Button>(R.id.toggle_update_notes)
                    ready = toggle.isShown && toggle.height > 0 && toggle.width > 0
                }
                ready
            }
            scenario.onActivity { activity ->
                val toggle = activity.findViewById<Button>(R.id.toggle_update_notes)
                toggle.requestRectangleOnScreen(Rect(0, 0, toggle.width, toggle.height), true)
            }
            scenario.onActivity { activity ->
                val notes = activity.findViewById<TextView>(R.id.update_notes)
                val toggle = activity.findViewById<Button>(R.id.toggle_update_notes)
                val visible = Rect()
                assertTrue(toggle.getGlobalVisibleRect(visible))
                assertEquals(toggle.height, visible.height())
                assertEquals(toggle.width, visible.width())
                assertEquals(4, notes.maxLines)
                val last = notes.layout.lineCount - 1
                assertTrue(notes.layout.getEllipsisCount(last) > 0)
                assertTrue(notes.layout.getLineWidth(last) <= notes.width + 1)
                assertEquals(activity.getString(R.string.expand_update_notes), toggle.text.toString())
                toggle.performClick()
                assertEquals(activity.getString(R.string.collapse_update_notes), toggle.text.toString())
            }
            instrumentation.waitForIdleSync()
            scenario.onActivity { activity ->
                val notes = activity.findViewById<TextView>(R.id.update_notes)
                assertTrue(notes.lineCount > 4)
            }
            scenario.recreate()
            eventually("Expanded release notes were not laid out after rotation") {
                var ready = false
                scenario.onActivity {
                    val toggle = it.findViewById<Button>(R.id.toggle_update_notes)
                    ready = toggle.height > 0 && toggle.width > 0
                }
                ready
            }
            scenario.onActivity { activity ->
                val notes = activity.findViewById<TextView>(R.id.update_notes)
                assertTrue(notes.maxLines > 4)
                val toggle = activity.findViewById<Button>(R.id.toggle_update_notes)
                assertEquals(View.VISIBLE, toggle.visibility)
                toggle.requestRectangleOnScreen(Rect(0, 0, toggle.width, toggle.height), true)
                toggle.performClick()
                assertEquals(4, notes.maxLines)
            }
            eventually("Collapse left the expand button off screen or behind navigation") {
                var visible = false
                scenario.onActivity {
                    val notes = it.findViewById<TextView>(R.id.update_notes)
                    val toggle = it.findViewById<Button>(R.id.toggle_update_notes)
                    val navigation = it.findViewById<Button>(R.id.nav_settings).parent as View
                    val rect = Rect()
                    val nav = Rect()
                    visible = notes.lineCount == 4 && toggle.getGlobalVisibleRect(rect) && rect.height() == toggle.height &&
                        navigation.getGlobalVisibleRect(nav) && rect.bottom <= nav.top
                }
                visible
            }
        }
    }

    @Test fun longNotesScrollWithoutMovingActionsAndEnglishUsesTheAppLocale() {
        val update = release(zh = "- 更新内容\n".repeat(80).trim())
        appUpdates.requestFactory = { UpdateCheckRequest(load = { update }) }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val english = activity.createConfigurationContext(Configuration().apply { setLocale(Locale.ENGLISH) })
                val ui = BridgeUi(english)
                val translated = UpdateNotes(ui).apply { bind(update) }
                assertEquals("Added\n•  Check for updates", translated.text.toString())
                assertTrue(translated.text is Spanned)
            }
            eventually("Long update notes did not get a scrollable viewport") {
                var ready = false
                scenario.onActivity { activity ->
                    val message = requireNotNull(dialog(activity)).findViewById<TextView>(R.id.update_prompt_notes)
                    ready = message.height > 0 && (message.parent as View).canScrollVertically(1)
                }
                ready
            }
            scenario.onActivity { activity ->
                val prompt = requireNotNull(dialog(activity))
                listOf(R.id.update_prompt_skip, R.id.update_prompt_download, R.id.update_prompt_later).forEach {
                    val button = prompt.findViewById<Button>(it)
                    val visible = Rect()
                    assertTrue(button.getGlobalVisibleRect(visible))
                    assertEquals(button.height, visible.height())
                    assertEquals(button.width, visible.width())
                }
            }
        }
    }

    @Test fun internalNavigationAndBackgroundReturnsDoNotRestartLaunchChecks() {
        val calls = AtomicInteger()
        appUpdates.requestFactory = { UpdateCheckRequest(load = { calls.incrementAndGet(); AppUpdateFixture.currentRelease() }) }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                assertEquals(1, calls.get())
                activity.startActivity(Intent(activity, AppPermissionsActivity::class.java))
            }
            eventually("Application permissions page did not resume") {
                var resumed = false
                instrumentation.runOnMainSync {
                    val permissions = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                        .filterIsInstance<AppPermissionsActivity>().firstOrNull()
                    resumed = permissions != null
                    permissions?.finish()
                }
                resumed
            }
            eventually("Main page did not resume from internal navigation") { scenario.state == Lifecycle.State.RESUMED }
            assertEquals(1, calls.get())
            repeat(2) {
                scenario.moveToState(Lifecycle.State.CREATED)
                scenario.moveToState(Lifecycle.State.RESUMED)
                scenario.onActivity { activity ->
                    assertEquals(1, calls.get())
                    assertNull(dialog(activity))
                }
            }
        }
    }

    @Test fun backgroundResultsReachSettingsWithoutPromptingOnReturn() {
        val calls = AtomicInteger()
        val first = CompletableDeferred<AppRelease>()
        lateinit var request: UpdateCheckRequest
        appUpdates.requestFactory = {
            UpdateCheckRequest(load = { calls.incrementAndGet(); first.await() }).also { request = it }
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.moveToState(Lifecycle.State.CREATED)
            first.complete(release())
            eventually("Background check result was not retained") {
                var done = false
                scenario.onActivity { done = request.checked }
                done
            }
            scenario.onActivity { assertNull("Background completion opened a window", dialog(it)) }
            scenario.moveToState(Lifecycle.State.RESUMED)
            scenario.onActivity { activity ->
                assertEquals(1, calls.get())
                assertFalse(request.busy)
                assertNull(request.pendingPrompt)
                assertNull(dialog(activity))
                activity.findViewById<Button>(R.id.nav_settings).performClick()
                assertTrue(activity.findViewById<TextView>(R.id.update_status).text.contains(release().tag))
                assertEquals(View.VISIBLE, activity.findViewById<Button>(R.id.download_update).visibility)
            }
        }
    }

    @Test fun automaticFailuresAndCurrentVersionsStayQuietAndBackCancelsThePrompt() {
        val calls = AtomicInteger()
        appUpdates.requestFactory = {
            UpdateCheckRequest(load = {
                when (calls.incrementAndGet()) {
                    1 -> throw UpdateCheckException("测试网络暂时不可用，请重试。")
                    2 -> AppUpdateFixture.currentRelease()
                    else -> release()
                }
            })
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                assertEquals(1, calls.get())
                assertNull(dialog(activity))
                activity.findViewById<Button>(R.id.nav_settings).performClick()
                assertTrue(activity.findViewById<TextView>(R.id.update_status).text.contains("请重试"))
            }
            scenario.moveToState(Lifecycle.State.CREATED)
            scenario.moveToState(Lifecycle.State.RESUMED)
            assertEquals("Returning to the app must not retry a failed check", 1, calls.get())
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                assertEquals(2, calls.get())
                assertNull(dialog(activity))
                assertEquals("已是最新版本", activity.findViewById<TextView>(R.id.update_status).text.toString())
            }
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> requireNotNull(dialog(activity)).cancel() }
            instrumentation.waitForIdleSync()
            scenario.recreate()
            scenario.onActivity { activity ->
                assertEquals(3, calls.get())
                assertNull(dialog(activity))
            }
        }
    }

    @Test fun reopeningAnInternalPageDoesNotScheduleAnUpdatePrompt() {
        val calls = AtomicInteger()
        val result = CompletableDeferred<AppRelease>()
        lateinit var request: UpdateCheckRequest
        appUpdates.requestFactory = {
            UpdateCheckRequest(load = {
                calls.incrementAndGet()
                result.await()
            }).also { request = it }
        }
        ActivityScenario.launch(MainActivity::class.java).use { main ->
            main.onActivity { activity ->
                assertEquals(1, calls.get())
                activity.startActivity(Intent(activity, AppPermissionsActivity::class.java))
            }
            var permissions: AppPermissionsActivity? = null
            eventually("Internal page did not resume") {
                instrumentation.runOnMainSync {
                    permissions = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                        .filterIsInstance<AppPermissionsActivity>().firstOrNull()
                }
                permissions != null
            }
            val child = requireNotNull(permissions)
            try {
                assertEquals(1, calls.get())
                instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
                    .executeShellCommand("input keyevent KEYCODE_HOME").use {
                        android.os.ParcelFileDescriptor.AutoCloseInputStream(it).readBytes()
                    }
                eventually("Home did not stop the internal page") {
                    var stopped = false
                    instrumentation.runOnMainSync {
                        stopped = child in ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.STOPPED)
                    }
                    stopped
                }
                result.complete(release())
                eventually("Missing result after leaving the internal page") {
                    var checked = false
                    instrumentation.runOnMainSync { checked = request.checked }
                    checked
                }
                instrumentation.runOnMainSync {
                    instrumentation.targetContext.startActivity(Intent(instrumentation.targetContext, AppPermissionsActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
                }
                eventually("The existing internal page did not resume") {
                    var resumed = false
                    instrumentation.runOnMainSync {
                        resumed = child in ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                    }
                    resumed
                }
                instrumentation.runOnMainSync {
                    assertEquals(1, calls.get())
                    assertNull(request.pendingPrompt)
                }
                main.onActivity { assertNull("An update prompt interrupted the internal page", dialog(it)) }
            } finally {
                instrumentation.runOnMainSync { if (!child.isDestroyed) child.finish() }
            }
            eventually("Main did not resume after closing the internal page") { main.state == Lifecycle.State.RESUMED }
            main.onActivity { activity ->
                assertEquals(1, calls.get())
                assertNull(dialog(activity))
                assertTrue(activity.findViewById<TextView>(R.id.update_status).text.contains(release().tag))
            }
        }
    }
}
