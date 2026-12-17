package io.github.hsd221.phonebridge

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.app.NotificationCompat

enum class LiveUpdateAvailability(val messageResource: Int) {
    AVAILABLE(R.string.live_updates_available),
    UNSUPPORTED(R.string.live_updates_unsupported),
    NOTIFICATIONS_DISABLED(R.string.live_updates_notifications_disabled),
    CHANNEL_DISABLED(R.string.live_updates_channel_disabled),
    PROMOTION_DISABLED(R.string.live_updates_promotion_disabled),
}

/** Keep the existing connection channel so an upgrade preserves the user's channel settings. */
object BridgeNotificationChannels {
    const val CONNECTION = "bridge"
    const val TOOL_CALLS = "bridge_tools"
    const val CONNECTION_ID = 1
    const val TOOL_CALL_ID = 2

    fun ensure(context: Context) {
        context.getSystemService(NotificationManager::class.java).createNotificationChannels(listOf(
            NotificationChannel(CONNECTION, context.getString(R.string.notification_channel), NotificationManager.IMPORTANCE_LOW).apply {
                description = context.getString(R.string.connection_channel_description)
                setShowBadge(false)
            },
            NotificationChannel(TOOL_CALLS, context.getString(R.string.tool_call_channel), NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = context.getString(R.string.tool_call_channel_description)
                setSound(null, null); enableVibration(false); setShowBadge(false)
            },
        ))
    }

    fun liveUpdateAvailability(context: Context): LiveUpdateAvailability {
        if (Build.VERSION.SDK_INT < 36) return LiveUpdateAvailability.UNSUPPORTED
        val manager = context.getSystemService(NotificationManager::class.java)
        if (context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED ||
            !manager.areNotificationsEnabled()) return LiveUpdateAvailability.NOTIFICATIONS_DISABLED
        if ((manager.getNotificationChannel(TOOL_CALLS)?.importance ?: NotificationManager.IMPORTANCE_DEFAULT) <= NotificationManager.IMPORTANCE_MIN)
            return LiveUpdateAvailability.CHANNEL_DISABLED
        if (!manager.canPostPromotedNotifications()) return LiveUpdateAvailability.PROMOTION_DISABLED
        return LiveUpdateAvailability.AVAILABLE
    }
}

private const val READ_TIME_MS = 5000L
private const val UPDATE_INTERVAL_MS = 600L
private val followUpChecks = setOf("phone_ui", "phone_screenshot", "phone_status")

/** Accepted calls include calls waiting for the execution mutex; completing one must not hide another. */
internal class ToolCallStatus(private val now: () -> Long = System::currentTimeMillis) {
    private val calls = linkedMapOf<String, String>()
    private val runningIds = linkedSetOf<String>()
    private val recent = ArrayDeque<CallSummary>()
    private var highlightUntil = 0L
    private var dismissAt: Long? = null
    val remainingMs: Long? get() = dismissAt?.let { (it - now()).coerceAtLeast(0L) }
    val count: Int get() = calls.size
    val currentTool: String? get() = runningIds.firstOrNull()?.let(calls::get) ?: calls.values.firstOrNull()
    val visible: List<CallSummary> get() {
        val running = if (runningIds.isEmpty()) listOfNotNull(currentTool?.let { CallSummary(it) })
            else runningIds.take(3).map { CallSummary(calls.getValue(it)) }
        return running + recent
    }

    // 点击后的快速读屏或截图不能抢走胶囊，正在执行的调用和失败信息仍优先。
    val precedingAction: CallSummary? get() {
        if (count > 0 || now() >= highlightUntil || recent.firstOrNull()?.tool !in followUpChecks) return null
        return recent.firstOrNull { it.tool in BridgeTools.operations }
    }

    fun begin(id: String, tool: String, running: Boolean = false) {
        // 休眠时主线程的回调可能晚于系统通知过期，不能带出上一轮的摘要。
        if (remainingMs == 0L) clear()
        dismissAt = null
        calls[id] = tool
        if (running) runningIds.add(id)
    }

    fun finish(id: String, outcome: CallOutcome = CallOutcome.FINISHED, summary: CallSummary? = null): Boolean {
        // 批次内并行读取可能乱序完成。实际执行过的步骤都要记录，排队取消的请求除外。
        val record = runningIds.remove(id) || (runningIds.isEmpty() && calls.keys.firstOrNull() == id)
        val tool = calls.remove(id) ?: return false
        if (calls.isEmpty()) dismissAt = now() + READ_TIME_MS
        if (record) {
            val item = (summary ?: CallSummary(tool)).copy(outcome = outcome)
            if (outcome != CallOutcome.FINISHED || tool !in followUpChecks) {
                highlightUntil = if (outcome == CallOutcome.FINISHED && tool in BridgeTools.operations) now() + READ_TIME_MS else 0L
            }
            // 连续读屏只占一行，避免把刚才的点击挤出摘要。
            if (item != recent.firstOrNull() || tool in BridgeTools.operations) {
                recent.addFirst(item)
                if (recent.size > 3) recent.removeLast()
            }
        }
        return true
    }

    fun clear() { calls.clear(); runningIds.clear(); recent.clear(); highlightUntil = 0L; dismissAt = null }
}

/** 与 BridgeService 一样在主线程更新。只延迟通知，不阻塞工具执行或返回结果。 */
class ToolCallNotifications(private val context: Context, private val prefs: BridgePrefs) {
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val calls = ToolCallStatus(SystemClock::elapsedRealtime)
    private val handler = Handler(Looper.getMainLooper())
    private val render = Runnable { refresh() }
    private var nextUpdate = 0L
    private var postedWithTimeout = false

    fun begin(id: String, tool: String, running: Boolean = false) {
        calls.begin(id, tool, running)
        scheduleUpdate()
    }

    fun finish(id: String) = finish(id, CallOutcome.FINISHED, null)

    internal fun finish(id: String, outcome: CallOutcome, summary: CallSummary?) {
        if (calls.finish(id, outcome, summary)) scheduleUpdate()
    }

    private fun scheduleUpdate() {
        handler.removeCallbacks(render)
        val wait = nextUpdate - SystemClock.elapsedRealtime()
        if (wait <= 0) refresh()
        else handler.postDelayed(render, wait)
    }

    fun clear() {
        handler.removeCallbacks(render)
        nextUpdate = 0L
        calls.clear()
        manager.cancel(BridgeNotificationChannels.TOOL_CALL_ID)
        postedWithTimeout = false
    }

    fun refresh() {
        handler.removeCallbacks(render)
        val remaining = calls.remainingMs
        if (remaining == 0L) return clear()
        val items = calls.visible
        val current = items.firstOrNull() ?: return
        nextUpdate = SystemClock.elapsedRealtime() + UPDATE_INTERVAL_MS
        val headline = calls.precedingAction ?: current
        val status = if (headline == current) context.getString(current.outcome.text, current.tool)
            else context.getString(R.string.call_follow_up, headline.tool, context.getString(current.action))
        val open = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        fun pause(action: String, code: Int) = PendingIntent.getService(context, code,
            Intent(context, BridgeService::class.java).setAction(action), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val builder = NotificationCompat.Builder(context, BridgeNotificationChannels.TOOL_CALLS)
            .setSmallIcon(R.drawable.ic_bridge).setContentTitle(headline.title(context))
            .setContentText(status)
            .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true).setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS).setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .addAction(0, context.getString(R.string.pause_operations), pause("pause_operations", 1))
            .addAction(0, context.getString(R.string.pause_all_action), pause("pause_all", 2))
        if (remaining == null) {
            builder.setSubText(context.resources.getQuantityString(R.plurals.tool_call_count, calls.count, calls.count))
        } else {
            handler.postDelayed(render, remaining)
            builder.setTimeoutAfter(remaining)
        }
        if (items.size > 1) {
            val details = items.joinToString("\n") { "${it.title(context)} · ${context.getString(it.outcome.text, it.tool)}" }
            builder.setStyle(NotificationCompat.BigTextStyle().bigText(details))
        }
        if (prefs.liveUpdatesEnabled && BridgeNotificationChannels.liveUpdateAvailability(context) == LiveUpdateAvailability.AVAILABLE) {
            builder.setRequestPromotedOngoing(true).setShortCriticalText(headline.chip(context))
        }
        // Notification permission can be revoked while a call is running; this must not fail that call.
        try {
            // Android 15 及更早版本更新同一 ID 时可能保留旧定时器，切回执行中时先撤掉已发布的摘要。
            if (Build.VERSION.SDK_INT < 36 && postedWithTimeout && remaining == null) {
                manager.cancel(BridgeNotificationChannels.TOOL_CALL_ID)
            }
            manager.notify(BridgeNotificationChannels.TOOL_CALL_ID, builder.build())
            postedWithTimeout = remaining != null
        } catch (_: SecurityException) { android.util.Log.w("ToolCallNotifications", "Notification permission unavailable") }
    }
}
