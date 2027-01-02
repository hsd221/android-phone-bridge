package io.github.hsd221.phonebridge

import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.math.hypot

/** Pure preview transform math: no Android Matrix, values are row-major. */
class QrPreviewTransformTest {
    private fun map(values: FloatArray, x: Float, y: Float): Pair<Float, Float> =
        (values[0] * x + values[1] * y + values[2]) to
            (values[3] * x + values[4] * y + values[5])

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
}
