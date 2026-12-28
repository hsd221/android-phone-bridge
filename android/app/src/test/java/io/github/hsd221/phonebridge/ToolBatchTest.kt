package io.github.hsd221.phonebridge

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ToolBatchTest {
    private val app = "com.example.app"
    private fun step(tool: String, args: JSONObject = JSONObject()) = JSONObject().put("tool", tool).put("args", args)
    private fun tap() = step("phone_tap", JSONObject().put("target", "Continue"))
    private fun ui() = step("phone_ui")
    private fun status() = step("phone_status")
    private fun batch(vararg steps: JSONObject) = JSONObject().put("steps", JSONArray(steps.toList()))
    private fun sequence(vararg steps: JSONObject) = batch(*steps).put("packageName", app)
    private fun parallel(vararg steps: JSONObject) = batch(*steps).put("mode", "parallel")
    private val policy = AccessPolicy(tools = setOf("phone_tap", "phone_ui", "phone_input", "phone_apps"),
        apps = mapOf(app to AppAccess(read = true, operate = true)))

    @Test fun validatesEveryStepBeforeDispatchAndDoesNotGrantAnything() {
        val plan = ToolBatch.parse(sequence(tap(), ui(), status()))
        assertEquals(app, plan.steps[0].args.getString("packageName"))
        assertFalse(plan.steps[1].args.has("packageName"))
        assertTrue(plan.steps[1].args.getBoolean("compact"))
        assertTrue(plan.steps[2].args.getBoolean("compact"))
        val override = ToolBatch.parse(sequence(step("phone_open_app", JSONObject().put("packageName", "com.example.other")),
            step("phone_ui", JSONObject().put("compact", false))))
        assertEquals("com.example.other", override.steps[0].args.getString("packageName"))
        assertFalse(override.steps[1].args.getBoolean("compact"))
        plan.authorize(policy, "com.example.bridge")
        for ((denied, code) in listOf(
            policy.copy(pausedAll = true) to "PAUSED",
            policy.copy(pausedOperations = true) to "OPERATIONS_PAUSED",
            policy.copy(tools = setOf("phone_tap")) to "CAPABILITY_DENIED",
            policy.copy(apps = mapOf(app to AppAccess(operate = true))) to "APP_DENIED",
            policy.copy(apps = mapOf(app to AppAccess(read = true))) to "APP_DENIED",
        )) {
            assertEquals(code, assertThrows(ToolFailure::class.java) { plan.authorize(denied, "com.example.bridge") }.code)
        }
        assertEquals("APP_DENIED", assertThrows(ToolFailure::class.java) { plan.authorize(policy, app) }.code)
        val later = ToolBatch.parse(sequence(tap(), step("phone_location")))
        assertEquals(2, assertThrows(ToolFailure::class.java) { later.authorize(policy, "com.example.bridge") }.step)
        ToolBatch.parse(parallel(ui(), status())).authorize(policy.copy(pausedOperations = true), "com.example.bridge")
    }

    @Test fun rejectsNestedMixedStaleOversizeAndAmbiguousPlans() {
        val oldNode = step("phone_tap", JSONObject().put("nodeId", "old"))
        val screen = step("phone_screenshot")
        val media = step("phone_media_read", JSONObject().put("uri", "content://media/external/images/media/1"))
        val invalid = listOf(batch(), batch(*Array(9) { status() }), sequence(tap(), step("phone_input")),
            batch(step("phone_batch", batch(status()))), parallel(status(), status()), parallel(status(), tap()).put("packageName", app),
            parallel(status().put("delayMs", 1)), batch(screen, media), batch(screen, screen),
            batch(step("phone_unlock")), batch(step("phone_lock")), batch(step("bad")),
            sequence(ui(), oldNode), sequence(tap(), oldNode), batch(tap()), batch(status().put("delayMs", "5")),
            batch(status().put("delayMs", 5001)), batch(status().put("args", "bad")), batch(status().put("extra", 1)),
            batch(status()).put("mode", "random"), batch(status()).put("mode", JSONObject.NULL),
            batch(ui()).put("extra", true), batch(ui()).put("packageName", "bad"))
        for (args in invalid) assertThrows(ToolFailure::class.java) { ToolBatch.parse(args) }
        assertEquals(8, ToolBatch.parse(batch(*Array(8) { status() })).steps.size)
    }

    @Test fun conditionsRequireReadAccessAndAreCheckedBeforeAnyDispatch() {
        val point = step("phone_tap", JSONObject().put("x", 1).put("y", 2))
        fun guarded(condition: Any) = JSONObject(point.toString()).put("waitFor", condition)
        val guard = JSONObject().put("target", "Ready").put("waitForStableMs", 200).put("waitMs", 1000)
        val plan = ToolBatch.parse(sequence(point, guarded(guard).put("delayMs", 100)))
        plan.authorize(policy, "com.example.bridge")
        assertEquals(app, plan.steps[1].waitFor!!.expectedPackage)
        plan.checkDeadline(301)
        assertThrows(ToolFailure::class.java) { plan.checkDeadline(300) }
        for ((denied, code) in listOf(
            policy.copy(tools = setOf("phone_tap")) to "CAPABILITY_DENIED",
            policy.copy(apps = mapOf(app to AppAccess(operate = true))) to "APP_DENIED",
        )) {
            val failure = assertThrows(ToolFailure::class.java) { plan.authorize(denied, "com.example.bridge") }
            assertEquals(code, failure.code)
            assertEquals(2, failure.step)
        }
        for (invalid in listOf(JSONObject(), "Ready", JSONObject.NULL, JSONObject().put("query", " "),
            JSONObject().put("target", "x").put("query", "y"), JSONObject().put("waitMs", 150),
            JSONObject().put("target", "Ready").put("waitMs", 5001), JSONObject().put("waitForStableMs", 0),
            JSONObject().put("query", "x").put("unknown", 1))) {
            val failure = assertThrows(ToolFailure::class.java) { ToolBatch.parse(sequence(point, guarded(invalid))) }
            assertEquals(2, failure.step)
            assertEquals("INVALID_ARGUMENT", failure.code)
        }
        val old = step("phone_tap", JSONObject().put("nodeId", "old"))
        assertThrows(ToolFailure::class.java) { ToolBatch.parse(sequence(status().put("waitFor", guard), old)) }
        assertThrows(ToolFailure::class.java) { ToolBatch.parse(sequence(old.put("waitFor", guard))) }
        assertThrows(ToolFailure::class.java) { ToolBatch.parse(parallel(status().put("waitFor", guard))) }
    }

    @Test fun conditionsMatchOnlyTheExpectedAppAndEmptyImmediateChecksFail() = runBlocking {
        fun condition(key: String) = ToolBatch.parse(sequence(status().put("waitFor",
            JSONObject().put(key, "Ready")))).steps.single().waitFor!!
        val label = JSONObject().put("packageName", app).put("enabled", true).put("text", "Ready")
        val exact = condition("target")
        val fuzzy = condition("query")
        assertTrue(exact.matches(label))
        assertFalse(exact.matches(JSONObject(label.toString()).put("text", "ready now")))
        assertTrue(fuzzy.matches(JSONObject(label.toString()).put("text", "ready now")))
        for (check in listOf(exact, fuzzy)) {
            assertFalse(check.matches(JSONObject(label.toString()).put("password", true)))
            assertFalse(check.matches(JSONObject(label.toString()).put("packageName", "com.example.other")))
            val failure = runCatching { check.await({}) { JSONObject().put("nodes", JSONArray()) } }.exceptionOrNull()
            assertEquals("UI_NOT_FOUND", (failure as ToolFailure).code)
        }
    }

    @Test fun sequenceStopsAtFirstFailureAndReportsConfirmedPrefix() = runBlocking {
        val plan = ToolBatch.parse(sequence(tap(), tap(), ui()))
        val calls = mutableListOf<Int>()
        val result = plan.execute({}) { index, _ ->
            calls.add(index)
            if (index == 1) throw ToolFailure("GESTURE_CANCELLED", "interrupted", outcomeUnknown = true)
            JSONObject().put("accepted", true)
        }
        assertEquals(listOf(0, 1), calls)
        assertFalse(result.getBoolean("ok"))
        val error = result.getJSONObject("error")
        assertEquals(2, error.getInt("step"))
        assertEquals("GESTURE_CANCELLED", error.getString("code"))
        assertTrue(error.getBoolean("outcomeUnknown"))
        assertEquals(2, error.getJSONArray("results").length())
        assertTrue(error.getJSONArray("results").getJSONObject(0).getJSONObject("data").getBoolean("accepted"))
        assertFalse(error.getJSONArray("results").getJSONObject(1).getBoolean("ok"))
    }

    @Test fun parallelReadsOverlapAndResultsKeepRequestOrder() = runBlocking {
        val plan = ToolBatch.parse(parallel(ui(), status(), step("phone_apps")))
        val first = CompletableDeferred<Unit>()
        val third = CompletableDeferred<Unit>()
        val response = withTimeout(2000) {
            plan.execute({}) { index, step ->
                when (index) {
                    0 -> { first.complete(Unit); third.await() }
                    1 -> throw ToolFailure("TEST_FAILURE", "test")
                    2 -> { first.await(); third.complete(Unit) }
                }
                JSONObject().put("tool", step.tool)
            }
        }
        val error = response.getJSONObject("error")
        assertEquals(2, error.getInt("step"))
        val recorded = error.getJSONArray("results")
        assertEquals(3, recorded.length())
        assertEquals("phone_ui", recorded.getJSONObject(0).getJSONObject("data").getString("tool"))
        assertEquals("TEST_FAILURE", recorded.getJSONObject(1).getJSONObject("error").getString("code"))
        assertEquals("phone_apps", recorded.getJSONObject(2).getJSONObject("data").getString("tool"))
        assertFalse(error.has("outcomeUnknown"))
    }

    @Test fun cancellationDuringDelayOrInFlightNeverStartsTheNextOperation() = runBlocking {
        val calls = mutableListOf<Int>()
        val delayed = ToolBatch.parse(sequence(tap().put("delayMs", 1000), tap()))
        val queued = launch(start = CoroutineStart.UNDISPATCHED) { delayed.execute({}) { index, _ -> calls.add(index); JSONObject() } }
        queued.cancel()
        queued.join()
        assertTrue(calls.isEmpty())
        val active = async(start = CoroutineStart.UNDISPATCHED) {
            ToolBatch.parse(sequence(tap(), tap())).execute({}) { index, _ -> calls.add(index); awaitCancellation() }
        }
        active.cancel()
        active.join()
        assertEquals(listOf(0), calls)
    }

    @Test fun parallelCancellationCleansUpEveryStartedStep() = runBlocking {
        val started = List(2) { CompletableDeferred<Unit>() }
        val finished = mutableListOf<Int>()
        val job = launch {
            ToolBatch.parse(parallel(status(), ui())).execute({}, { i, result ->
                assertNull(result)
                finished.add(i)
            }) { index, _ ->
                started[index].complete(Unit)
                awaitCancellation()
            }
        }
        withTimeout(2000) { started.forEach { it.await() } }
        job.cancel()
        job.join()
        assertEquals(listOf(0, 1), finished.sorted())
    }

    @Test fun firstSynchronousActionYieldsBeforeTheNextDispatch() = runBlocking {
        val calls = mutableListOf<Int>()
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            ToolBatch.parse(sequence(tap(), tap())).execute({}) { index, _ -> calls.add(index); JSONObject() }
        }
        job.cancel()
        job.join()
        assertEquals(listOf(0), calls)
    }

    @Test fun aggregateBudgetCountsUtf8AndStopsBeforeTheNextAction() = runBlocking {
        val payload = "测".repeat(1_800_000)
        val calls = mutableListOf<Int>()
        val response = ToolBatch.parse(sequence(ui(), ui(), tap())).execute({}) { index, _ ->
            calls.add(index)
            JSONObject().put("text", payload)
        }
        val error = response.getJSONObject("error")
        assertEquals("RESULT_TOO_LARGE", error.getString("code"))
        assertEquals(2, error.getInt("step"))
        assertEquals(listOf(0, 1), calls)
        assertEquals(payload.length, error.getJSONArray("results").getJSONObject(0).getJSONObject("data").getString("text").length)
    }

    @Test fun stepTimeoutAndUnexpectedErrorsKeepTheCorrectUncertainty() = runBlocking {
        for (step in listOf(tap(), ui())) {
            val operation = step.getString("tool") == "phone_tap"
            for (code in listOf("TIMEOUT", "PERMISSION_REQUIRED", "EXECUTION_FAILED")) {
                val result = ToolBatch.parse(sequence(step, status())).execute({}) { _, _ ->
                    when (code) {
                        "TIMEOUT" -> withTimeout(1) { awaitCancellation() }
                        "PERMISSION_REQUIRED" -> throw SecurityException("synthetic")
                        else -> throw IllegalStateException("synthetic")
                    }
                }
                val failure = result.getJSONObject("error")
                assertEquals(1, failure.getInt("step"))
                assertEquals(code, failure.getString("code"))
                assertEquals(operation, failure.optBoolean("outcomeUnknown"))
                assertFalse(failure.getString("message").contains("synthetic"))
            }
        }
    }

    @Test fun authorizationChangesAndExpiredRequestsStopTheWholeBatch() = runBlocking {
        val delayed = ToolBatch.parse(sequence(tap().put("delayMs", 500), ui().put("delayMs", 300)))
        delayed.checkDeadline(801)
        assertEquals("EXPIRED", assertThrows(ToolFailure::class.java) { delayed.checkDeadline(800) }.code)
        var completed = 0
        val revoked = runCatching {
            ToolBatch.parse(sequence(tap(), tap())).execute({
                if (completed > 0) throw ToolFailure("CANCELLED", "revoked")
            }) { _, _ -> completed++; JSONObject() }
        }.exceptionOrNull()
        assertEquals("CANCELLED", (revoked as ToolFailure).code)
        assertEquals(1, completed)
        val expired = runCatching {
            ToolBatch.parse(sequence(tap())).execute({ throw ToolFailure("EXPIRED", "expired") }) { _, _ -> completed++; JSONObject() }
        }.exceptionOrNull()
        assertEquals("EXPIRED", (expired as ToolFailure).code)
        assertEquals(1, completed)
    }

    @Test fun successfulSequenceKeepsOnlyResultsAndDoesNotEchoArguments() = runBlocking {
        val input = step("phone_input", JSONObject().put("text", "synthetic private text"))
        val response = ToolBatch.parse(sequence(input, ui())).execute({}) { index, _ -> JSONObject().put("index", index) }
        assertTrue(response.getBoolean("ok"))
        assertFalse(response.toString().contains("synthetic private text"))
        val results = response.getJSONObject("data").getJSONArray("results")
        assertEquals(2, results.length())
        assertEquals(1, results.getJSONObject(1).getJSONObject("data").getInt("index"))
    }
}
