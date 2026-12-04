package dev.openliveness

import dev.openliveness.layers.FaceLandmarks
import dev.openliveness.layers.faceLandmarksFromXYZ
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/**
 * Covers the MediaPipe→FaceLandmarks adapter's pure half: count
 * validation + the front-camera mirror flip. The MediaPipe-dependent
 * other half (unwrapping NormalizedLandmark + routing a single face
 * from a multi-face result) is exercised by instrumented tests and the
 * on-device sample, not here — tasks-vision's native .so files aren't
 * on the JVM test classpath so loading NormalizedLandmark crashes.
 */
class MediaPipeLandmarkConversionTest {

    private fun fullMesh(fill: (Int) -> Triple<Float, Float, Float>): List<Triple<Float, Float, Float>> =
        List(FaceLandmarks.EXPECTED_COUNT) { fill(it) }

    @Test
    fun `wrong point count returns null`() {
        // 477 isn't the 478-point mesh — this is the "someone wired a
        // different task file" guard. Null means the runner skips the
        // frame, which is better than a crash deep in a gesture detector.
        val short = List(FaceLandmarks.EXPECTED_COUNT - 1) { Triple(0.5f, 0.5f, 0f) }
        assertNull(faceLandmarksFromXYZ(short, mirror = false, rotationDegrees = 0))
        assertNull(faceLandmarksFromXYZ(emptyList(), mirror = false, rotationDegrees = 0))
    }

    @Test
    fun `mirror off preserves x`() {
        val input = fullMesh { _ -> Triple(0.25f, 0.5f, 0f) }
        val fl = faceLandmarksFromXYZ(input, mirror = false, rotationDegrees = 0)
            ?: error("expected FaceLandmarks")
        assertEquals(0.25f, fl[0].x, 1e-6f)
        assertEquals(0.25f, fl[477].x, 1e-6f)
    }

    @Test
    fun `mirror on flips x to 1 minus x`() {
        // GazeDetector.LEFT only fires when nose.x < face_center.x after
        // normalization. With the raw front-camera stream, user looking
        // left produces nose.x > center, so a correctly-wired adapter
        // must flip x. Verify the flip arithmetic is exact at endpoints
        // and at a mid-value — any rounding here propagates into the
        // 0.15 threshold check.
        val input = fullMesh { i ->
            val x = when (i) {
                0 -> 0.0f
                1 -> 1.0f
                2 -> 0.3f
                else -> 0.5f
            }
            Triple(x, 0.5f, 0f)
        }
        val fl = faceLandmarksFromXYZ(input, mirror = true, rotationDegrees = 0)
            ?: error("expected FaceLandmarks")
        assertEquals(1.0f, fl[0].x, 1e-6f)
        assertEquals(0.0f, fl[1].x, 1e-6f)
        assertEquals(0.7f, fl[2].x, 1e-6f)
        // Non-mirrored axes untouched — the mirror is x-only.
        assertEquals(0.5f, fl[0].y, 1e-6f)
    }

    @Test
    fun `z is passed through unchanged`() {
        // z carries pseudo-depth; no detector reads it today but future
        // 3D nod/pitch estimators will. Mirror must not touch it.
        val input = fullMesh { _ -> Triple(0.5f, 0.5f, 0.123f) }
        val mirrored = faceLandmarksFromXYZ(input, mirror = true, rotationDegrees = 0)
            ?: error("expected FaceLandmarks")
        assertEquals(0.123f, mirrored[0].z, 1e-6f)
    }

    @Test
    fun `rotation 0 is identity`() {
        // Sanity: the 0° branch of the rotation switch must leave coords
        // untouched. A refactor that drops the identity case would
        // silently break every non-portrait-sensor device.
        val input = fullMesh { i -> if (i == 0) Triple(0.3f, 0.7f, 0f) else Triple(0.5f, 0.5f, 0f) }
        val fl = faceLandmarksFromXYZ(input, mirror = false, rotationDegrees = 0)
            ?: error("expected FaceLandmarks")
        assertEquals(0.3f, fl[0].x, 1e-6f)
        assertEquals(0.7f, fl[0].y, 1e-6f)
    }

    @Test
    fun `rotation 270 maps sideways face to upright`() {
        // Device-recorded raw landmarks from a portrait front-camera
        // session on sensor_orientation=270 hardware: forehead/nose/chin
        // share y but differ in x (face on its side, head to the right).
        // After rotation, chin.y > nose.y > forehead.y — anatomy upright.
        // Numbers come from the actual landmark survey log, so this test
        // is literally "the device bug we're fixing".
        val input = fullMesh { i ->
            when (i) {
                10 -> Triple(0.495f, 0.571f, 0f)  // forehead
                1 -> Triple(0.327f, 0.569f, 0f)   // nose
                152 -> Triple(0.127f, 0.579f, 0f) // chin
                234 -> Triple(0.314f, 0.382f, 0f) // left cheek
                454 -> Triple(0.320f, 0.802f, 0f) // right cheek
                else -> Triple(0.5f, 0.5f, 0f)
            }
        }
        val fl = faceLandmarksFromXYZ(input, mirror = false, rotationDegrees = 270)
            ?: error("expected FaceLandmarks")
        // Forehead above nose above chin on y-axis (image coords: y down).
        assert(fl[10].y < fl[1].y) { "forehead.y ${fl[10].y} should be < nose.y ${fl[1].y}" }
        assert(fl[1].y < fl[152].y) { "nose.y ${fl[1].y} should be < chin.y ${fl[152].y}" }
        // Cheeks nearly same y, spread on x (face width horizontal again).
        assert(kotlin.math.abs(fl[234].y - fl[454].y) < 0.02f) {
            "cheek ys should match: ${fl[234].y} vs ${fl[454].y}"
        }
        assert(fl[454].x - fl[234].x > 0.3f) {
            "cheek x-span should be wide: ${fl[234].x} vs ${fl[454].x}"
        }
    }

    @Test
    fun `rotation 90 is inverse of rotation 270`() {
        // 90 + 270 = 360 = identity. Rotating a landmark 90° then 270°
        // (or vice versa) must land back on the original, within fp eps.
        // Guards against sign-flip typos in the rotation switch.
        val input = fullMesh { i -> if (i == 0) Triple(0.3f, 0.7f, 0f) else Triple(0.5f, 0.5f, 0f) }
        val r90 = faceLandmarksFromXYZ(input, mirror = false, rotationDegrees = 90)
            ?: error("expected FaceLandmarks")
        val roundTrip = faceLandmarksFromXYZ(
            List(FaceLandmarks.EXPECTED_COUNT) { i -> Triple(r90[i].x, r90[i].y, r90[i].z) },
            mirror = false,
            rotationDegrees = 270,
        ) ?: error("expected FaceLandmarks")
        assertEquals(0.3f, roundTrip[0].x, 1e-5f)
        assertEquals(0.7f, roundTrip[0].y, 1e-5f)
    }

    @Test
    fun `rotation 180 flips both axes around center`() {
        val input = fullMesh { i -> if (i == 0) Triple(0.3f, 0.7f, 0f) else Triple(0.5f, 0.5f, 0f) }
        val fl = faceLandmarksFromXYZ(input, mirror = false, rotationDegrees = 180)
            ?: error("expected FaceLandmarks")
        assertEquals(0.7f, fl[0].x, 1e-6f)
        assertEquals(0.3f, fl[0].y, 1e-6f)
    }

    @Test
    fun `rotation and mirror compose in right order`() {
        // Order: rotate first, mirror second. Rotation at 270° maps
        // (x, y) → (y, 1-x). Mirror then flips the new x: 1 - y.
        // If order were reversed, mirror-then-rotate would give a
        // different result and Gaze would fire on the wrong side.
        val input = fullMesh { i -> if (i == 0) Triple(0.3f, 0.7f, 0f) else Triple(0.5f, 0.5f, 0f) }
        val fl = faceLandmarksFromXYZ(input, mirror = true, rotationDegrees = 270)
            ?: error("expected FaceLandmarks")
        // rotate 270: (0.3, 0.7) → (0.7, 0.7)
        // mirror: (1 - 0.7, 0.7) = (0.3, 0.7)
        assertEquals(0.3f, fl[0].x, 1e-6f)
        assertEquals(0.7f, fl[0].y, 1e-6f)
    }

    @Test
    fun `invalid rotation returns null`() {
        // 45°, 360°, -90° aren't CameraX outputs; if we ever see one
        // it's a bug upstream and we should skip the frame rather than
        // guess a transform.
        val input = fullMesh { _ -> Triple(0.5f, 0.5f, 0f) }
        assertNull(faceLandmarksFromXYZ(input, mirror = false, rotationDegrees = 45))
        assertNull(faceLandmarksFromXYZ(input, mirror = false, rotationDegrees = 360))
        assertNull(faceLandmarksFromXYZ(input, mirror = false, rotationDegrees = -90))
    }
}
