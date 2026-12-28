package io.github.hsd221.phonebridge

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.util.Base64
import kotlinx.coroutines.delay
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlin.math.roundToInt

internal data class Thumbnail(val bytes: ByteArray, val width: Int, val height: Int)

private fun scaledSize(width: Int, height: Int, longest: Int): Pair<Int, Int> {
    val scale = minOf(1.0, longest.toDouble() / maxOf(width, height))
    return (width * scale).roundToInt().coerceAtLeast(1) to (height * scale).roundToInt().coerceAtLeast(1)
}

// 在解码前限定输出尺寸，避免先把原始大图全部展开到内存。
internal fun imageThumbnail(resolver: ContentResolver, uri: Uri, args: JSONObject, maxBytes: Long, ensure: () -> Unit): Thumbnail {
    ensure()
    val bitmap = try {
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver, uri)) { decoder, info, _ ->
            ensure()
            val (width, height) = scaledSize(info.size.width, info.size.height, args.optInt("thumbnailMaxDimension", 1024))
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.setTargetSize(width, height)
        }
    } catch (_: IOException) {
        throw ToolFailure("THUMBNAIL_UNAVAILABLE", text(R.string.err_thumbnail))
    }
    try { return compressThumbnail(bitmap, args, maxBytes, ensure) }
    finally { bitmap.recycle() }
}

internal fun compressThumbnail(source: Bitmap, args: JSONObject, maxBytes: Long, ensure: () -> Unit): Thumbnail {
    var longest = args.optInt("thumbnailMaxDimension", 1024)
    while (true) {
        ensure()
        val (width, height) = scaledSize(source.width, source.height, longest)
        val scaled = Bitmap.createScaledBitmap(source, width, height, true)
        try {
            val output = ByteArrayOutputStream()
            for (quality in intArrayOf(85, 60, 40)) {
                ensure()
                output.reset()
                if (!scaled.compress(Bitmap.CompressFormat.JPEG, quality, output)) {
                    throw ToolFailure("THUMBNAIL_UNAVAILABLE", text(R.string.err_thumbnail))
                }
                ensure()
                if (output.size() in 1L..maxBytes) return Thumbnail(output.toByteArray(), width, height)
            }
        } finally { if (scaled !== source) scaled.recycle() }
        longest = maxOf(width, height) / 2
        if (longest == 0) throw ToolFailure("THUMBNAIL_UNAVAILABLE", text(R.string.err_thumbnail))
    }
}

internal data class ScreenshotWindow(
    val packageName: String, val windowId: Int, val epoch: Long, val owners: Map<Int, String> = emptyMap(),
) {
    fun sameWindow(other: ScreenshotWindow) =
        packageName == other.packageName && windowId == other.windowId && owners == other.owners
}

/** 每次 window() 都要核验请求、设备和所有可见窗口。只重拍同一窗口内发生变化的截图。 */
internal suspend fun <T> captureScreenshot(
    retryOnUiChange: Boolean,
    window: () -> ScreenshotWindow,
    onApp: (String) -> Unit = {},
    pause: suspend () -> Unit = { delay(600) },
    capture: suspend (verify: () -> Unit) -> T,
): T {
    var start = window()
    onApp(start.packageName)
    var retried = false
    while (true) {
        var transient = false
        fun verify() {
            val current = window()
            if (start == current) return
            transient = start.sameWindow(current)
            throw ToolFailure("UI_CHANGED", text(R.string.err_screenshot_window_changed))
        }
        try {
            val result = capture(::verify)
            verify()
            return result
        } catch (failure: ToolFailure) {
            if (!retryOnUiChange || retried || !transient || failure.code != "UI_CHANGED") throw failure
            retried = true
            // 给系统截图限频留出间隔，期间仍受原请求的取消和超时约束。
            pause()
            val next = window()
            if (!start.sameWindow(next)) throw failure
            start = next
        }
    }
}

internal fun encodeScreenshot(source: Bitmap, args: JSONObject, ensure: () -> Unit): JSONObject {
    ensure()
    val maxBytes = args.optInt("maxBytes", 6 * 1024 * 1024)
    val (width, height) = scaledSize(source.width, source.height, args.optInt("maxDimension", 1080))
    val scaled = Bitmap.createScaledBitmap(source, width, height, true)
    try {
        val output = ByteArrayOutputStream()
        if (!scaled.compress(Bitmap.CompressFormat.PNG, 100, output)) {
            throw ToolFailure("SCREENSHOT_UNAVAILABLE", text(R.string.err_screenshot_conversion_failed))
        }
        val preview = if (output.size() <= maxBytes) null else {
            if (args.optString("onOversize") != "thumbnail") throw ToolFailure("SCREENSHOT_TOO_LARGE", text(R.string.err_screenshot_too_large))
            compressThumbnail(scaled, args, maxBytes.toLong(), ensure)
        }
        val actualWidth = preview?.width ?: width
        val actualHeight = preview?.height ?: height
        val bytes = preview?.bytes ?: output.toByteArray()
        ensure()
        return JSONObject().put("mimeType", if (preview == null) "image/png" else "image/jpeg")
            .put("width", actualWidth).put("height", actualHeight).put("sizeBytes", bytes.size).put("thumbnail", preview != null)
            .put("displayWidth", source.width).put("displayHeight", source.height)
            .put("scaleX", actualWidth.toDouble() / source.width).put("scaleY", actualHeight.toDouble() / source.height)
            .put("capturedAt", System.currentTimeMillis()).put("base64", Base64.encodeToString(bytes, Base64.NO_WRAP))
    } finally { if (scaled !== source) scaled.recycle() }
}
