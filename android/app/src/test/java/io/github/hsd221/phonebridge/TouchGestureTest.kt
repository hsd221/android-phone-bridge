package io.github.hsd221.phonebridge

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class TouchGestureTest {
    private fun gesture() = JSONObject().put("packageName", "com.example.app")
        .put("path", JSONArray("[[0,1],[80,90],[160,200]]"))

    @Test fun requiresAnExplicitGrantAndRespectsBothPauses() {
        val tool = "phone_gesture"
        assertTrue(tool in BridgeTools.all && tool in BridgeTools.operations)
        assertEquals(Capability.OPERATE, BridgeTools.capability(tool))
        val allowed = AccessPolicy(tools = setOf(tool))
        allowed.requireTool(tool)
        for (policy in listOf(AccessPolicy(), AccessPolicy(capabilities = setOf(Capability.OPERATE)),
            AccessPolicy(tools = setOf("phone_tap", "phone_swipe")), allowed.copy(pausedAll = true),
            allowed.copy(pausedOperations = true))) {
            assertThrows(ToolFailure::class.java) { policy.requireTool(tool) }
        }
    }

    @Test fun pathsAreBoundedPhysicalPixelsAndBothFingersMustMove() {
        val plan = TouchGesture.parse(gesture().put("secondPath", JSONArray("[[40,5],[40,90]]")).put("holdMs", 700))
        assertEquals(700L, plan.holdMs)
        assertEquals(400L, plan.durationMs)
        assertEquals(listOf(TouchPoint(0, 1), TouchPoint(80, 90), TouchPoint(160, 200)), plan.paths.first())
        assertEquals(2, plan.paths.size)
        for (key in listOf("path", "secondPath")) {
            for (bad in listOf("[]", "[[1,2]]", "[[1],[2,3]]", "[[2,2],[2,2]]", "[[1,2],[2,3,4]]",
                "[[0,1],[-1,0]]", "[[0,1],[0,16385]]", "[[0,1],[0,1.5]]", "[[0,1],[0,\"2\"]]",
                JSONArray((1..17).map { listOf(it, 2) }).toString())) {
                assertEquals("INVALID_ARGUMENT", assertThrows(ToolFailure::class.java) {
                    TouchGesture.parse(gesture().put(key, JSONArray(bad)))
                }.code)
            }
        }
        for ((key, bad) in listOf("holdMs" to -1, "holdMs" to 2001, "durationMs" to 99, "durationMs" to 3001,
            "durationMs" to "500", "secondPath" to gesture().getJSONArray("path"))) {
            assertThrows(ToolFailure::class.java) { TouchGesture.parse(gesture().put(key, bad)) }
        }
    }

    @Test fun movementFollowsCompletedHoldAndRechecksAccess() = runBlocking {
        for (hold in listOf(false, true)) {
            val events = mutableListOf<String>()
            runTouchGesture(hold, { events.add("check") }) { phase, complete ->
                events.add(phase.name)
                complete(true)
                true
            }
            assertEquals(if (hold) listOf("check", "HOLD", "check", "MOVE") else listOf("check", "MOVE"), events)
        }
    }

    @Test fun interruptionDoesNotMoveOrReplayAndReleasesACompletedHold() = runBlocking {
        val events = mutableListOf<TouchPhase>()
        lateinit var finishHold: (Boolean) -> Unit
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            runTouchGesture(true, {}) { phase, complete ->
                events.add(phase)
                if (phase == TouchPhase.HOLD) finishHold = complete
                true
            }
        }
        assertEquals(listOf(TouchPhase.HOLD), events)
        job.cancel()
        finishHold(true)
        job.join()
        assertEquals(listOf(TouchPhase.HOLD, TouchPhase.RELEASE), events)
    }

    @Test fun failuresAfterContactAreUncertainAndNeverRetried() {
        for (failure in listOf("denied", "interrupted", "moveRejected", "holdRejected")) {
            val events = mutableListOf<TouchPhase>()
            val error = assertThrows(ToolFailure::class.java) {
                runBlocking {
                    runTouchGesture(true, {
                        if (failure == "denied" && events.isNotEmpty()) throw ToolFailure("APP_CHANGED", "changed")
                    }) { phase, complete ->
                        events.add(phase)
                        if (phase == TouchPhase.HOLD && failure == "holdRejected" ||
                            phase == TouchPhase.MOVE && failure == "moveRejected") false
                        else { complete(failure != "interrupted"); true }
                    }
                }
            }
            assertEquals(failure != "holdRejected", error.outcomeUnknown)
            when (failure) {
                "denied" -> {
                    assertEquals("APP_CHANGED", error.code)
                    assertEquals(listOf(TouchPhase.HOLD, TouchPhase.RELEASE), events)
                }
                "moveRejected" -> assertEquals(listOf(TouchPhase.HOLD, TouchPhase.MOVE, TouchPhase.RELEASE), events)
                else -> assertEquals(listOf(TouchPhase.HOLD), events)
            }
        }
    }
}
