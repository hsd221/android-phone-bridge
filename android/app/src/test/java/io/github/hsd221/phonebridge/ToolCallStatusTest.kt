package io.github.hsd221.phonebridge

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ToolCallStatusTest {
    @Test fun idleHasNoCurrentTool() {
        val calls = ToolCallStatus()
        assertEquals(0, calls.count)
        assertNull(calls.currentTool)
    }

    @Test fun completingACallKeepsTheNextAcceptedCallVisible() {
        val calls = ToolCallStatus()
        calls.begin("first", "phone_location")
        calls.begin("second", "phone_ui")
        assertEquals(2, calls.count)
        assertEquals("phone_location", calls.currentTool)
        calls.finish("first")
        assertEquals(1, calls.count)
        assertEquals("phone_ui", calls.currentTool)
        calls.finish("second")
        assertEquals(0, calls.count)
        assertNull(calls.currentTool)
    }

    @Test fun cancellingAQueuedCallDoesNotHideTheRunningCall() {
        val calls = ToolCallStatus()
        calls.begin("running", "phone_location")
        calls.begin("cancelled", "phone_ui")
        calls.finish("cancelled")
        assertEquals(1, calls.count)
        assertEquals("phone_location", calls.currentTool)
    }

    @Test fun parallelResultsStayVisibleEvenWhenAnotherRequestIsQueued() {
        val calls = ToolCallStatus()
        calls.begin("queued", "phone_back")
        calls.begin("slow", "phone_location", running = true)
        calls.begin("fast", "phone_ui", running = true)
        assertEquals("phone_location", calls.currentTool)
        assertEquals(listOf("phone_location", "phone_ui"), calls.visible.map { it.tool })
        calls.finish("fast", CallOutcome.FAILED)
        assertEquals(CallOutcome.FAILED, calls.visible.last().outcome)
        calls.finish("queued", CallOutcome.CANCELLED)
        calls.finish("slow", CallOutcome.FINISHED)
        assertEquals(listOf("phone_location", "phone_ui"), calls.visible.map { it.tool })
        assertEquals(CallOutcome.FAILED, calls.visible.last().outcome)
        calls.begin("old", "phone_ui", running = true)
        calls.clear()
        calls.begin("new", "phone_status")
        assertEquals("phone_status", calls.currentTool)
        assertFalse(calls.finish("old"))
    }

    @Test fun duplicateIdsAndLateCompletionsDoNotInflateTheCount() {
        val calls = ToolCallStatus()
        calls.begin("same", "phone_ui")
        calls.begin("same", "phone_screenshot")
        assertEquals(1, calls.count)
        assertEquals("phone_screenshot", calls.currentTool)
        calls.finish("unknown")
        assertEquals(1, calls.count)
        calls.finish("same")
        calls.finish("same")
        assertEquals(0, calls.count)
    }

    @Test fun disconnectClearsAllCallsAndAllowsAFreshSession() {
        val calls = ToolCallStatus()
        calls.begin("old", "phone_input")
        calls.begin("queued", "phone_back")
        calls.clear()
        calls.finish("old")
        assertEquals(0, calls.count)
        assertNull(calls.currentTool)
        calls.begin("new", "phone_status")
        assertEquals(1, calls.count)
        assertEquals("phone_status", calls.currentTool)
    }

    @Test fun aFinishedCallRemainsReadableWithoutCountingAsRunning() {
        val calls = ToolCallStatus()
        calls.begin("tap", "phone_tap")
        calls.begin("queued", "phone_input")
        calls.finish("queued", CallOutcome.CANCELLED)
        assertEquals(listOf("phone_tap"), calls.visible.map { it.tool })
        val tap = CallSummary("phone_tap", app = "Example", start = 8)
        calls.finish("tap", CallOutcome.FINISHED, tap)
        assertFalse(calls.finish("tap"))
        assertEquals(0, calls.count)
        assertNull(calls.currentTool)
        assertEquals(tap.copy(outcome = CallOutcome.FINISHED), calls.visible.single())
        calls.clear()
        assertTrue(calls.visible.isEmpty())
        assertFalse(calls.finish("queued"))
        assertTrue(calls.visible.isEmpty())
    }

    @Test fun aBurstKeepsTheActionThroughRepeatedReadsAndBoundsHistory() {
        val calls = ToolCallStatus()
        fun complete(tool: String) {
            calls.begin(tool, tool)
            calls.finish(tool)
        }
        complete("phone_tap")
        repeat(10) { complete("phone_ui") }
        complete("phone_screenshot")
        assertEquals(listOf("phone_screenshot", "phone_ui", "phone_tap"), calls.visible.map { it.tool })
        complete("phone_back")
        assertEquals(listOf("phone_back", "phone_screenshot", "phone_ui"), calls.visible.map { it.tool })
        calls.begin("active", "phone_location")
        assertEquals(CallOutcome.RUNNING, calls.visible.first().outcome)
        calls.finish("active", CallOutcome.FAILED)
        assertEquals(CallOutcome.FAILED, calls.visible.first().outcome)
    }

    @Test fun resultsNeverReportAnUncertainOperationAsSuccessfulOrCancelled() {
        val error = JSONObject().put("code", "CANCELLED")
        val result = JSONObject().put("ok", false).put("error", error)
        assertEquals(CallOutcome.CANCELLED, CallOutcome.fromResult(result))
        error.put("outcomeUnknown", true)
        assertEquals(CallOutcome.UNKNOWN, CallOutcome.fromResult(result))
        assertEquals(CallOutcome.FAILED, CallOutcome.fromResult(JSONObject()))
        assertEquals(CallOutcome.FINISHED, CallOutcome.fromResult(JSONObject().put("ok", true)))
    }

    @Test fun quickChecksDoNotObscureTheTapButAnErrorOrSlowCallTakesPriority() {
        var now = 100L
        val calls = ToolCallStatus { now }
        calls.begin("tap", "phone_tap")
        calls.finish("tap", CallOutcome.FINISHED, CallSummary("phone_tap", start = 8))
        calls.begin("read", "phone_ui")
        assertNull(calls.precedingAction)
        calls.finish("read")
        assertEquals(8, calls.precedingAction?.start)
        now += 5000
        assertNull(calls.precedingAction)
        calls.begin("tap2", "phone_tap")
        calls.finish("tap2")
        calls.begin("check", "phone_screenshot")
        calls.finish("check", CallOutcome.FAILED)
        assertNull(calls.precedingAction)
        calls.begin("check2", "phone_ui")
        calls.finish("check2")
        assertNull(calls.precedingAction)
    }

    @Test fun lastCompletionStartsFiveSecondsAndNewWorkCancelsTheOldDeadline() {
        var now = 0L
        val calls = ToolCallStatus { now }
        calls.begin("first", "phone_tap")
        calls.finish("first")
        assertEquals(5000L, calls.remainingMs)
        now += 4999
        calls.finish("first")
        assertEquals(1L, calls.remainingMs)
        calls.begin("second", "phone_ui")
        now += 2000
        assertNull(calls.remainingMs)
        assertEquals("phone_ui", calls.currentTool)
        calls.finish("second")
        assertEquals(5000L, calls.remainingMs)
        now += 5000
        assertEquals(0L, calls.remainingMs)
        calls.begin("after-sleep", "phone_status")
        assertEquals(listOf("phone_status"), calls.visible.map { it.tool })
        calls.clear()
        assertNull(calls.remainingMs)
    }

    @Test fun positionUsesScreenThirdsAndRejectsOffScreenPoints() {
        for (row in 0..2) for (column in 0..2) {
            assertEquals(row * 3 + column, screenRegion(column * 100, row * 200, 300, 600))
        }
        assertEquals(8, screenRegion(599, 299, 600, 300))
        assertEquals(4, screenRegion(50, 50, 101, 101))
        assertNull(screenRegion(-1, 20, 100, 100))
        assertNull(screenRegion(100, 20, 100, 100))
        assertNull(screenRegion(0, 0, 0, 0))
    }
}
