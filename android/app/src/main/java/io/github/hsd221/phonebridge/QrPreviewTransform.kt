package io.github.hsd221.phonebridge

import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

/**
 * TextureView transform for the QR scanner preview, as row-major Matrix values.
 *
 * The camera HAL already delivers SurfaceTexture preview frames upright for the
 * sensor orientation (front cameras mirrored), stretched to fill the view. The
 * app must only undo that stretch, rotate by the negative display rotation so
 * the preview stays upright when the device rotates, and scale isotropically
 * to center-crop. Rotating by the sensor orientation again double-rotates the
 * preview and, combined with un-stretching by raw buffer dimensions instead of
 * upright dimensions, distorts it anisotropically.
 */
internal object QrPreviewTransform {
    fun values(
        viewWidth: Int,
        viewHeight: Int,
        previewWidth: Int,
        previewHeight: Int,
        sensorOrientation: Int,
        displayRotationDegrees: Int,
    ): FloatArray {
        // Upright preview dimensions in the device's natural orientation.
        val swapped = sensorOrientation % 180 != 0
        val uprightWidth = if (swapped) previewHeight else previewWidth
        val uprightHeight = if (swapped) previewWidth else previewHeight
        // Displayed dimensions after compensating for the display rotation.
        val rotated = displayRotationDegrees % 180 != 0
        val displayedWidth = if (rotated) uprightHeight else uprightWidth
        val displayedHeight = if (rotated) uprightWidth else uprightHeight
        val scale = max(
            viewWidth.toFloat() / displayedWidth,
            viewHeight.toFloat() / displayedHeight,
        )
        val radians = Math.toRadians(displayRotationDegrees.toDouble())
        val cos = cos(radians).toFloat()
        val sin = sin(radians).toFloat()
        // Linear part: scale * R(-displayRotation) * diag(upright/view), which
        // maps the stretched upright preview to an isotropic center-crop.
        val a = uprightWidth.toFloat() / viewWidth
        val b = uprightHeight.toFloat() / viewHeight
        val l00 = scale * a * cos
        val l01 = scale * b * sin
        val l10 = -scale * a * sin
        val l11 = scale * b * cos
        // The view center maps to itself.
        val centerX = viewWidth / 2f
        val centerY = viewHeight / 2f
        return floatArrayOf(
            l00, l01, centerX - (l00 * centerX + l01 * centerY),
            l10, l11, centerY - (l10 * centerX + l11 * centerY),
            0f, 0f, 1f,
        )
    }
}
