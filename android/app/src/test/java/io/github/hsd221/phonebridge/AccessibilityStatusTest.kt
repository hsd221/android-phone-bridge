package io.github.hsd221.phonebridge

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AccessibilityStatusTest {
    @Test fun onlyTheExactServiceCountsAndUnreadableSettingsStayUnknown() {
        val full = "com.example.app/com.example.app.Reader"
        val short = "com.example.app/.Reader"
        fun enabled(value: String?) = accessibilityEnabled(full, short) { value }
        assertEquals(true, enabled("other/.Reader:$full"))
        assertEquals(true, enabled("$short:other/.Reader"))
        assertEquals(false, enabled("other/.Reader:$short.extra:com.example.app/.Other"))
        assertEquals(false, enabled(""))
        assertNull(enabled(null))
        assertNull(accessibilityEnabled(full, short) { throw SecurityException("denied") })
    }

    @Test fun statusAndErrorsUseTheSameStateAndDoNotAssumeTheSwitchIsOff() {
        for ((enabled, expected) in listOf(false to AccessibilityState.DISABLED, true to AccessibilityState.ENABLED_BUT_DISCONNECTED,
            null to AccessibilityState.SETTING_UNREADABLE)) {
            val status = AccessibilityStatus(enabled, connected = false)
            assertEquals(expected, status.state)
            val detail = status.toJson()
            assertEquals(expected.name, detail.getString("state"))
            assertEquals(enabled ?: JSONObject.NULL, detail.get("enabled"))
            assertFalse(detail.getBoolean("connected"))
            val failure = status.state.failure()
            assertEquals("ACCESSIBILITY_UNAVAILABLE", failure.code)
            assertEquals(expected.name, failure.reason)
            assertEquals(text(expected.messageId), failure.message)
            assertFalse(failure.outcomeUnknown)
            assertFalse(failure.toResult(acceptErrorReason = false).getJSONObject("error").has("reason"))
            val connected = AccessibilityStatus(enabled, connected = true)
            assertEquals(AccessibilityState.CONNECTED, connected.state)
            assertEquals(if (enabled == true) R.string.permission_allowed_connected else R.string.connected, connected.messageId)
            assertTrue(connected.toJson().getBoolean("connected"))
        }
    }

    @Test fun disconnectionEndsSuspendedReadsWithoutMarkingTheOutcomeUnknown() = runBlocking {
        val session = AccessibilitySession()
        val read = async(start = CoroutineStart.UNDISPATCHED) {
            runCatching { session.guard(operation = false) { awaitCancellation() } }.exceptionOrNull()
        }
        session.disconnect()
        val failure = withTimeout(1000) { read.await() } as ToolFailure
        assertEquals("DISCONNECTED_DURING_OPERATION", failure.reason)
        assertFalse(failure.outcomeUnknown)
    }

    @Test fun lateGestureCallbackCannotResumeMovementOnANewConnection() = runBlocking {
        val old = AccessibilitySession()
        val phases = mutableListOf<TouchPhase>()
        lateinit var finishHold: (Boolean) -> Unit
        val gesture = async(start = CoroutineStart.UNDISPATCHED) {
            runCatching {
                old.guard(operation = true) {
                    runTouchGesture(hold = true, verify = {}) { phase, complete ->
                        phases.add(phase)
                        if (phase == TouchPhase.HOLD) finishHold = complete
                        true
                    }
                }
            }.exceptionOrNull()
        }
        old.disconnect()
        val reconnected = AccessibilitySession()
        finishHold(true)
        val failure = withTimeout(1000) { gesture.await() } as ToolFailure
        assertEquals("DISCONNECTED_DURING_OPERATION", failure.reason)
        assertTrue(failure.outcomeUnknown)
        assertEquals(listOf(TouchPhase.HOLD, TouchPhase.RELEASE), phases)
        assertEquals("new request", reconnected.guard(operation = true) { "new request" })
    }

    @Test fun interruptedBatchStopsAndNeverReplaysOnReconnection() = runBlocking {
        for (reasons in listOf(true, false)) {
            val session = AccessibilitySession()
            val key = JSONObject().put("tool", "phone_key").put("args", JSONObject().put("key", "BACK"))
            val plan = ToolBatch.parse(JSONObject().put("steps", JSONArray().put(key).put(key)))
            var calls = 0
            val result = async(start = CoroutineStart.UNDISPATCHED) {
                plan.execute({}, acceptErrorReason = reasons) { _, step ->
                    session.guard(step.operation) { calls++; awaitCancellation() }
                }
            }
            session.disconnect()
            val error = withTimeout(1000) { result.await() }.getJSONObject("error")
            assertEquals(1, error.getInt("step"))
            val rows = error.getJSONArray("results")
            assertEquals(1, rows.length())
            for (item in listOf(error, rows.getJSONObject(0).getJSONObject("error"))) {
                assertEquals("ACCESSIBILITY_UNAVAILABLE", item.getString("code"))
                assertTrue(item.getBoolean("outcomeUnknown"))
                assertEquals(if (reasons) "DISCONNECTED_DURING_OPERATION" else null, item.opt("reason"))
                assertEquals(text(R.string.err_accessibility_interrupted), item.getString("message"))
            }
            assertEquals(1, calls)
        }
    }
}
