package io.github.hsd221.phonebridge

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.IBinder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.math.min
import kotlin.random.Random

class BridgeService : Service() {
    companion object {
        @Volatile var connected = false; private set
        @Volatile var linkStatusResource = R.string.foreground_not_started; private set
        val linkStatus: String get() = I18n.get(linkStatusResource)
        fun linkStatus(context: Context) = context.getString(linkStatusResource)
        @Volatile var activityVisible = false
        fun start(context: Context, action: String? = null) {
            try { context.startForegroundService(Intent(context, BridgeService::class.java).setAction(action)) }
            catch (_: Exception) { linkStatusResource = R.string.background_start_blocked }
        }
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var prefs: BridgePrefs
    private lateinit var tools: PhoneTools
    private lateinit var callNotifications: ToolCallNotifications
    private var loop: Job? = null
    private var socket: WebSocket? = null
    private var gate: RequestGate? = null
    private var gateDeviceId: String? = null
    private val epoch = AtomicLong(0)
    private val jobs = mutableMapOf<String, Job>()
    private val mutex = Mutex()
    private var transfer: FileExchange? = null
    private var defaultNetwork: Network? = null
    var locationForeground = false; private set
    private val changes = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == BridgePrefs.LIVE_UPDATES_ENABLED) {
            callNotifications.refresh()
            return@OnSharedPreferenceChangeListener
        }
        epoch.incrementAndGet()
        cancelRequests(getString(R.string.authorization_changed))
        PhoneAccessibilityService.instance?.invalidate()
        if (key == "identity") {
            PhoneAccessibilityService.instance?.deniedApps?.clear()
            socket?.cancel()
        }
        updateNotification()
    }
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { scope.launch {
            if (defaultNetwork != null && defaultNetwork != network) {
                BridgeNetwork.client.connectionPool.evictAll()
                socket?.cancel()
            }
            defaultNetwork = network
        } }
        override fun onLost(network: Network) { scope.launch {
            if (defaultNetwork == network) {
                defaultNetwork = null
                BridgeNetwork.client.connectionPool.evictAll()
                socket?.cancel()
            }
        } }
    }
    override fun onCreate() {
        super.onCreate()
        prefs = BridgePrefs(this); tools = PhoneTools(this, prefs)
        BridgeNotificationChannels.ensure(this)
        callNotifications = ToolCallNotifications(this, prefs).also { it.clear() }
        prefs.preferences.registerOnSharedPreferenceChangeListener(changes)
        getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(networkCallback)
    }
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            "pause_all" -> prefs.setFlag("pausedAll", true)
            "pause_operations" -> prefs.setFlag("pausedOperations", true)
            "reconnect" -> socket?.cancel()
        }
        val locationAllowed = checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val backgroundLocation = checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED
        var types = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING else 0
        locationForeground = locationAllowed && (activityVisible || backgroundLocation)
        if (locationForeground) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        try { startForeground(1, notification(), types) }
        catch (_: SecurityException) {
            locationForeground = false
            startForeground(1, notification(), if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING else 0)
        }
        if (prefs.identity == null && prefs.pendingRevocation == null) { stopSelf(); return START_NOT_STICKY }
        callNotifications.refresh()
        if (loop?.isActive != true) loop = scope.launch { connectionLoop() }
        return START_STICKY
    }
    private suspend fun connectionLoop() {
        var attempt = 0
        while (scope.isActive) {
            prefs.pendingRevocation?.let { pending -> if (BridgeNetwork.revoke(pending)) prefs.pendingRevocation = null }
            val identity = prefs.identity
            if (identity == null) {
                connected = false
                if (prefs.pendingRevocation == null) { linkStatusResource = R.string.unpaired; stopSelf(); return }
                linkStatusResource = R.string.unpaired_locally; updateNotification(); delay(10000); continue
            }
            if (gateDeviceId != identity.deviceId) { gate = RequestGate(identity.deviceId); gateDeviceId = identity.deviceId }
            linkStatusResource = R.string.connecting; updateNotification()
            try { runSession(identity); attempt = if (connected) 0 else attempt + 1 }
            catch (_: Exception) { attempt++ }
            finally {
                connected = false; epoch.incrementAndGet(); cancelRequests(getString(R.string.connection_interrupted))
                (application as BridgeApplication).shizukuConnection.close()
                PhoneAccessibilityService.instance?.invalidate()
            }
            if (prefs.identity == null) continue
            linkStatusResource = R.string.reconnecting; updateNotification()
            delay(min(30000L, 1000L shl attempt.coerceIn(0, 5)) + Random.nextLong(500))
        }
    }
    private suspend fun runSession(identity: PhoneIdentity) = suspendCancellableCoroutine { continuation ->
        val url = identity.url.replaceFirst("https:", "wss:").replaceFirst("http:", "ws:") + "/device"
        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { scope.launch {
                if (!continuation.isActive || prefs.identity != identity) { webSocket.cancel(); return@launch }
                linkStatusResource = R.string.verifying_connection; updateNotification()
                webSocket.send(JSONObject().put("type", "hello").put("protocol", 1).put("deviceId", identity.deviceId).toString())
            } }
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) { scope.launch {
                if (!continuation.isActive || webSocket !== socket) return@launch
                if (bytes.size !in 40..FileExchange.MAX_FRAME) { webSocket.close(1008, "Invalid file frame"); return@launch }
                transfer?.receive(bytes)
            } }
            override fun onMessage(webSocket: WebSocket, text: String) { scope.launch {
                if (!continuation.isActive || webSocket !== socket) return@launch
                if (text.length > 65536) { webSocket.close(1008, "Request too large"); return@launch }
                try {
                    val message = JSONObject(text)
                    when (message.getString("type")) {
                        "ready" -> {
                            if (message.getInt("protocol") != 1 || message.getString("deviceId") != identity.deviceId) {
                                webSocket.close(1008, "Identity mismatch"); return@launch
                            }
                            connected = true; linkStatusResource = R.string.connected; updateNotification()
                        }
                        "request" -> accept(message, webSocket, identity)
                        "cancel" -> jobs[message.getString("id")]?.cancel(CancellationException(getString(R.string.bridge_cancelled)))
                        else -> webSocket.close(1008, "Unknown message")
                    }
                } catch (_: Exception) { webSocket.close(1008, "Invalid request") }
            } }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { scope.launch {
                if (code == 4001 && reason == "REVOKED" && prefs.identity == identity) prefs.identity = null
                if (continuation.isActive) continuation.resume(Unit)
            } }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { scope.launch {
                if (response?.code == 401 && prefs.identity == identity) { prefs.identity = null; linkStatusResource = R.string.connection_identity_invalid }
                if (continuation.isActive) continuation.resume(Unit)
            } }
        }
        val current = BridgeNetwork.client.newWebSocket(Request.Builder().url(url).header("Authorization", "Bearer ${identity.token}").build(), listener)
        socket = current
        continuation.invokeOnCancellation { current.cancel() }
    }
    private fun accept(message: JSONObject, webSocket: WebSocket, identity: PhoneIdentity) {
        val id = message.optString("id")
        val tool = message.optString("tool")
        val args = message.getJSONObject("args")
        val acceptErrorReason = message.opt("acceptErrorReason") == true
        val batch: ToolBatch?
        try {
            gate!!.accept(id, message.getString("deviceId"), message.getInt("protocol"), message.getLong("issuedAt"), message.getLong("expiresAt"))
            if (jobs.size >= 8) throw ToolFailure("BUSY", getString(R.string.request_queue_full))
            batch = if (tool == "phone_batch") ToolBatch.parse(args) else null
            if (batch == null) prefs.policy().requireTool(tool) else batch.authorize(prefs.policy(), packageName)
        } catch (failure: ToolFailure) {
            sendResult(webSocket, identity, id, failure.toResult(acceptErrorReason))
            return
        }
        val acceptedEpoch = epoch.get()
        val deadline = message.getLong("expiresAt")
        var operationStarted = false
        val target = CallTarget()
        var outcome = CallOutcome.CANCELLED
        var summary: CallSummary? = null
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val ensure: () -> Unit = {
                coroutineContext.ensureActive()
                if (epoch.get() != acceptedEpoch || socket !== webSocket || !connected) throw ToolFailure("CANCELLED", getString(R.string.connection_or_auth_changed))
                if (System.currentTimeMillis() >= deadline) throw ToolFailure("EXPIRED", getString(R.string.request_expired))
                if (batch == null) prefs.policy().requireTool(tool)
            }
            val result = try {
                withTimeout((deadline - System.currentTimeMillis()).coerceAtLeast(1)) {
                    mutex.withLock {
                        ensure()
                        if (batch != null) {
                            batch.authorize(prefs.policy(), packageName)
                            batch.checkDeadline(deadline - System.currentTimeMillis())
                            executeBatch(id, batch, ensure, acceptErrorReason) { operationStarted = true }
                        } else {
                            operationStarted = tool in BridgeTools.operations
                            val data = if (tool == "phone_file_transfer") {
                                validateToolArguments(tool, args)
                                val exchange = FileExchange(id, webSocket::send, args.getLong("maxBytes"), ensure)
                                transfer = exchange
                                try {
                                    withContext(Dispatchers.IO) {
                                        PhoneFiles(contentResolver, prefs, ensure).transfer(args, exchange)
                                    }
                                } finally { transfer = null }
                            } else tools.execute(tool, args, target, ensure)
                            JSONObject().put("ok", true).put("data", data)
                        }
                    }
                }
            } catch (failure: ToolFailure) {
                failure.toResult(acceptErrorReason, failure.outcomeUnknown || (batch != null && operationStarted))
            } catch (_: kotlinx.coroutines.TimeoutCancellationException) { toolError("TIMEOUT", getString(R.string.request_timed_out), operationStarted) }
            catch (_: CancellationException) { toolError("CANCELLED", getString(R.string.request_cancelled), operationStarted) }
            catch (_: SecurityException) { toolError("PERMISSION_REQUIRED", getString(R.string.android_permission_denied), operationStarted) }
            catch (_: Exception) { toolError("EXECUTION_FAILED", getString(R.string.tool_execution_failed), operationStarted) }
            outcome = CallOutcome.fromResult(result)
            sendResult(webSocket, identity, id, result)
            if (batch == null && outcome == CallOutcome.FINISHED) summary = callSummary(target, tool, args)
        }
        jobs[id] = job
        job.invokeOnCompletion { jobs.remove(id); if (batch == null) callNotifications.finish(id, outcome, summary) }
        if (batch == null) callNotifications.begin(id, tool)
        job.start()
    }

    private suspend fun executeBatch(id: String, batch: ToolBatch, ensure: () -> Unit, acceptErrorReason: Boolean, onOperation: () -> Unit): JSONObject {
        val targets = List(batch.steps.size) { CallTarget() }
        fun finish(index: Int, result: JSONObject?) {
            val step = batch.steps[index]
            val outcome = result?.let(CallOutcome::fromResult) ?: if (step.operation) CallOutcome.UNKNOWN else CallOutcome.CANCELLED
            val summary = if (outcome == CallOutcome.FINISHED) callSummary(targets[index], step.tool, step.args) else null
            callNotifications.finish("$id:$index", outcome, summary)
        }
        return batch.execute(ensure, ::finish, acceptErrorReason) { index, step ->
            val check = { ensure(); step.authorize(prefs.policy(), packageName) }
            check()
            callNotifications.begin("$id:$index", step.tool, running = true)
            val guarded = step.waitFor?.let { requireAccessibility(this).awaitCondition(it, check) }
            guarded?.invoke()
            if (step.operation) onOperation()
            // 多段手势首次派发后会主动使快照失效，后续段沿用手势自己的窗口与授权检查。
            val dispatchCheck = if (step.operation && step.tool != "phone_gesture") guarded ?: check else check
            tools.execute(step.tool, step.args, targets[index], dispatchCheck)
        }
    }

    private fun callSummary(target: CallTarget, tool: String, args: JSONObject): CallSummary? = try {
        target.summary(this, tool, args)
    } catch (error: RuntimeException) {
        android.util.Log.w("BridgeService", "Tool notification detail unavailable: ${error.javaClass.simpleName}")
        null
    }
    private fun sendResult(webSocket: WebSocket, identity: PhoneIdentity, id: String, result: JSONObject) {
        if (webSocket === socket && connected && prefs.identity == identity) webSocket.send(JSONObject().put("type", "result").put("id", id).put("deviceId", identity.deviceId).put("result", result).toString())
    }
    private fun cancelRequests(reason: String) {
        callNotifications.clear()
        jobs.values.toList().forEach { it.cancel(CancellationException(reason)) }
    }
    private fun notification(): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        fun pause(action: String, code: Int) = PendingIntent.getService(this, code, Intent(this, BridgeService::class.java).setAction(action), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val policy = prefs.policy()
        val state = when { policy.pausedAll -> getString(R.string.pause_all_status); policy.pausedOperations -> getString(R.string.paused_operations_status, getString(linkStatusResource)); else -> getString(linkStatusResource) }
        return Notification.Builder(this, BridgeNotificationChannels.CONNECTION).setSmallIcon(R.drawable.ic_bridge).setContentTitle(getString(R.string.app_name)).setContentText(state)
            .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true).setCategory(Notification.CATEGORY_SERVICE)
            .addAction(Notification.Action.Builder(null, getString(R.string.pause_operations), pause("pause_operations", 1)).build())
            .addAction(Notification.Action.Builder(null, getString(R.string.pause_all_action), pause("pause_all", 2)).build()).build()
    }
    private fun updateNotification() { getSystemService(NotificationManager::class.java).notify(1, notification()) }
    override fun onDestroy() {
        connected = false; linkStatusResource = R.string.service_stopped
        (application as BridgeApplication).shizukuConnection.close()
        callNotifications.clear()
        prefs.preferences.unregisterOnSharedPreferenceChangeListener(changes)
        getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(networkCallback)
        socket?.cancel(); scope.cancel(); super.onDestroy()
    }
}
