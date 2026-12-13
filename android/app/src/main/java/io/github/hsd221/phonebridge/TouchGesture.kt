package io.github.hsd221.phonebridge

import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONObject
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal data class TouchPoint(val x: Int, val y: Int)

internal data class TouchGesture(val paths: List<List<TouchPoint>>, val holdMs: Long, val durationMs: Long) {
    companion object {
        fun parse(args: JSONObject): TouchGesture {
            fun path(key: String): List<TouchPoint> {
                val array = args.optJSONArray(key) ?: invalidArgument(key)
                if (array.length() !in 2..16) invalidArgument(key)
                val points = List(array.length()) { i ->
                    val pair = array.optJSONArray(i) ?: invalidArgument(key)
                    if (pair.length() != 2) invalidArgument(key)
                    TouchPoint(boundedInt(key, pair.opt(0), 0..16384), boundedInt(key, pair.opt(1), 0..16384))
                }
                if (points.all { it == points.first() }) invalidArgument(key)
                return points
            }
            val paths = listOfNotNull(path("path"), if (args.has("secondPath")) path("secondPath") else null)
            if (paths.size == 2 && paths.first().first() == paths.last().first()) invalidArgument("secondPath")
            return TouchGesture(paths, boundedInt("holdMs", args.opt("holdMs") ?: 0, 0..2000).toLong(),
                boundedInt("durationMs", args.opt("durationMs") ?: 400, 100..3000).toLong())
        }
    }
}

internal enum class TouchPhase { HOLD, MOVE, RELEASE }

/** 长按完成后指针仍按下。取消或复核失败时只尝试原地抬起，不移动、不重放。 */
internal suspend fun runTouchGesture(
    hold: Boolean,
    verify: () -> Unit,
    dispatch: (TouchPhase, (Boolean) -> Unit) -> Boolean,
): Unit = suspendCancellableCoroutine { continuation ->
    fun failed(error: ToolFailure) {
        if (continuation.isActive) continuation.resumeWithException(error)
    }
    fun interrupted() = failed(ToolFailure("GESTURE_CANCELLED", text(R.string.err_gesture_cancelled), outcomeUnknown = true))
    fun move() {
        if (!continuation.isActive) {
            if (hold) dispatch(TouchPhase.RELEASE) {}
            return
        }
        try {
            verify()
            val accepted = dispatch(TouchPhase.MOVE) { completed ->
                if (!completed) interrupted()
                else if (continuation.isActive) continuation.resume(Unit)
            }
            if (!accepted) throw ToolFailure("ACTION_REJECTED", text(R.string.err_gesture_rejected))
        } catch (error: Exception) {
            if (hold) dispatch(TouchPhase.RELEASE) {}
            if (error is ToolFailure) failed(ToolFailure(error.code, error.message, hold || error.outcomeUnknown))
            else interrupted()
        }
    }
    if (!hold) move() else {
        verify()
        val accepted = dispatch(TouchPhase.HOLD) { completed -> if (completed) move() else interrupted() }
        if (!accepted) failed(ToolFailure("ACTION_REJECTED", text(R.string.err_gesture_rejected)))
    }
}
