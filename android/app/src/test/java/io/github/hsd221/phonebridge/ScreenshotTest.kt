package io.github.hsd221.phonebridge

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ScreenshotTest {
    private val initial = ScreenshotWindow("com.example.app", 3, 1)

    @Test fun onlyScreenshotsAcceptBooleanRetry() {
        for (value in listOf(true, false, 1, "true", JSONObject.NULL)) {
            val args = JSONObject().put("retryOnUiChange", value)
            if (value is Boolean) validateToolArguments("phone_screenshot", args)
            else assertThrows(ToolFailure::class.java) { validateToolArguments("phone_screenshot", args) }
            assertThrows(ToolFailure::class.java) { validateToolArguments("phone_ui", args) }
        }
    }

    @Test fun transientEventsDiscardTheOldFrameAndReauthorizeBeforeRetaking() = runBlocking {
        for (duringCapture in listOf(true, false)) {
            var window = initial
            var checks = 0
            var attempts = 0
            var waits = 0
            val frame = captureScreenshot(true, { checks++; window }, pause = { waits++ }) { verify ->
                attempts++
                if (attempts == 1) window = window.copy(epoch = 2)
                if (duringCapture) verify()
                attempts
            }
            assertEquals(2, frame)
            assertEquals(2, attempts)
            assertEquals(1, waits)
            assertEquals(if (duringCapture) 5 else 4, checks)
        }
    }

    @Test fun noRetryOnOptOutChangedIdentityDenialOrSystemCaptureFailure() = runBlocking {
        for (scenario in listOf("off", "app", "window", "overlay", "appDuringDelay", "denied", "locked", "system", "cancel", "twice")) {
            var window = initial
            var attempts = 0
            var waits = 0
            val failure = runCatching {
                captureScreenshot(scenario != "off", {
                    if (waits > 0 && scenario == "denied") throw ToolFailure("APP_DENIED", "denied")
                    if (attempts == 1 && scenario == "locked") throw ToolFailure("DEVICE_LOCKED", "locked")
                    window
                }, pause = {
                    waits++
                    if (scenario == "cancel") throw CancellationException("cancelled")
                    if (scenario == "appDuringDelay") window = window.copy(packageName = "com.example.other")
                }) { verify ->
                    attempts++
                    window = when (scenario) {
                        "app" -> initial.copy(packageName = "com.example.other", epoch = 2)
                        "window" -> initial.copy(windowId = 4, epoch = 2)
                        "overlay" -> initial.copy(owners = mapOf(5 to "com.example.overlay"), epoch = 2)
                        "system" -> throw ToolFailure("SCREENSHOT_UNAVAILABLE", "failed")
                        else -> window.copy(epoch = window.epoch + 1)
                    }
                    verify()
                }
            }.exceptionOrNull()
            assertEquals(scenario, if (scenario == "twice") 2 else 1, attempts)
            assertEquals(scenario, if (scenario in listOf("twice", "denied", "cancel", "appDuringDelay")) 1 else 0, waits)
            val expected = when (scenario) {
                "denied" -> "APP_DENIED"
                "locked" -> "DEVICE_LOCKED"
                "system" -> "SCREENSHOT_UNAVAILABLE"
                "cancel" -> { assertTrue(failure is CancellationException); continue }
                else -> "UI_CHANGED"
            }
            assertEquals(scenario, expected, (failure as ToolFailure).code)
        }
    }
}
