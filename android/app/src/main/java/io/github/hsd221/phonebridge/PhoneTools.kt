package io.github.hsd221.phonebridge

import android.Manifest
import android.app.KeyguardManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentUris
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.BatteryManager
import android.os.CancellationSignal
import android.os.SystemClock
import android.provider.MediaStore
import android.net.Uri
import android.util.Base64
import android.view.WindowManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
import org.json.JSONObject
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class PhoneTools(private val service: BridgeService, private val prefs: BridgePrefs) {
    private fun accessibility() = requireAccessibility(service)
    private fun granted(permission: String) = service.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    private val shizuku = ShizukuSupport(service)
    suspend fun execute(tool: String, args: JSONObject, ensure: () -> Unit): JSONObject =
        execute(tool, args, CallTarget(), ensure)

    internal suspend fun execute(tool: String, args: JSONObject, target: CallTarget, ensure: () -> Unit): JSONObject {
        validateToolArguments(tool, args)
        ensure(); prefs.policy().requireTool(tool)
        val data = when (tool) {
            "phone_status" -> status(args.optBoolean("compact"))
            "phone_device_info" -> deviceInfo()
            "phone_apps" -> withContext(Dispatchers.IO) { apps(args) }.also { ensure() }
            "phone_notifications" -> notifications(args.optInt("maxItems", 50), args.optBoolean("compact"))
            "phone_clipboard" -> clipboard(ensure)
            "phone_set_clipboard" -> setClipboard(args.getString("text"), ensure)
            "phone_media" -> withContext(Dispatchers.IO) {
                media(args.optString("kind", "all"), args.optInt("limit", 50), args.optBoolean("compact"))
            }.also { ensure() }
            "phone_media_read" -> readMedia(args, ensure)
            "phone_file_list" -> withContext(Dispatchers.IO) { PhoneFiles(service.contentResolver, prefs, ensure).list(args) }.also { ensure() }
            "phone_location" -> withTimeout(args.optLong("timeoutMs", 15000)) { location(ensure) }
            "phone_open_app" -> openApp(args.getString("packageName"), ensure)
            else -> accessibilityCall(tool, args, target, ensure)
        }
        if (args.has("packageName")) target.app = args.getString("packageName")
        return data
    }

    private suspend fun accessibilityCall(tool: String, args: JSONObject, target: CallTarget, ensureRequest: () -> Unit): JSONObject {
        suspend fun dispatch(ensure: () -> Unit) = when (tool) {
            "phone_unlock" -> LocalUnlocker(service, prefs).unlock(ensure)
            "phone_lock" -> accessibility().lock(ensure)
            "phone_ui" -> accessibility().queryUi(UiQuery(args), ensure).also { ensure(); target.app = it.optString("packageName") }
            "phone_screenshot" -> accessibility().screenshot(args, ensure) { target.app = it }
            "phone_tap" -> tap(args, ensure, target)
            "phone_swipe" -> swipe(args, ensure)
            "phone_gesture" -> accessibility().trace(args.getString("packageName"), TouchGesture.parse(args), ensure)
            "phone_input" -> input(args, ensure, target)
            "phone_back" -> back(args, ensure)
            "phone_key" -> key(args, ensure, target)
            else -> throw ToolFailure("UNKNOWN_TOOL", text(R.string.err_unknown_tool))
        }
        // 无障碍未连接时仍允许原有的独立 Shizuku 路径。已绑定时，解绑也必须阻止后续派发和回退。
        val session = PhoneAccessibilityService.instance?.session ?: return dispatch(ensureRequest)
        return session.guard(tool in BridgeTools.operations) {
            val callContext = currentCoroutineContext()
            dispatch { callContext.ensureActive(); ensureRequest() }
        }
    }
    fun status(compact: Boolean = false): JSONObject {
        val policy = prefs.policy()
        val status = JSONObject().put("connected", BridgeService.connected)
            .put("pausedAll", policy.pausedAll).put("pausedOperations", policy.pausedOperations)
            .put("screen", LocalUnlocker.screenState(service))
        if (compact) return status
        val apps = JSONObject()
        policy.apps.filterKeys { it != service.packageName }.forEach { (name, access) -> apps.put(name, JSONObject().put("read", access.read).put("operate", access.operate)) }
        val shizukuStatus = shizuku.status()
        val accessibility = AccessibilityStatus.read(service)
        return status.put("deviceId", prefs.deviceId)
            .put("appVersion", BuildConfig.VERSION_NAME).put("appVersionCode", BuildConfig.VERSION_CODE)
            .put("androidApi", Build.VERSION.SDK_INT)
            .put("tools", JSONObject(BridgeTools.all.associateWith { it in policy.tools }))
            .put("batch", JSONObject().put("maxSteps", ToolBatch.MAX_STEPS).put("parallelReads", true))
            .put("capabilities", JSONObject(Capability.entries.associate { it.name.lowercase() to (it in policy.capabilities) }))
            .put("accessibility", accessibility.toJson())
            .put("permissions", JSONObject().put("accessibility", accessibility.connected)
                .put("fineLocation", granted(Manifest.permission.ACCESS_FINE_LOCATION)).put("coarseLocation", granted(Manifest.permission.ACCESS_COARSE_LOCATION))
                .put("backgroundLocation", granted(Manifest.permission.ACCESS_BACKGROUND_LOCATION))
                .put("locationForegroundService", service.locationForeground).put("notifications", Build.VERSION.SDK_INT < 33 || granted(Manifest.permission.POST_NOTIFICATIONS))
                .put("notificationAccess", PhoneNotificationService.instance != null)
                .put("mediaImages", mediaPermission("images")).put("mediaVideos", mediaPermission("videos"))
                .put("transferFolder", prefs.transferTree != null)
                .put("adbInput", shizukuStatus.optBoolean("available")))
            .put("appMode", policy.appMode.id).put("apps", apps)
            .put("shizuku", shizukuStatus.put("enabledByUser", prefs.shizukuEnabled))
            .put("unlock", JSONObject().put("enabledByUser", prefs.unlockEnabled)
                .put("credentialConfigured", LocalUnlockStore(service).configured)
                .put("retryBlocked", LocalUnlockStore(service).retryBlocked)
                .put("lastAttempt", UnlockDiagnostics.snapshot() ?: JSONObject.NULL))
    }

    private fun deviceInfo(): JSONObject {
        val battery = service.getSystemService(BatteryManager::class.java)
        val batteryIntent = service.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).takeIf { it >= 0 }
        val status = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
        val display = service.getSystemService(WindowManager::class.java).currentWindowMetrics.bounds
        val configuration = service.resources.configuration
        return JSONObject().put("manufacturer", Build.MANUFACTURER).put("brand", Build.BRAND)
            .put("model", Build.MODEL).put("device", Build.DEVICE).put("product", Build.PRODUCT)
            .put("androidRelease", Build.VERSION.RELEASE).put("androidApi", Build.VERSION.SDK_INT)
            .put("securityPatch", if (Build.VERSION.SDK_INT >= 23) Build.VERSION.SECURITY_PATCH else JSONObject.NULL)
            .put("batteryPercent", level ?: JSONObject.NULL).put("charging", charging)
            .put("display", JSONObject().put("width", display.width()).put("height", display.height())
                .put("density", service.resources.displayMetrics.density).put("densityDpi", service.resources.displayMetrics.densityDpi))
            .put("locale", configuration.locales[0].toLanguageTag()).put("timeZone", java.util.TimeZone.getDefault().id)
            .put("capturedAt", System.currentTimeMillis())
    }

    @Suppress("DEPRECATION")
    private fun apps(args: JSONObject): JSONObject {
        val pm = service.packageManager
        val installed = pm.getInstalledApplications(0).asSequence().map { app ->
            LaunchableApp(app.packageName, pm.getApplicationLabel(app).toString(), app.enabled,
                (app.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0)
        }
        return appPage(args, installed, { pm.getLaunchIntentForPackage(it) != null }) { name ->
            try { pm.getPackageInfo(name, 0).let { it.versionName to it.longVersionCode } }
            catch (_: PackageManager.NameNotFoundException) { null }
        }
    }

    private fun notifications(maxItems: Int, compact: Boolean): JSONObject {
        val listener = PhoneNotificationService.instance ?: throw ToolFailure("NOTIFICATION_ACCESS_REQUIRED", text(R.string.err_notification_access_required))
        return JSONObject().put("notifications", listener.snapshot(maxItems, prefs.policy(), compact)).put("capturedAt", System.currentTimeMillis())
    }

    private suspend fun clipboard(ensure: () -> Unit): JSONObject {
        val keyguard = service.getSystemService(KeyguardManager::class.java)
        fun checkAccess() {
            ensure()
            if (keyguard.isKeyguardLocked || keyguard.isDeviceLocked) throw ToolFailure("DEVICE_LOCKED", text(R.string.err_device_locked))
        }
        checkAccess()
        if (prefs.shizukuEnabled) {
            val value = try { shizuku.readClipboard(::checkAccess) }
            catch (failure: ToolFailure) { if (failure.code != "SHIZUKU_UNAVAILABLE") throw failure else null }
            catch (_: kotlinx.coroutines.TimeoutCancellationException) { currentCoroutineContext().ensureActive(); null }
            catch (_: android.os.RemoteException) { null }
            checkAccess()
            if (value != null) return value
        }
        return try {
            // Android returns null both for an empty clip and for a denied background read.
            val clip = service.getSystemService(ClipboardManager::class.java).primaryClip
                ?: throw ToolFailure("CLIPBOARD_UNAVAILABLE", text(R.string.err_clipboard_unavailable))
            checkAccess()
            clipboardContent(clip, "android").also { checkAccess() }
        } catch (_: SecurityException) { throw ToolFailure("CLIPBOARD_UNAVAILABLE", text(R.string.err_clipboard_unavailable)) }
    }

    private fun setClipboard(value: String, ensure: () -> Unit): JSONObject {
        ensure()
        try { service.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("phone-bridge", value)) }
        catch (_: SecurityException) { throw ToolFailure("CLIPBOARD_UNAVAILABLE", text(R.string.err_clipboard_unavailable)) }
        return JSONObject().put("accepted", true).put("path", "android")
    }

    private fun media(kind: String, limit: Int, compact: Boolean): JSONObject {
        val kinds = when (kind) { "images" -> listOf("images"); "videos" -> listOf("videos"); else -> listOf("images", "videos") }
        kinds.forEach { if (!mediaPermission(it)) throw ToolFailure("MEDIA_PERMISSION_REQUIRED", text(R.string.err_media_permission_required, it)) }
        val result = mutableListOf<JSONObject>(); val resolver = service.contentResolver
        for (entry in kinds) {
            val collection = if (entry == "images") MediaStore.Images.Media.EXTERNAL_CONTENT_URI else MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            val projection = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.MIME_TYPE,
                MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.DATE_ADDED, MediaStore.MediaColumns.RELATIVE_PATH)
            resolver.query(collection, projection, null, null, "${MediaStore.MediaColumns.DATE_ADDED} DESC")?.use { cursor ->
                val id = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val name = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
                val mime = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)
                val size = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
                val added = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_ADDED)
                val path = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.RELATIVE_PATH)
                var remaining = limit
                while (remaining-- > 0 && cursor.moveToNext()) {
                    val contentUri = ContentUris.withAppendedId(collection, cursor.getLong(id))
                    result.add(JSONObject().put("type", entry).put("uri", contentUri.toString()).put("name", cursor.getString(name))
                        .put("mimeType", cursor.getString(mime)).put("sizeBytes", cursor.getLong(size))
                        .put("dateAdded", cursor.getLong(added) * 1000).put("relativePath", cursor.getString(path) ?: JSONObject.NULL))
                }
            }
        }
        return recentMedia(result, kind, limit, compact)
    }

    private fun mediaPermission(kind: String): Boolean = if (kind == "images") {
        if (Build.VERSION.SDK_INT >= 33) granted(Manifest.permission.READ_MEDIA_IMAGES) else granted(Manifest.permission.READ_EXTERNAL_STORAGE)
    } else {
        if (Build.VERSION.SDK_INT >= 33) granted(Manifest.permission.READ_MEDIA_VIDEO) else granted(Manifest.permission.READ_EXTERNAL_STORAGE)
    }

    private suspend fun readMedia(args: JSONObject, ensure: () -> Unit): JSONObject = withContext(Dispatchers.IO) {
        val uriText = args.getString("uri")
        val maxBytes = args.optInt("maxBytes", 1048576)
        val reference = parseMediaUri(uriText) ?: throw ToolFailure("INVALID_ARGUMENT", text(R.string.err_argument_invalid, "uri"))
        val requestContext = currentCoroutineContext()
        fun checkAccess() {
            requestContext.ensureActive()
            ensure()
            prefs.policy().requireTool("phone_media_read")
            if (!mediaPermission(reference.kind)) throw ToolFailure("MEDIA_PERMISSION_REQUIRED", text(R.string.err_media_permission_required, reference.kind))
        }
        checkAccess()
        val uri = Uri.parse(uriText)
        val resolver = service.contentResolver
        try {
            val projection = arrayOf(MediaStore.MediaColumns.MIME_TYPE, MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.DISPLAY_NAME)
            val metadata = resolver.query(uri, projection, null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) throw ToolFailure("MEDIA_NOT_FOUND", text(R.string.err_media_not_found))
                val mime = cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)) ?: ""
                if (!isMediaMimeType(reference.kind, mime)) throw ToolFailure("MEDIA_TYPE_UNSUPPORTED", text(R.string.err_media_type_unsupported))
                val sizeIndex = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
                val size = if (cursor.isNull(sizeIndex)) null else cursor.getLong(sizeIndex)
                val name = cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME))?.take(200)
                Triple(mime.lowercase(java.util.Locale.ROOT), name, size)
            } ?: throw ToolFailure("MEDIA_UNAVAILABLE", text(R.string.err_media_unavailable))
            checkAccess()
            val (mime, name, size) = metadata
            var thumbnail: Thumbnail? = null
            val bytes = try {
                if (size != null && size > maxBytes) throw ToolFailure("MEDIA_TOO_LARGE", text(R.string.err_media_too_large_known, size, maxBytes))
                resolver.openInputStream(uri)?.use { readMediaBytes(it, maxBytes, ::checkAccess) }
                    ?: throw ToolFailure("MEDIA_UNAVAILABLE", text(R.string.err_media_unavailable))
            } catch (failure: ToolFailure) {
                if (failure.code != "MEDIA_TOO_LARGE" || args.optString("onOversize") != "thumbnail") throw failure
                thumbnail = imageThumbnail(resolver, uri, args, maxBytes.toLong(), ::checkAccess)
                thumbnail.bytes
            }
            val result = JSONObject().put("uri", uriText).put("mimeType", if (thumbnail == null) mime else "image/jpeg")
                .put("name", name ?: JSONObject.NULL).put("sizeBytes", bytes.size)
                .put("base64", Base64.encodeToString(bytes, Base64.NO_WRAP)).put("capturedAt", System.currentTimeMillis())
            thumbnail?.let {
                result.put("thumbnail", true).put("width", it.width).put("height", it.height)
                    .put("originalSizeBytes", size ?: JSONObject.NULL).put("originalMimeType", mime)
            }
            checkAccess()
            result
        } catch (_: SecurityException) {
            throw ToolFailure("MEDIA_PERMISSION_REQUIRED", text(R.string.err_media_permission_required, reference.kind))
        } catch (_: java.io.FileNotFoundException) {
            throw ToolFailure("MEDIA_NOT_FOUND", text(R.string.err_media_not_found))
        } catch (_: java.io.IOException) {
            throw ToolFailure("MEDIA_UNAVAILABLE", text(R.string.err_media_unavailable))
        } catch (_: IllegalArgumentException) {
            throw ToolFailure("MEDIA_UNAVAILABLE", text(R.string.err_media_unavailable))
        }
    }

    private suspend fun tap(args: JSONObject, ensure: () -> Unit, target: CallTarget): JSONObject {
        if (args.has("nodeId") || args.has("target")) return accessibility().tap(args, ensure) { target.node = it }
        val verify = inputCheck("phone_tap", args, ensure)
        val x = args.getInt("x"); val y = args.getInt("y"); val duration = args.optInt("durationMs", 50)
        return shizukuInput(verify) { if (duration == 50) it.tap(x, y) else it.swipe(x, y, x, y, duration) }
            ?: accessibility().tap(args, ensure)
    }

    private suspend fun swipe(args: JSONObject, ensure: () -> Unit): JSONObject {
        val verify = inputCheck("phone_swipe", args, ensure)
        return shizukuInput(verify) { it.swipe(args.getInt("fromX"), args.getInt("fromY"), args.getInt("toX"), args.getInt("toY"), args.optInt("durationMs", 400)) }
            ?: accessibility().swipe(args, ensure)
    }

    private suspend fun input(args: JSONObject, ensure: () -> Unit, target: CallTarget): JSONObject {
        suspend fun inputToNode() = accessibility().input(args, ensure) { target.node = it }
        if (args.has("nodeId") || args.has("target")) return inputToNode()
        val verify = inputCheck("phone_input", args, ensure)
        val textValue = args.getString("text")
        if (textValue.isEmpty() || !textValue.all { it in ' '..'~' }) return inputToNode()
        return shizukuInput(verify) { it.inputText(textValue) } ?: inputToNode()
    }

    private suspend fun back(args: JSONObject, ensure: () -> Unit): JSONObject {
        val verify = inputCheck("phone_back", args, ensure)
        return shizukuInput(verify) { it.back() } ?: accessibility().back(args, ensure)
    }

    private suspend fun key(args: JSONObject, ensure: () -> Unit, target: CallTarget): JSONObject {
        // Global keys must verify the actual foreground and every visible window,
        // including when no expected package was supplied or Shizuku is available.
        val accessibility = accessibility()
        val verify = {
            ensure()
            val root = accessibility.authorizedRoot("phone_key", args.optString("packageName").takeIf { args.has("packageName") })
            target.app = root.packageName.toString()
        }
        verify()
        val key = args.getString("key")
        val result = shizukuInput(verify) { it.key(key) } ?: return accessibility.key(args, ensure)
        return result.put("key", key)
    }

    private suspend fun shizukuInput(ensure: () -> Unit, action: (IAdbTools) -> Int): JSONObject? =
        if (!prefs.shizukuEnabled) null else try {
            shizuku.input(action, ensure)?.also { PhoneAccessibilityService.instance?.invalidate() }
        } catch (failure: ToolFailure) {
            if (failure.outcomeUnknown) PhoneAccessibilityService.instance?.invalidate()
            if (failure.code == "SHIZUKU_UNAVAILABLE" && !failure.outcomeUnknown) null else throw failure
        } catch (_: kotlinx.coroutines.TimeoutCancellationException) {
            // Only a pre-dispatch binding timeout can fall back. An expired or
            // cancelled parent request must never dispatch through another path.
            currentCoroutineContext().ensureActive()
            null
        }

    // 绑定 Shizuku 期间前台可能已切换，真正派发前须重新核验，不能悄悄失去已有的窗口检查。
    private fun inputCheck(tool: String, args: JSONObject, ensure: () -> Unit): () -> Unit {
        val packageName = args.getString("packageName")
        val original = PhoneAccessibilityService.instance
        val verify: () -> Unit = {
            ensure()
            val current = PhoneAccessibilityService.instance
            if (original != null && current !== original) throw AccessibilityState.DISCONNECTED_DURING_OPERATION.failure()
            if (current != null) current.authorizedRoot(tool, packageName)
            else {
                if (packageName == service.packageName) throw ToolFailure("APP_DENIED", text(R.string.err_app_local_only))
                prefs.policy().requireApp(packageName, operation = true)
                if (service.getSystemService(KeyguardManager::class.java).isKeyguardLocked) throw ToolFailure("DEVICE_LOCKED", text(R.string.err_device_locked))
            }
            if (tool == "phone_tap") checkDisplayPoint(args.getInt("x"), args.getInt("y"))
            if (tool == "phone_swipe") {
                checkDisplayPoint(args.getInt("fromX"), args.getInt("fromY"))
                checkDisplayPoint(args.getInt("toX"), args.getInt("toY"))
            }
        }
        verify()
        return verify
    }

    private fun checkDisplayPoint(x: Int, y: Int) {
        val bounds = service.getSystemService(WindowManager::class.java).currentWindowMetrics.bounds
        if (!bounds.contains(x, y)) throw ToolFailure("INVALID_ARGUMENT", text(R.string.err_coordinates_outside_window))
    }
    private suspend fun location(ensure: () -> Unit): JSONObject {
        if (!granted(Manifest.permission.ACCESS_COARSE_LOCATION) && !granted(Manifest.permission.ACCESS_FINE_LOCATION)) throw ToolFailure("PERMISSION_REQUIRED", text(R.string.err_location_permission_required))
        if (!service.locationForeground && !granted(Manifest.permission.ACCESS_BACKGROUND_LOCATION)) throw ToolFailure("BACKGROUND_LOCATION_REQUIRED", text(R.string.err_background_location_required))
        val manager = service.getSystemService(LocationManager::class.java)
        if (!manager.isLocationEnabled) throw ToolFailure("LOCATION_DISABLED", text(R.string.err_location_disabled))
        val candidates = manager.getProviders(true).filter { it in setOf("fused", LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER) }
            .filter { it != LocationManager.GPS_PROVIDER || granted(Manifest.permission.ACCESS_FINE_LOCATION) }
        if (candidates.isEmpty()) throw ToolFailure("LOCATION_UNAVAILABLE", text(R.string.err_location_unavailable))
        val location = suspendCancellableCoroutine<Location> { continuation ->
            val signals = candidates.map { CancellationSignal() }
            var remaining = candidates.size
            continuation.invokeOnCancellation { signals.forEach(CancellationSignal::cancel) }
            for ((index, provider) in candidates.withIndex()) {
                try { manager.getCurrentLocation(provider, signals[index], service.mainExecutor) { value ->
                    if (!continuation.isActive) return@getCurrentLocation
                    if (value != null && SystemClock.elapsedRealtimeNanos() - value.elapsedRealtimeNanos <= 30_000_000_000L) {
                        signals.forEach(CancellationSignal::cancel)
                        continuation.resume(value)
                    } else if (--remaining == 0) continuation.resumeWithException(ToolFailure("LOCATION_UNAVAILABLE", text(R.string.err_location_timeout)))
                } } catch (_: SecurityException) {
                    if (--remaining == 0 && continuation.isActive) {
                        signals.forEach(CancellationSignal::cancel)
                        continuation.resumeWithException(ToolFailure("PERMISSION_REQUIRED", text(R.string.err_location_permission_revoked)))
                    }
                }
            }
        }
        ensure()
        return JSONObject().put("latitude", location.latitude).put("longitude", location.longitude)
            .put("accuracyMeters", location.accuracy).put("timestamp", location.time)
            .put("ageMs", (SystemClock.elapsedRealtimeNanos() - location.elapsedRealtimeNanos) / 1_000_000)
            .put("approximate", !granted(Manifest.permission.ACCESS_FINE_LOCATION))
            .put("mock", if (Build.VERSION.SDK_INT >= 31) location.isMock else @Suppress("DEPRECATION") location.isFromMockProvider)
    }
    private suspend fun openApp(packageName: String, ensure: () -> Unit): JSONObject {
        if (packageName == service.packageName) throw ToolFailure("APP_DENIED", text(R.string.err_bridge_app_local_only))
        fun checkAccess() {
            ensure()
            prefs.policy().requireApp(packageName, operation = true)
            if (service.getSystemService(KeyguardManager::class.java).isKeyguardLocked) throw ToolFailure("DEVICE_LOCKED", text(R.string.err_device_locked))
        }
        checkAccess()
        val launcher = service.packageManager.getLaunchIntentForPackage(packageName) ?: throw ToolFailure("APP_UNAVAILABLE", text(R.string.err_target_app_unavailable))
        if (prefs.shizukuEnabled && shizuku.status().optBoolean("available")) {
            try {
                return shizuku.launch(launcher.component ?: throw ToolFailure("APP_UNAVAILABLE", text(R.string.err_app_entry_invalid)), ::checkAccess)
                    .also { PhoneAccessibilityService.instance?.invalidate() }
            } catch (failure: ToolFailure) {
                if (failure.outcomeUnknown) PhoneAccessibilityService.instance?.invalidate()
                if (failure.code != "SHIZUKU_UNAVAILABLE" || failure.outcomeUnknown) throw failure
            }
        }
        val accessibility = accessibility()
        checkAccess()
        accessibility.startActivity(launcher.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        accessibility.invalidate()
        return JSONObject().put("accepted", true).put("path", "accessibility")
    }
}
