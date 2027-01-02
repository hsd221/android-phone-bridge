package io.github.hsd221.phonebridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sin

/** Pure preview transform math: no Android Matrix, values are row-major. */
class QrPreviewTransformTest {
    private fun map(values: FloatArray, x: Float, y: Float): Pair<Float, Float> =
        (values[0] * x + values[1] * y + values[2]) to
            (values[3] * x + values[4] * y + values[5])

    private fun mapUprightHalPoint(
        values: FloatArray,
        viewWidth: Int,
        viewHeight: Int,
        uprightWidth: Int,
        uprightHeight: Int,
        frontFacing: Boolean,
        ux: Float,
        uy: Float,
    ): Pair<Float, Float> {
        // HAL mirrors front frames horizontally in the device's natural orientation (M_x).
        val halX = if (frontFacing) -ux else ux
        val viewX = viewWidth / 2f + halX * (viewWidth.toFloat() / uprightWidth)
        val viewY = viewHeight / 2f + uy * (viewHeight.toFloat() / uprightHeight)
        return map(values, viewX, viewY)
    }

    private fun assertIsotropicCenterCrop(
        values: FloatArray,
        viewWidth: Int,
        viewHeight: Int,
        previewWidth: Int,
        previewHeight: Int,
        sensorOrientation: Int,
        displayRotationDegrees: Int,
        frontFacing: Boolean = false,
    ): Float {
        val swapped = sensorOrientation % 180 != 0
        val uprightWidth = if (swapped) previewHeight else previewWidth
        val uprightHeight = if (swapped) previewWidth else previewHeight
        val rotated = displayRotationDegrees % 180 != 0
        val displayedWidth = if (rotated) uprightHeight else uprightWidth
        val displayedHeight = if (rotated) uprightWidth else uprightHeight
        val expectedScale = max(
            viewWidth.toFloat() / displayedWidth,
            viewHeight.toFloat() / displayedHeight,
        )
        val centerX = viewWidth / 2f
        val centerY = viewHeight / 2f
        val center = map(values, centerX, centerY)
        assertEquals(centerX, center.first, 0.01f)
        assertEquals(centerY, center.second, 0.01f)

        val step = 100f
        val xPoint = mapUprightHalPoint(values, viewWidth, viewHeight, uprightWidth, uprightHeight, frontFacing, step, 0f)
        val yPoint = mapUprightHalPoint(values, viewWidth, viewHeight, uprightWidth, uprightHeight, frontFacing, 0f, step)
        val xDx = xPoint.first - centerX
        val xDy = xPoint.second - centerY
        val yDx = yPoint.first - centerX
        val yDy = yPoint.second - centerY
        assertEquals(expectedScale * step, hypot(xDx, xDy), 0.01f)
        assertEquals(expectedScale * step, hypot(yDx, yDy), 0.01f)
        assertEquals(0f, xDx * yDx + xDy * yDy, 0.1f)
        assertTrue(displayedWidth * expectedScale >= viewWidth - 0.01f)
        assertTrue(displayedHeight * expectedScale >= viewHeight - 0.01f)
        return expectedScale
    }

    @Test fun portraitBackCameraDoesNotRotate() {
        // realme-style: 1280x960 buffer, sensor 90, portrait view, no display rotation.
        val values = QrPreviewTransform.values(1000, 1600, 1280, 960, 90, 0)
        // Center maps to itself; upright x-axis stays horizontal, y-axis vertical.
        val center = map(values, 500f, 800f)
        assertEquals(500f, center.first, 0.01f)
        assertEquals(800f, center.second, 0.01f)
        assertEquals(0f, values[1], 0.0001f)
        assertEquals(0f, values[3], 0.0001f)
        // Isotropic after undoing the stretch: a square in upright preview
        // pixels (960x1280 stretched onto 1000x1600) stays square on screen.
        val xStep = map(values, 500f + 1000f / 960f * 100f, 800f)
        val yStep = map(values, 500f, 800f + 1600f / 1280f * 100f)
        assertEquals(
            hypot(xStep.first - 500f, xStep.second - 800f),
            hypot(yStep.first - 500f, yStep.second - 800f),
            0.01f,
        )
        // Center-crop covers the view: scale is max(1000/960, 1600/1280) = 1.25.
        assertEquals(125f, xStep.first - 500f, 0.01f)
    }

    @Test fun landscapeRotatesByNegativeDisplayRotation() {
        val values = QrPreviewTransform.values(1600, 1000, 1280, 960, 90, 90)
        // Upright x-axis points up on screen (rotation by -90 degrees).
        val step = map(values, 800f + 100f, 500f)
        assertEquals(800f, step.first, 1f)
        assertEquals(true, step.second < 500f)
        val center = map(values, 800f, 500f)
        assertEquals(800f, center.first, 0.01f)
        assertEquals(500f, center.second, 0.01f)
    }

    @Test fun landscapeBackCameraIsIsotropicCenterCrop() {
        // 1280x960 buffer with sensor 90 -> upright 960x1280; display 90 -> displayed 1280x960.
        // Cover scale for 1600x1000 view is max(1600/1280, 1000/960) = 1.25.
        val values = QrPreviewTransform.values(1600, 1000, 1280, 960, 90, 90)
        val scale = assertIsotropicCenterCrop(values, 1600, 1000, 1280, 960, 90, 90)
        assertEquals(1.25f, scale, 0.0001f)
        val xStep = mapUprightHalPoint(values, 1600, 1000, 960, 1280, false, 100f, 0f)
        val yStep = mapUprightHalPoint(values, 1600, 1000, 960, 1280, false, 0f, 100f)
        assertEquals(800f, xStep.first, 0.01f)
        assertEquals(375f, xStep.second, 0.01f)
        assertEquals(925f, yStep.first, 0.01f)
        assertEquals(500f, yStep.second, 0.01f)
    }

    @Test fun displayRotation270RotatesClockwise90() {
        val values = QrPreviewTransform.values(1600, 1000, 1280, 960, 90, 270)
        val scale = assertIsotropicCenterCrop(values, 1600, 1000, 1280, 960, 90, 270)
        assertEquals(1.25f, scale, 0.0001f)
        // R(-270) = R(+90): upright +x points down, upright +y points left.
        val xStep = mapUprightHalPoint(values, 1600, 1000, 960, 1280, false, 100f, 0f)
        val yStep = mapUprightHalPoint(values, 1600, 1000, 960, 1280, false, 0f, 100f)
        assertEquals(800f, xStep.first, 0.01f)
        assertEquals(625f, xStep.second, 0.01f)
        assertEquals(675f, yStep.first, 0.01f)
        assertEquals(500f, yStep.second, 0.01f)
    }

    @Test fun upsideDownRotates180() {
        val values = QrPreviewTransform.values(1000, 1600, 1280, 960, 90, 180)
        assertEquals(true, values[0] < 0f)
        assertEquals(true, values[4] < 0f)
        assertEquals(0f, values[1], 0.0001f)
        assertEquals(0f, values[3], 0.0001f)
    }

    @Test fun sensorZeroKeepsBufferDimensionsUpright() {
        val values = QrPreviewTransform.values(1600, 1000, 1280, 960, 0, 0)
        assertEquals(0f, values[1], 0.0001f)
        assertEquals(0f, values[3], 0.0001f)
        // Cover scale max(1600/1280, 1000/960) = 1.25; x: 1.25 * 1280/1600 = 1.
        assertEquals(1f, values[0], 0.0001f)
    }

    @Test fun sensor270SwapsUprightDimensions() {
        val values = QrPreviewTransform.values(1000, 1600, 1280, 960, 270, 0)
        val scale = assertIsotropicCenterCrop(values, 1000, 1600, 1280, 960, 270, 0)
        assertEquals(1.25f, scale, 0.0001f)
        assertEquals(0f, values[1], 0.0001f)
        assertEquals(0f, values[3], 0.0001f)
        val xStep = mapUprightHalPoint(values, 1000, 1600, 960, 1280, false, 100f, 0f)
        assertEquals(625f, xStep.first, 0.01f)
        assertEquals(800f, xStep.second, 0.01f)
    }

    @Test fun frontCameraStaysUprightAndMirroredAcrossAllRotations() {
        // User facing the front camera (sensor 270, 1280x960 buffer -> upright 960x1280).
        // (headUx, headUy) and (rightHandUx, rightHandUy) are in the un-mirrored natural frame:
        // upright preview must place head at screen top (0, -125) and right hand at screen right (+125, 0).
        data class Case(
            val rotation: Int,
            val viewWidth: Int,
            val viewHeight: Int,
            val headUx: Float,
            val headUy: Float,
            val rightHandUx: Float,
            val rightHandUy: Float,
        )
        val cases = listOf(
            Case(0, 1000, 1600, 0f, -100f, -100f, 0f),
            Case(90, 1600, 1000, 100f, 0f, 0f, -100f),
            Case(180, 1000, 1600, 0f, 100f, 100f, 0f),
            Case(270, 1600, 1000, -100f, 0f, 0f, 100f),
        )
        for (c in cases) {
            val values = QrPreviewTransform.values(
                c.viewWidth, c.viewHeight, 1280, 960, 270, c.rotation, frontFacing = true,
            )
            val scale = assertIsotropicCenterCrop(
                values, c.viewWidth, c.viewHeight, 1280, 960, 270, c.rotation, frontFacing = true,
            )
            assertEquals(1.25f, scale, 0.0001f)
            val cx = c.viewWidth / 2f
            val cy = c.viewHeight / 2f
            val head = mapUprightHalPoint(values, c.viewWidth, c.viewHeight, 960, 1280, true, c.headUx, c.headUy)
            val rightHand = mapUprightHalPoint(values, c.viewWidth, c.viewHeight, 960, 1280, true, c.rightHandUx, c.rightHandUy)
            assertEquals("rotation=${c.rotation} head.x", cx, head.first, 0.01f)
            assertEquals("rotation=${c.rotation} head.y", cy - 125f, head.second, 0.01f)
            assertEquals("rotation=${c.rotation} rightHand.x", cx + 125f, rightHand.first, 0.01f)
            assertEquals("rotation=${c.rotation} rightHand.y", cy, rightHand.second, 0.01f)
        }
    }

    @Test fun allSensorAndDisplayRotationsMatchExpectedLinearAction() {
        val rotations = listOf(0, 90, 180, 270)
        val views = listOf(1000 to 1600, 1600 to 1000)
        for ((vw, vh) in views) {
            for (sensor in rotations) {
                val swapped = sensor % 180 != 0
                val uw = if (swapped) 960 else 1280
                val uh = if (swapped) 1280 else 960
                for (rotation in rotations) {
                    val rad = Math.toRadians(-rotation.toDouble())
                    val cos = cos(rad).toFloat()
                    val sin = sin(rad).toFloat()
                    for (frontFacing in listOf(false, true)) {
                        val values = QrPreviewTransform.values(vw, vh, 1280, 960, sensor, rotation, frontFacing)
                        val scale = assertIsotropicCenterCrop(values, vw, vh, 1280, 960, sensor, rotation, frontFacing)
                        val cx = vw / 2f
                        val cy = vh / 2f
                        val mirror = if (frontFacing) -1f else 1f
                        for ((ux, uy) in listOf(100f to 0f, 0f to 100f)) {
                            val mapped = mapUprightHalPoint(values, vw, vh, uw, uh, frontFacing, ux, uy)
                            val expectedDx = scale * mirror * (cos * ux - sin * uy)
                            val expectedDy = scale * (sin * ux + cos * uy)
                            assertEquals(cx + expectedDx, mapped.first, 0.01f)
                            assertEquals(cy + expectedDy, mapped.second, 0.01f)
                        }
                    }
                }
            }
        }
    }
}
