package io.github.hsd221.phonebridge

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.yield
import org.json.JSONArray
import org.json.JSONObject

private val packageTools = setOf("phone_open_app", "phone_tap", "phone_swipe", "phone_gesture", "phone_input", "phone_back", "phone_key")
private val compactTools = setOf("phone_status", "phone_apps", "phone_ui", "phone_notifications", "phone_media")
private val binaryTools = setOf("phone_screenshot", "phone_media_read")
private const val MAX_BATCH_DATA = 10 * 1024 * 1024

internal data class BatchStep(val tool: String, val args: JSONObject, val delayMs: Long, val waitFor: UiQuery? = null) {
    val operation get() = tool in BridgeTools.operations
    val minimumMs get() = delayMs + (waitFor?.args?.optLong("waitForStableMs") ?: 0L) + args.optLong("waitForStableMs")

    fun authorize(policy: AccessPolicy, localPackage: String) {
        policy.requireTool(tool)
        if (waitFor != null || args.has("target")) policy.requireTool("phone_ui")
        waitFor?.expectedPackage?.let {
            if (it == localPackage) throw ToolFailure("APP_DENIED", text(R.string.err_app_local_only))
            policy.requireApp(it)
        }
        val app = args.opt("packageName") as? String ?: return
        if (app == localPackage) throw ToolFailure("APP_DENIED", text(R.string.err_app_local_only))
        policy.requireApp(app, operation = true)
        if (args.has("target")) policy.requireApp(app)
    }
}

internal fun ToolFailure.toResult(acceptErrorReason: Boolean, unknown: Boolean = outcomeUnknown) =
    toolError(code, message, unknown, step, if (acceptErrorReason) reason else null)

internal fun toolError(code: String, message: String, unknown: Boolean = false, step: Int? = null, reason: String? = null): JSONObject =
    JSONObject().put("ok", false).put("error", JSONObject().put("code", code).put("message", message).apply {
        if (reason != null) put("reason", reason)
        if (unknown) put("outcomeUnknown", true)
        if (step != null) put("step", step)
    })

/** 整批只占一个队列位置，共用连接、截止时间和互斥锁。每步仍按原工具授权。 */
internal class ToolBatch private constructor(val steps: List<BatchStep>, private val parallel: Boolean) {
    companion object {
        const val MAX_STEPS = 8

        private fun condition(step: JSONObject, app: String?): UiQuery? {
            if (!step.has("waitFor")) return null
            val args = step.optJSONObject("waitFor") ?: invalidArgument("waitFor")
            args.requireOnly(setOf("query", "target", "waitMs", "waitForStableMs"))
            validateSelector(args, "query")
            validateSelector(args, "target")
            validateUiTiming(args)
            if (args.has("query") && args.has("target")) invalidArgument("waitFor")
            if (!args.has("query") && !args.has("target") && !args.has("waitForStableMs")) invalidArgument("waitFor")
            return UiQuery(args, "phone_batch", app)
        }

        fun parse(input: JSONObject): ToolBatch {
            input.requireOnly(setOf("steps", "mode", "packageName"))
            val mode = input.opt("mode") ?: "sequence"
            if (mode != "sequence" && mode != "parallel") invalidArgument("mode")
            val parallel = mode == "parallel"
            if (input.has("packageName")) requirePackage(input.opt("packageName"))
            val array = input.optJSONArray("steps") ?: invalidArgument("steps")
            if (array.length() !in 1..MAX_STEPS) invalidArgument("steps")
            val seen = mutableSetOf<String>()
            var binary = false
            var stale = false
            val steps = List(array.length()) { i ->
                try {
                    val step = array.optJSONObject(i) ?: invalidArgument("steps")
                    step.requireOnly(setOf("tool", "args", "delayMs", "waitFor"))
                    val tool = step.opt("tool") as? String ?: invalidArgument("tool")
                    if (tool in setOf("phone_batch", "phone_unlock", "phone_lock", "phone_file_list", "phone_file_transfer")) invalidArgument("tool")
                    val operation = tool in BridgeTools.operations
                    if (parallel && (operation || !seen.add(tool) || step.has("delayMs") || step.has("waitFor"))) invalidArgument("mode")
                    if (tool in binaryTools) {
                        if (binary) invalidArgument("steps")
                        binary = true
                    }
                    val args = if (step.has("args")) {
                        val supplied = step.optJSONObject("args") ?: invalidArgument("args")
                        JSONObject(supplied, supplied.keys().asSequence().toList().toTypedArray())
                    } else JSONObject()
                    if (tool in packageTools && input.has("packageName") && !args.has("packageName")) {
                        args.put("packageName", input.getString("packageName"))
                    }
                    if (tool in compactTools && !args.has("compact")) args.put("compact", true)
                    val expected = args.opt("packageName") as? String ?: input.opt("packageName") as? String
                    val waitFor = condition(step, expected)
                    if (waitFor != null) stale = true
                    if (stale && args.has("nodeId")) invalidArgument("nodeId")
                    if (tool == "phone_ui" || operation) stale = true
                    validateToolArguments(tool, args)
                    BatchStep(tool, args, boundedInt("delayMs", step.opt("delayMs") ?: 0, 0..5000).toLong(), waitFor)
                } catch (failure: ToolFailure) {
                    throw ToolFailure(failure.code, failure.message, step = i + 1)
                }
            }
            return ToolBatch(steps, parallel)
        }
    }

    fun authorize(policy: AccessPolicy, localPackage: String) {
        steps.forEachIndexed { index, step ->
            try { step.authorize(policy, localPackage) }
            catch (failure: ToolFailure) { throw ToolFailure(failure.code, failure.message, step = index + 1) }
        }
    }

    fun checkDeadline(remainingMs: Long) {
        val minimum = if (parallel) steps.maxOf { it.minimumMs } else steps.sumOf { it.minimumMs }
        if (minimum >= remainingMs) throw ToolFailure("EXPIRED", text(R.string.err_request_expired))
    }

    suspend fun execute(
        ensure: () -> Unit,
        finish: (Int, JSONObject?) -> Unit = { _, _ -> },
        acceptErrorReason: Boolean = true,
        call: suspend (Int, BatchStep) -> JSONObject,
    ): JSONObject {
        var remaining = MAX_BATCH_DATA
        suspend fun run(index: Int): JSONObject {
            val step = steps[index]
            // 连续同步动作之间也要让主线程处理暂停、取消和窗口变化。
            if (step.delayMs > 0) delay(step.delayMs) else if (!parallel && index > 0) yield()
            currentCoroutineContext().ensureActive()
            ensure()
            var result: JSONObject? = null
            try {
                result = try {
                    val data = call(index, step)
                    // 只读返回可能很大。保留操作回执和协议封装的空间，避免超过 WebSocket 帧上限。
                    if (!step.operation) {
                        val size = data.toString().toByteArray(Charsets.UTF_8).size
                        if (size > remaining) throw ToolFailure("RESULT_TOO_LARGE", text(R.string.err_batch_result_too_large))
                        remaining -= size
                    }
                    JSONObject().put("ok", true).put("data", data)
                } catch (failure: ToolFailure) {
                    failure.toResult(acceptErrorReason)
                } catch (_: TimeoutCancellationException) {
                    currentCoroutineContext().ensureActive()
                    toolError("TIMEOUT", text(R.string.request_timed_out), step.operation)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: SecurityException) {
                    toolError("PERMISSION_REQUIRED", text(R.string.android_permission_denied), step.operation)
                } catch (_: Exception) {
                    toolError("EXECUTION_FAILED", text(R.string.tool_execution_failed), step.operation)
                }
                currentCoroutineContext().ensureActive()
                ensure()
                return result
            } finally {
                finish(index, result)
            }
        }

        val results = if (parallel) coroutineScope {
            steps.indices.map { index -> async { run(index) } }.awaitAll()
        } else buildList {
            for (index in steps.indices) {
                val item = run(index)
                add(item)
                if (!item.getBoolean("ok")) break
            }
        }
        val failed = results.indexOfFirst { !it.getBoolean("ok") }
        val rows = JSONArray(results)
        if (failed < 0) return JSONObject().put("ok", true).put("data", JSONObject().put("results", rows))
        val error = results[failed].getJSONObject("error")
        return toolError(error.getString("code"), error.getString("message"), error.optBoolean("outcomeUnknown"), failed + 1,
            error.opt("reason") as? String)
            .apply { getJSONObject("error").put("results", rows) }
    }
}
